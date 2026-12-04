#include "statewatch.h"

#include <android/log.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <deque>
#include <mutex>
#include <unordered_map>

#include "emitter.h"
#include "handles.h"
#include "hooks.h"
#include "hooktable.h"
#include "statecore.h"
#include "statenative.h"
#include "values.h"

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
// Deshace un alta fallida: un id nuevo que nunca emitio se devuelve; uno reactivado (ya emitio) solo se desactiva.
void undo(StateWatchTable::Add a, uint16_t id) { if (a == StateWatchTable::Add::Added) gTable.drop(id); else gTable.remove(id); }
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

// Solo el hilo emisor. Los contenedores, una vez encendidos, siguen drenando: sus pendientes no se pierden al apagarlos.
void flushHook(std::vector<uint8_t>& out) {
  static bool containers = false;
  if (!containers) containers = hooksCategoryEnabled(kStateCategory);
  if (gActive.load(std::memory_order_acquire) == 0 && !containers && !stateNativeActive()) return;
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

// Arma en f el HOOK de estado sin agrupados (hookId = watchId). o nullptr = estatico. Devuelve el objId (etiqueta).
uint64_t buildFrame(jvmtiEnv* ti, JNIEnv* jni, std::vector<uint8_t>& f, uint64_t now, uint16_t watchId, uint8_t phase,
                    jobject o, char type, jvalue v, std::string_view field, std::string_view writer) {
  uint64_t obj = o ? static_cast<uint64_t>(stateTag(ti, o)) : 0;
  WireWriter w(f);
  stateHookHead(w, now, static_cast<uint32_t>(gettid()), watchId, phase, obj);
  writeReturn(ti, jni, static_cast<JType>(type), v, w, std::min<uint32_t>(currentMaxStr(), kStateMaxStr));
  char* sig = nullptr;
  jint hash = 0;
  if (o) {
    jclass k = jni->GetObjectClass(o);
    if (k && ti->GetClassSignature(k, &sig, nullptr) != JVMTI_ERROR_NONE) sig = nullptr;
    if (k) jni->DeleteLocalRef(k);
    ti->GetObjectHashCode(o, &hash);
  }
  stateHookTail(w, field, o ? (sig ? sig : "") : nullptr, static_cast<uint32_t>(hash), writer);
  dealloc(ti, sig);
  return obj;
}

// El tope es por (vigilancia, objeto, campo): en una vigilancia Clase.* cada campo guarda su propia ultima escritura.
void offerTo(uint16_t watchId, uint64_t obj, jfieldID fid, uint64_t now, std::vector<uint8_t>& f) {
  stateHookSetWatch(f, watchId);
  if (!stateCoalescer().offer(watchId, obj, now, f, stateEmitHooks, reinterpret_cast<uintptr_t>(fid)))
    countDropped(Channel::Hooks, DropWhy::HotCap);
}

constexpr jint kInitialMax = 256;  // instancias leidas por clase en la lectura inicial
// Valores de una lectura inicial: cada uno ocupa un lugar del agrupador ~2 s; deja la mayor parte para las escrituras vivas.
constexpr size_t kInitialValues = kStateKeys / 4;

struct InitCtx { jlong tags[kInitialMax]; jint n = 0; };
// Callback de heap: sin JNI ni JVMTI; etiqueta (persistente, como stateTag) sobre el arreglo preasignado.
jint JNICALL initialCb(jlong, jlong, jlong* tagPtr, jint, void* ud) {
  auto* c = static_cast<InitCtx*>(ud);
  if (!*tagPtr) *tagPtr = handleNext();
  c->tags[c->n++] = *tagPtr;
  return c->n >= kInitialMax ? JVMTI_VISIT_ABORT : 0;
}

jvalue readField(JNIEnv* jni, jclass k, jobject o, jfieldID f, char t) {
  jvalue v{};
  switch (t) {
    case 'Z': v.z = o ? jni->GetBooleanField(o, f) : jni->GetStaticBooleanField(k, f); break;
    case 'B': v.b = o ? jni->GetByteField(o, f) : jni->GetStaticByteField(k, f); break;
    case 'C': v.c = o ? jni->GetCharField(o, f) : jni->GetStaticCharField(k, f); break;
    case 'S': v.s = o ? jni->GetShortField(o, f) : jni->GetStaticShortField(k, f); break;
    case 'I': v.i = o ? jni->GetIntField(o, f) : jni->GetStaticIntField(k, f); break;
    case 'J': v.j = o ? jni->GetLongField(o, f) : jni->GetStaticLongField(k, f); break;
    case 'F': v.f = o ? jni->GetFloatField(o, f) : jni->GetStaticFloatField(k, f); break;
    case 'D': v.d = o ? jni->GetDoubleField(o, f) : jni->GetStaticDoubleField(k, f); break;
    default: v.l = o ? jni->GetObjectField(o, f) : jni->GetStaticObjectField(k, f); break;
  }
  return v;
}

// Un valor leido sale como HOOK fase 0, escritor "", por el agrupador. Sus referencias locales se sueltan enseguida.
bool emitInitial(jvmtiEnv* ti, JNIEnv* jni, uint16_t id, jclass k, jobject o, jfieldID f, char t, const std::string& name) {
  if (jni->PushLocalFrame(16) != JNI_OK) { jni->ExceptionClear(); return false; }
  uint64_t now = nowNs();  // antes de leer: una escritura de la app que llegue despues tiene un ts mayor
  jvalue v = readField(jni, k, o, f, t);
  if (jni->ExceptionCheck()) { jni->ExceptionClear(); jni->PopLocalFrame(nullptr); return false; }
  std::vector<uint8_t> fr;
  uint64_t obj = buildFrame(ti, jni, fr, now, id, 0, o, t, v, name, "");
  offerTo(id, obj, f, now, fr);
  jni->PopLocalFrame(nullptr);
  return true;
}

// Hilo servidor, sin gStateMu. fs: campos armados de la vigilancia (referencias locales de sus clases). Estaticos de una
// clase inicializada y hasta kInitialMax instancias por clase.
void initialRead(jvmtiEnv* ti, JNIEnv* jni, uint16_t id, const std::vector<Armed>& fs) {
  struct F { jclass cls; jfieldID fid; std::string name; char type; bool isStatic; };
  std::vector<F> fields;
  for (const Armed& a : fs) {
    char* nm = nullptr; char* sg = nullptr;
    jint mods = 0;
    if (ti->GetFieldName(a.cls, a.fid, &nm, &sg, nullptr) == JVMTI_ERROR_NONE && nm && sg &&
        ti->GetFieldModifiers(a.cls, a.fid, &mods) == JVMTI_ERROR_NONE)
      fields.push_back({a.cls, a.fid, nm, sg[0], (mods & 0x0008) != 0});  // ACC_STATIC
    dealloc(ti, nm); dealloc(ti, sg);
  }
  size_t emitted = 0, skipped = 0;
  auto one = [&](jclass k, jobject o, const F& y) {
    if (emitted + skipped >= kInitialValues) skipped++;  // sin desbordar la tabla del agrupador
    else emitted += emitInitial(ti, jni, id, k, o, y.fid, y.type, y.name);
  };
  std::vector<jclass> walked;
  for (const F& x : fields) {
    if (x.isStatic) {
      jint st = 0;
      if (ti->GetClassStatus(x.cls, &st) == JVMTI_ERROR_NONE && (st & JVMTI_CLASS_STATUS_INITIALIZED)) one(x.cls, nullptr, x);
      continue;
    }
    bool seen = false;
    for (jclass k : walked) seen = seen || jni->IsSameObject(k, x.cls);
    if (seen) continue;
    walked.push_back(x.cls);  // un recorrido del heap por clase, para todos sus campos de instancia
    InitCtx ctx;
    jvmtiHeapCallbacks cb{};
    cb.heap_iteration_callback = initialCb;
    if (ti->IterateThroughHeap(0, x.cls, &cb, &ctx) != JVMTI_ERROR_NONE || ctx.n == 0) continue;
    jint n = 0;
    jobject* objs = nullptr;
    if (ti->GetObjectsWithTags(ctx.n, ctx.tags, &n, &objs, nullptr) != JVMTI_ERROR_NONE) continue;
    for (jint i = 0; i < n; i++) {
      for (const F& y : fields)
        if (!y.isStatic && jni->IsSameObject(y.cls, x.cls)) one(y.cls, objs[i], y);
      jni->DeleteLocalRef(objs[i]);
    }
    dealloc(ti, objs);
  }
  LOGI("estado: vigilancia 0x%x lectura inicial: %zu valores, %zu omitidos (tope %zu)", id, emitted, skipped, kInitialValues);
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
  if (c.known && (c.kind == STATE_KIND_NATIVE_HW || c.kind == STATE_KIND_NATIVE_POLL)) return stateNativeWatch(c);
  if (!c.known || c.kind != STATE_KIND_FIELD) return stateReplyUnknownKind();
  if (!gCan.load()) return stateReplyNoCap();
  if (!gVm.load()) { JavaVM* vm = nullptr; if (jni->GetJavaVM(&vm) == JNI_OK) gVm.store(vm); }
  std::vector<jclass> keep;
  std::vector<Cand> cands;
  struct Drop { JNIEnv* j; std::vector<jclass>& v; ~Drop() { for (jclass k : v) j->DeleteLocalRef(k); } } drop{jni, keep};
  size_t classes = scanLoaded(ti, jni, c, keep, cands);
  if (classes > 0 && cands.empty()) return stateReplyNoField(c);

  std::unique_lock<std::mutex> g(gStateMu);
  uint16_t id = 0;
  StateWatchTable::Add a = gTable.add({c.cls, c.field, c.sig}, id);
  if (a == StateWatchTable::Add::Full) return stateReplyFull();
  size_t idx = id - kStateWireBase;
  while (gRt.size() <= idx) gRt.emplace_back();
  std::string name = stateHookName(c);
  if (a != StateWatchTable::Add::Existing) {
    gRt[idx].c = c; gRt[idx].name = name;
    std::vector<uint8_t> f;
    stateHookDefFrame(f, id, name);  // antes de cualquier SetFieldModificationWatch: un HOOK nunca llega sin su definicion
    if (!emitterRegisterHookDef(f.data(), f.size())) {
      undo(a, id);
      return {4, 0, "no se pudo registrar la vigilancia (registro de definiciones lleno)"};
    }
    gActive.fetch_add(1, std::memory_order_acq_rel);
  }
  jvmtiError err = JVMTI_ERROR_NONE;
  size_t fresh = arm(ti, jni, id, cands, err);
  bool hadCands = !cands.empty();
  std::vector<jclass> keep2;
  std::vector<Cand> cands2;
  struct Drop2 { JNIEnv* j; std::vector<jclass>& v; ~Drop2() { for (jclass k : v) j->DeleteLocalRef(k); } } drop2{jni, keep2};
  if (stateNeedsRescan(gRt[idx].armed.size())) {
    // Ya contada: una clase preparada durante el primer escaneo se escapo de el y su ClassPrepare no nos veia; las que se
    // preparen desde ahora nos ven. Se escanea sin el candado (ClassPrepare no espera un GetLoadedClasses entero).
    g.unlock();
    scanLoaded(ti, jni, c, keep2, cands2);
    g.lock();
    // Una baja (o baja y alta) mientras tanto: el id es el mismo para la misma clave; si ya no esta activa, no se arma.
    if (!gTable.active(id) || gRt[idx].name != name) return stateReplyNoWatch();
    fresh += arm(ti, jni, id, cands2, err);  // ignora los campos que ClassPrepare ya armo
    hadCands = hadCands || !cands2.empty();
  }
  Rt& rt = gRt[idx];
  if (fresh == 0 && rt.armed.empty() && hadCands && err != JVMTI_ERROR_NONE) {  // nada armado: se deshace el alta
    if (a != StateWatchTable::Add::Existing) { undo(a, id); gActive.fetch_sub(1, std::memory_order_acq_rel); }
    return stateReplyJvmti(err);
  }
  if (fresh) publish(ti);
  bool pending = rt.armed.empty();
  if (a != StateWatchTable::Add::Existing || fresh)
    LOGI("%s", stateWatchLogLine(id, rt.name, pending ? "pendiente hasta ClassPrepare" : "instalada", rt.armed.size()).c_str());
  if (!stateWantsInitial(c.flags, a != StateWatchTable::Add::Existing, rt.armed.size())) return stateReplyOk(id, pending);
  // Lectura inicial sin el candado (recorre el heap): referencias locales propias, una baja concurrente suelta las globales.
  std::vector<Armed> init;
  for (const Armed& x : rt.armed) init.push_back({static_cast<jclass>(jni->NewLocalRef(x.cls)), x.fid});
  g.unlock();
  initialRead(ti, jni, id, init);
  for (const Armed& x : init) jni->DeleteLocalRef(x.cls);
  return stateReplyOk(id, pending);
}

StateReply stateUnwatch(jvmtiEnv* ti, JNIEnv* jni, uint16_t watchId) {
  if (watchId >= kStateNativeWireBase) return stateNativeUnwatch(watchId);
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

std::string stateWriterText(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID hooked) {
  jvmtiFrameInfo fr[kStateWriterFrames];
  jint n = 0;
  jclass own = nullptr;
  if (ti->GetStackTrace(th, 1, kStateWriterFrames, fr, &n) != JVMTI_ERROR_NONE ||
      ti->GetMethodDeclaringClass(hooked, &own) != JVMTI_ERROR_NONE)
    return std::string();
  int i = stateWriterIndex(n, [&](int k) {  // sin clase legible cuenta como la misma: se sigue buscando
    jclass c = nullptr;
    return ti->GetMethodDeclaringClass(fr[k].method, &c) != JVMTI_ERROR_NONE || jni->IsSameObject(c, own);
  });
  return i < 0 ? std::string() : stateMethodText(ti, fr[i].method);
}

jlong stateTag(jvmtiEnv* ti, jobject o) {
  jlong t = 0;
  if (!o || ti->GetTag(o, &t) != JVMTI_ERROR_NONE) return 0;
  if (t) return t;
  t = handleNext();
  return ti->SetTag(o, t) == JVMTI_ERROR_NONE ? t : 0;
}

void stateOnFieldModification(jvmtiEnv* ti, JNIEnv* jni, jmethodID m, jlocation, jclass, jobject o, jfieldID fid,
                              char type, jvalue v) {
  const FieldMap* map = gPub.load(std::memory_order_acquire);
  if (!map) return;
  auto it = map->find(fid);
  if (it == map->end() || it->second.empty()) return;
  const std::vector<FieldRef>& refs = it->second;
  bool own = !jni->ExceptionCheck();  // nunca limpiar una excepcion que no sea nuestra
  if (jni->PushLocalFrame(16) != JNI_OK) {
    if (own) jni->ExceptionClear();
    countDropped(Channel::Hooks, DropWhy::NoFrame);
    return;
  }
  uint64_t now = nowNs();
  std::vector<uint8_t>& f = hookFrameBuf();
  uint64_t obj = buildFrame(ti, jni, f, now, refs[0].watchId, 1, o, type, v, refs[0].name, stateMethodText(ti, m));
  for (size_t i = 1; i < refs.size(); i++) {  // offer agrega el agrupado a la trama: una copia por vigilancia extra
    std::vector<uint8_t> c(f);
    offerTo(refs[i].watchId, obj, fid, now, c);
  }
  offerTo(refs[0].watchId, obj, fid, now, f);
  jni->PopLocalFrame(nullptr);
  if (own && jni->ExceptionCheck()) jni->ExceptionClear();
  hookFrameDone();
}

}  // namespace insp
