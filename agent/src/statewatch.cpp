#include "statewatch.h"

#include <android/log.h>
#include <time.h>

#include <atomic>
#include <deque>
#include <mutex>
#include <unordered_map>

#include "emitter.h"
#include "statecore.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "inspector", __VA_ARGS__)

namespace insp {

namespace {

struct FieldRef { uint16_t watchId; std::string name; };
using FieldMap = std::unordered_map<jfieldID, std::vector<FieldRef>>;
struct Cand { jclass cls; jfieldID fid; std::string name; };  // cls: referencia local del llamador
struct Armed { jclass cls; jfieldID fid; };                   // cls: referencia global
struct Rt { StateCmd c; std::string name; std::vector<Armed> armed; };

std::mutex gStateMu;
StateWatchTable gTable{kStateWireBase, kStateMaxWatches};
std::deque<Rt> gRt;  // indice = wireId - kStateWireBase
FieldMap gMaster;    // bajo gStateMu
// El callback de FieldModification (Task 4) lee el mapa publicado sin candados. Los mapas viejos no se liberan (un
// lector podria seguir en ellos); shortcut: cada alta/baja deja un mapa chico sin liberar, pasar a hazard pointers si el uso lo pide.
std::atomic<const FieldMap*> gPub{nullptr};
std::vector<const FieldMap*> gRetired;
std::atomic<int> gActive{0};  // vigilancias activas: con 0, ClassPrepare ni pide la firma
std::atomic<bool> gReady{false};
std::atomic<bool> gCan{false};
std::atomic<JavaVM*> gVm{nullptr};
bool gEventOn = false;  // bajo gStateMu

uint64_t nowNs() {
  timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return uint64_t(t.tv_sec) * 1000000000ull + uint64_t(t.tv_nsec);
}

void flushHook(std::vector<uint8_t>& out) {
  if (gActive.load(std::memory_order_acquire) == 0) return;
  stateCoalescer().flush(nowNs(), [&out](const uint8_t* f, size_t n) { out.insert(out.end(), f, f + n); return true; });
}

void dealloc(jvmtiEnv* ti, void* p) { if (p) ti->Deallocate(static_cast<unsigned char*>(p)); }

// Bajo gStateMu: publica el mapa y deja el evento encendido solo mientras haya campos armados.
void publish(jvmtiEnv* ti) {
  const FieldMap* fresh = new FieldMap(gMaster);
  const FieldMap* old = gPub.exchange(fresh, std::memory_order_acq_rel);
  if (old) gRetired.push_back(old);
  bool want = !gMaster.empty();
  if (want != gEventOn) {
    jvmtiError e = ti->SetEventNotificationMode(want ? JVMTI_ENABLE : JVMTI_DISABLE, JVMTI_EVENT_FIELD_MODIFICATION, nullptr);
    if (e == JVMTI_ERROR_NONE) gEventOn = want;
    else LOGI("estado: no se pudo %s FIELD_MODIFICATION (err=%d)", want ? "habilitar" : "deshabilitar", e);
  }
}

void collectFields(jvmtiEnv* ti, jclass k, const StateCmd& c, std::vector<Cand>& out) {
  jint n = 0;
  jfieldID* fs = nullptr;
  if (ti->GetClassFields(k, &n, &fs) != JVMTI_ERROR_NONE) return;
  for (jint i = 0; i < n; i++) {
    char* nm = nullptr; char* sg = nullptr;
    if (ti->GetFieldName(k, fs[i], &nm, &sg, nullptr) == JVMTI_ERROR_NONE && nm && sg && stateFieldMatches(c, nm, sg))
      out.push_back({k, fs[i], nm});
    dealloc(ti, nm); dealloc(ti, sg);
  }
  dealloc(ti, fs);
}

// Clases cargadas y preparadas con esa firma; sus referencias locales quedan en `keep` (el llamador las suelta).
size_t scanLoaded(jvmtiEnv* ti, JNIEnv* jni, const StateCmd& c, std::vector<jclass>& keep, std::vector<Cand>& cands) {
  jint n = 0;
  jclass* cs = nullptr;
  if (ti->GetLoadedClasses(&n, &cs) != JVMTI_ERROR_NONE) return 0;
  for (jint i = 0; i < n; i++) {
    char* sig = nullptr;
    jint st = 0;
    bool hit = ti->GetClassSignature(cs[i], &sig, nullptr) == JVMTI_ERROR_NONE && sig && c.cls == sig &&
               ti->GetClassStatus(cs[i], &st) == JVMTI_ERROR_NONE && (st & JVMTI_CLASS_STATUS_PREPARED);
    dealloc(ti, sig);
    if (!hit) { jni->DeleteLocalRef(cs[i]); continue; }
    keep.push_back(cs[i]);
    collectFields(ti, cs[i], c, cands);
  }
  dealloc(ti, cs);
  return keep.size();
}

// Bajo gStateMu. Arma lo que falte de la vigilancia `id`. Devuelve los campos nuevos; `err` = ultimo error de JVMTI.
size_t arm(jvmtiEnv* ti, JNIEnv* jni, uint16_t id, const std::vector<Cand>& cands, jvmtiError& err) {
  Rt& rt = gRt[id - kStateWireBase];
  size_t fresh = 0;
  for (const Cand& cd : cands) {
    bool have = false;
    for (const Armed& a : rt.armed) have = have || a.fid == cd.fid;
    if (have) continue;
    jvmtiError e = ti->SetFieldModificationWatch(cd.cls, cd.fid);
    if (e != JVMTI_ERROR_NONE && e != JVMTI_ERROR_DUPLICATE) { err = e; continue; }  // DUPLICATE: otra vigilancia ya lo arma
    jclass g = static_cast<jclass>(jni->NewGlobalRef(cd.cls));
    if (!g) continue;
    rt.armed.push_back({g, cd.fid});
    gMaster[cd.fid].push_back({id, cd.name});
    fresh++;
  }
  return fresh;
}

}  // namespace

void stateInit(jvmtiEnv* ti, bool canFieldMod) {
  gCan.store(canFieldMod);
  emitterSetStateFlush(flushHook);
  ti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_CLASS_PREPARE, nullptr);  // idempotente
  gReady.store(true, std::memory_order_release);
}
bool stateReady() { return gReady.load(std::memory_order_acquire); }
bool stateFieldsAvailable() { return gCan.load(); }

StateReply stateWatch(jvmtiEnv* ti, JNIEnv* jni, const StateCmd& c) {
  if (!c.known || c.kind != STATE_KIND_FIELD) return stateReplyUnknownKind();
  if (!gCan.load()) return stateReplyNoCap();
  if (!gVm.load()) { JavaVM* vm = nullptr; if (jni->GetJavaVM(&vm) == JNI_OK) gVm.store(vm); }
  std::vector<jclass> keep;
  std::vector<Cand> cands;
  struct Drop { JNIEnv* j; std::vector<jclass>& v; ~Drop() { for (jclass k : v) j->DeleteLocalRef(k); } } drop{jni, keep};
  size_t classes = scanLoaded(ti, jni, c, keep, cands);
  if (classes > 0 && cands.empty()) return stateReplyNoField(c);

  std::lock_guard<std::mutex> g(gStateMu);
  uint16_t id = 0;
  StateWatchTable::Add a = gTable.add({c.cls, c.field, c.sig}, id);
  if (a == StateWatchTable::Add::Full) return stateReplyFull();
  size_t idx = id - kStateWireBase;
  while (gRt.size() <= idx) gRt.emplace_back();
  Rt& rt = gRt[idx];
  if (a != StateWatchTable::Add::Existing) {
    rt.c = c; rt.name = stateHookName(c);
    std::vector<uint8_t> f;
    stateHookDefFrame(f, id, rt.name);  // antes de cualquier SetFieldModificationWatch: un HOOK nunca llega sin su definicion
    if (!emitterRegisterHookDef(f.data(), f.size())) {
      gTable.remove(id);
      return {4, 0, "no se pudo registrar la vigilancia (registro de definiciones lleno)"};
    }
    gActive.fetch_add(1, std::memory_order_acq_rel);
  }
  jvmtiError err = JVMTI_ERROR_NONE;
  size_t fresh = arm(ti, jni, id, cands, err);
  bool hadCands = !cands.empty();
  if (stateNeedsRescan(rt.armed.size())) {
    // Ya contada y con el candado tomado: una clase preparada durante el primer escaneo se escapo de el y su ClassPrepare no
    // nos veia; las que se preparen desde ahora esperan el candado y nos ven. Armar ignora los campos repetidos.
    std::vector<jclass> keep2;
    std::vector<Cand> cands2;
    struct Drop2 { JNIEnv* j; std::vector<jclass>& v; ~Drop2() { for (jclass k : v) j->DeleteLocalRef(k); } } drop2{jni, keep2};
    scanLoaded(ti, jni, c, keep2, cands2);
    fresh += arm(ti, jni, id, cands2, err);
    hadCands = hadCands || !cands2.empty();
  }
  if (fresh == 0 && rt.armed.empty() && hadCands && err != JVMTI_ERROR_NONE) {  // nada armado: se deshace el alta
    if (a != StateWatchTable::Add::Existing) { gTable.remove(id); gActive.fetch_sub(1, std::memory_order_acq_rel); }
    return stateReplyJvmti(err);
  }
  if (fresh) publish(ti);
  bool pending = rt.armed.empty();
  if (a != StateWatchTable::Add::Existing || fresh)
    LOGI("%s", stateWatchLogLine(id, rt.name, pending ? "pendiente hasta ClassPrepare" : "instalada", rt.armed.size()).c_str());
  return stateReplyOk(id, pending);
}

StateReply stateUnwatch(jvmtiEnv* ti, JNIEnv* jni, uint16_t watchId) {
  std::lock_guard<std::mutex> g(gStateMu);
  if (!gTable.active(watchId)) return stateReplyNoWatch();
  Rt& rt = gRt[watchId - kStateWireBase];
  size_t n = rt.armed.size();
  for (const Armed& a : rt.armed) {
    auto it = gMaster.find(a.fid);
    if (it != gMaster.end()) {
      auto& v = it->second;
      for (size_t i = 0; i < v.size(); i++) if (v[i].watchId == watchId) { v.erase(v.begin() + i); break; }
      if (v.empty()) { ti->ClearFieldModificationWatch(a.cls, a.fid); gMaster.erase(it); }  // otra vigilancia lo sigue usando si no
    }
    jni->DeleteGlobalRef(a.cls);
  }
  rt.armed.clear();
  publish(ti);
  stateCoalescer().flushWatch(watchId, [](const uint8_t* f, size_t len) { return stateEmitHooks(f, len); });
  gTable.remove(watchId);
  gActive.fetch_sub(1, std::memory_order_acq_rel);
  LOGI("%s", stateWatchLogLine(watchId, rt.name, "quitada", n).c_str());
  return {0, watchId, "quitada"};
}

void stateWatchCfg(jvmtiEnv* ti, JNIEnv* jni, const std::vector<std::string>& lines) {
  for (const std::string& l : lines) {
    StateCmd c;
    if (!parseWatchLine(l, c)) { LOGI("estado: cfg watch %s: linea invalida", l.c_str()); continue; }
    StateReply r = stateWatch(ti, jni, c);
    if (r.status != 0) LOGI("estado: cfg watch %s: %s", l.c_str(), r.msg.c_str());
  }
}

void stateOnClassPrepare(jvmtiEnv* ti, JNIEnv* jni, jclass k) {
  if (gActive.load(std::memory_order_acquire) == 0) return;
  char* sg = nullptr;
  if (ti->GetClassSignature(k, &sg, nullptr) != JVMTI_ERROR_NONE || !sg) return;
  std::string sig = sg;
  dealloc(ti, sg);
  std::lock_guard<std::mutex> g(gStateMu);
  bool changed = false;
  for (size_t i = 0; i < gRt.size(); i++) {
    uint16_t id = uint16_t(kStateWireBase + i);
    if (!gTable.active(id) || gRt[i].c.cls != sig) continue;
    std::vector<Cand> cands;
    collectFields(ti, k, gRt[i].c, cands);
    jvmtiError err = JVMTI_ERROR_NONE;
    size_t fresh = arm(ti, jni, id, cands, err);
    if (!fresh) continue;
    changed = true;
    LOGI("%s", stateWatchLogLine(id, gRt[i].name, "instalada", gRt[i].armed.size()).c_str());
  }
  if (changed) publish(ti);
}

std::string stateMethodText(jvmtiEnv* ti, jmethodID m) {
  jclass k = nullptr;
  char* cs = nullptr; char* mn = nullptr;
  std::string out;
  if (ti->GetMethodDeclaringClass(m, &k) == JVMTI_ERROR_NONE && ti->GetClassSignature(k, &cs, nullptr) == JVMTI_ERROR_NONE &&
      ti->GetMethodName(m, &mn, nullptr, nullptr) == JVMTI_ERROR_NONE && cs && mn)
    out = stateMethodTextFromSig(cs, mn);
  dealloc(ti, cs); dealloc(ti, mn);
  JNIEnv* jni = nullptr;
  JavaVM* vm = gVm.load();
  if (k && vm && vm->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6) == JNI_OK && jni) jni->DeleteLocalRef(k);
  return out;
}

}  // namespace insp
