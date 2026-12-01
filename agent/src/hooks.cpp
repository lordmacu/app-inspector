#include "hooks.h"

#include <android/log.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cstring>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>

#include "budget.h"
#include "dexscan.h"
#include "emitter.h"
#include "hooktable.h"
#include "sig.h"
#include "values.h"
#include "wire.h"

#define HLOG(...) __android_log_print(ANDROID_LOG_INFO, "inspector", __VA_ARGS__)

namespace insp {

namespace {

enum : uint8_t { kPending = 0, kAvailable = 1, kUnavailable = 2 };

constexpr int kMaxArmed = 4096;
constexpr int kMaxSaved = 32;
// Presupuesto por trama HOOK: ver hookValueCap (hooktable.h).
constexpr size_t kValueOverhead = 4096;  // cabecera de un valor (firma de clase de un OBJECT, etc.)

// Un metodo con breakpoints puestos. Inmutable una vez publicado; nunca se libera (el jmethodID puede quedar
// invalido si la clase se descarga, pero entonces no dispara).
struct Armed {
  jmethodID m = nullptr;
  uint16_t hook = 0;
  bool isStatic = false;
  bool entryBp = false;     // breakpoint en la location 0
  bool entryEvent = false;  // emite HOOK fase 0
  bool saveEntry = false;   // el retorno usa estado guardado en la entrada
  std::vector<std::string> params;
  std::string ret;
  std::vector<int> slots;  // registro de cada parametro (vacio si no se pudo calcular)
  std::vector<ReturnSite> sites;
  int nVar[2] = {0, 0};  // valores de tamano variable por fase
  // Tope por segundo para ganchos calientes (Log.*, prefs.get, sql): 0 = sin tope. Lo que excede se cuenta como descarte.
  int cap = 0;
  mutable RateWindow rate;
};

// Ganchos que una app puede disparar miles de veces por segundo.
int hotCap(const HookSpec& h) {
  std::string_view cat(h.category), name(h.name);
  if (cat == "log" || cat == "sql" || name == "prefs.get") return 300;
  return 0;
}

const HookSpec* gTable;
size_t gCount;
std::atomic<uint8_t>* gStatus;
std::unordered_map<std::string, std::vector<uint16_t>>* gByClass;  // "Lcom/x/Y;" -> hookIds; solo lectura tras init
std::mutex gArmMu;
std::atomic<Armed*> gArmed[kMaxArmed];
std::atomic<int> gArmedN{0};
bool gLocals;

// Estado guardado en la entrada para el retorno (por hilo). Tipos triviales: sin destructor thread_local (ver el
// invariante de agent.cpp); las global refs que queden al morir el hilo se pierden (acotadas por kMaxSaved).
struct Saved {
  const Armed* a;
  jint depth;
  jobject buf;  // global ref (o nullptr)
  jint off;
  uint64_t objId;
  // ENTRY_ARG / ENTRY_ARG_TEXT / ENTRY_BYTES: un argumento por cada paso de ese tipo, en orden. rState: 0 = no se pudo
  // leer, 1 = null, 2 = global ref valida.
  jobject ref[kMaxEntryRefs];
  jint rOff[kMaxEntryRefs], rLen[kMaxEntryRefs];
  uint8_t rState[kMaxEntryRefs];
  uint64_t t0;  // ELAPSED_US: instante de la entrada
};
thread_local Saved tSaved[kMaxSaved];
thread_local int tSavedN;

thread_local std::vector<uint8_t> tHookFrame;

// Mismo invariante que frameBuf() en agent.cpp: tRing se construye justo despues de tHookFrame.
std::vector<uint8_t>& hookFrame() {
  std::vector<uint8_t>& f = tHookFrame;
  touchThreadRing();
  f.clear();
  return f;
}

void releaseHookFrameIfBig() {
  if (tHookFrame.capacity() > kHookRingBytes) std::vector<uint8_t>().swap(tHookFrame);
}

uint64_t nowNanos() {
  timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return static_cast<uint64_t>(t.tv_sec) * 1000000000ull + static_cast<uint64_t>(t.tv_nsec);
}

void dealloc(jvmtiEnv* ti, void* p) { if (p) ti->Deallocate(static_cast<unsigned char*>(p)); }

struct LocalFrame {
  JNIEnv* jni;
  bool ok;
  explicit LocalFrame(JNIEnv* j) : jni(j), ok(j->PushLocalFrame(32) == JNI_OK) {}
  ~LocalFrame() { if (ok) jni->PopLocalFrame(nullptr); }
};

struct ClearOwnException {
  JNIEnv* jni;
  bool own;
  ~ClearOwnException() { if (own && jni->ExceptionCheck()) jni->ExceptionClear(); }
};

// HOOK_DEF al registro del emisor (nunca por emit). Solo en transiciones de estado: una vez por gancho, y otra si un
// gancho "no disponible" aparece luego (otra clase con ese nombre en otro class loader). Disponible no vuelve atras
// salvo con force (fallo al poner sus breakpoints). Devuelve false si el registro rechazo el HOOK_DEF: entonces el
// gancho queda no disponible y NO se le ponen breakpoints (sus HOOK llegarian sin definicion).
bool setStatus(uint16_t id, uint8_t st, const char* why, bool force = false) {
  uint8_t cur = gStatus[id].load(std::memory_order_acquire);
  for (;;) {
    if (cur == st || (cur == kAvailable && !force)) return true;
    if (gStatus[id].compare_exchange_weak(cur, st, std::memory_order_acq_rel)) break;
  }
  const HookSpec& h = gTable[id];
  std::string name = st == kUnavailable ? std::string(kUnavailablePrefix) + h.name : std::string(h.name);
  std::vector<uint8_t> f;
  WireWriter w(f);
  w.begin(MSG_HOOK_DEF); w.u16(id); w.str(h.category); w.str(name); w.end();
  if (!emitterRegisterHookDef(f.data(), f.size())) {
    gStatus[id].store(kUnavailable, std::memory_order_release);
    HLOG("gancho %u %s.%s%s: no disponible - HOOK_DEF rechazado por el registro (sin breakpoints)", id, h.cls, h.method,
         h.sig);
    return false;
  }
  HLOG("gancho %u %s.%s%s: %s%s%s", id, h.cls, h.method, h.sig, st == kAvailable ? "activo" : "no disponible",
       why ? " - " : "", why ? why : "");
  return true;
}

bool isRef(const char* d) { return d[0] == 'L' || d[0] == '['; }

int countVar(const Extract& ex, const Armed& a, bool isReturn) {
  int n = 0;
  for (uint8_t i = 0; i < ex.n; i++) {
    const Step& s = ex.steps[i];
    switch (s.op) {
      case StepOp::Arg: if (isRef(a.params[static_cast<size_t>(s.a)].c_str())) n++; break;
      case StepOp::Ret: if (isReturn && isRef(a.ret.c_str())) n++; break;
      case StepOp::Field: if (isRef(s.fieldSig)) n++; break;
      case StepOp::ArgBytes: case StepOp::RetBytesFromEntry: n++; break;
      case StepOp::EntryArg: case StepOp::EntryArgText: case StepOp::EntryBytes: case StepOp::IntentExtras:
      case StepOp::EntryThisField: n++; break;
      default: break;
    }
  }
  return n;
}

const Armed* findArmed(jmethodID m) {
  for (int i = std::min(gArmedN.load(std::memory_order_acquire), kMaxArmed) - 1; i >= 0; i--) {
    const Armed* a = gArmed[i].load(std::memory_order_acquire);
    if (a && a->m == m) return a;  // del mas nuevo al mas viejo: un jmethodID reutilizado gana el armado nuevo
  }
  return nullptr;
}

// Pone los breakpoints de un metodo. Con gArmMu tomado.
void arm(jvmtiEnv* ti, uint16_t id, jmethodID m) {
  for (int i = 0; i < std::min(gArmedN.load(std::memory_order_acquire), kMaxArmed); i++) {
    const Armed* a = gArmed[i].load(std::memory_order_acquire);
    if (a && a->m == m && a->hook == id) return;  // ya armado (ClassPrepare + GetLoadedClasses)
  }
  const HookSpec& h = gTable[id];
  jint mods = 0;
  if (ti->GetMethodModifiers(m, &mods) != JVMTI_ERROR_NONE) { setStatus(id, kUnavailable, "modificadores"); return; }
  if (mods & (0x0100 | 0x0400)) { setStatus(id, kUnavailable, "nativo o abstracto"); return; }  // ACC_NATIVE/ABSTRACT
  if (gArmedN.load(std::memory_order_acquire) >= kMaxArmed) { setStatus(id, kUnavailable, "tabla de armados llena"); return; }

  std::unique_ptr<Armed> a(new (std::nothrow) Armed);
  if (!a) return;
  a->m = m;
  a->hook = id;
  a->isStatic = (mods & 0x0008) != 0;
  splitSignature(h.sig, a->params, a->ret);  // ya validada
  ParsedSig parsed;
  jint argsSize = 0, maxLocals = 0;
  if (parseSignature(h.sig, parsed) && ti->GetArgumentsSize(m, &argsSize) == JVMTI_ERROR_NONE &&
      ti->GetMaxLocals(m, &maxLocals) == JVMTI_ERROR_NONE)
    a->slots = argSlots(parsed, a->isStatic, maxLocals, argsSize);

  bool wantReturn = h.onReturn.n > 0;
  a->saveEntry = h.onReturn.has(StepOp::RetBytesFromEntry) || h.onReturn.has(StepOp::ThisId) ||
                 h.onReturn.has(StepOp::EntryArg) || h.onReturn.has(StepOp::EntryArgText) ||
                 h.onReturn.has(StepOp::EntryBytes) || h.onReturn.has(StepOp::EntryThisField) ||
                 h.onReturn.has(StepOp::ElapsedUs) || h.onReturn.has(StepOp::Outcome);
  a->cap = hotCap(h);
  a->rate.setLimit(a->cap);
  a->entryEvent = h.onEntry.n > 0 || !wantReturn;  // sin pasos: el disparo en la entrada es el evento
  a->entryBp = a->entryEvent || a->saveEntry;
  a->nVar[0] = countVar(h.onEntry, *a, false);
  a->nVar[1] = countVar(h.onReturn, *a, true);
  if (wantReturn) {
    jint n = 0;
    unsigned char* code = nullptr;
    if (ti->GetBytecodes(m, &n, &code) != JVMTI_ERROR_NONE || !code) {
      setStatus(id, kUnavailable, "GetBytecodes");
      return;
    }
    a->sites = findReturns(code, static_cast<size_t>(n));
    dealloc(ti, code);
  }

  // El HOOK_DEF va al registro ANTES de cualquier breakpoint: ningun HOOK de este gancho sale sin su definicion.
  if (!setStatus(id, kAvailable, nullptr)) return;

  // Publicar antes de poner los breakpoints: uno puede disparar enseguida en otro hilo.
  Armed* pub = a.release();
  int idx = gArmedN.load(std::memory_order_acquire);
  gArmed[idx].store(pub, std::memory_order_release);
  gArmedN.store(idx + 1, std::memory_order_release);

  bool ok = true;
  if (pub->entryBp) {
    jvmtiError e = ti->SetBreakpoint(m, 0);
    ok = e == JVMTI_ERROR_NONE || e == JVMTI_ERROR_DUPLICATE;
  }
  size_t nRet = 0;
  for (const ReturnSite& s : pub->sites) {
    if (s.location == 0 && pub->entryBp) { nRet++; continue; }
    jvmtiError e = ti->SetBreakpoint(m, s.location);
    if (e == JVMTI_ERROR_NONE || e == JVMTI_ERROR_DUPLICATE) nRet++;
  }
  if (!ok || nRet < pub->sites.size()) { setStatus(id, kUnavailable, "SetBreakpoint", true); return; }
  HLOG("gancho %u armado: %zu retornos, entrada=%d", id, pub->sites.size(), pub->entryBp);
}

void resolveClass(jvmtiEnv* ti, jclass k, const std::vector<uint16_t>& ids) {
  jint n = 0;
  jmethodID* ms = nullptr;
  if (ti->GetClassMethods(k, &n, &ms) != JVMTI_ERROR_NONE) return;
  std::vector<std::pair<std::string, std::string>> names(static_cast<size_t>(n));
  for (jint i = 0; i < n; i++) {
    char *name = nullptr, *sig = nullptr;
    if (ti->GetMethodName(ms[i], &name, &sig, nullptr) == JVMTI_ERROR_NONE && name && sig)
      names[static_cast<size_t>(i)] = {name, sig};
    dealloc(ti, name);
    dealloc(ti, sig);
  }
  std::lock_guard<std::mutex> g(gArmMu);
  for (uint16_t id : ids) {
    jmethodID found = nullptr;
    for (jint i = 0; i < n && !found; i++) {
      const auto& ns = names[static_cast<size_t>(i)];
      if (ns.first == gTable[id].method && ns.second == gTable[id].sig) found = ms[i];
    }
    if (found) arm(ti, id, found);
    else setStatus(id, kUnavailable, "el metodo no existe en esta version");
  }
  dealloc(ti, ms);
}

void resolveIfHooked(jvmtiEnv* ti, jclass k) {
  char* sig = nullptr;
  if (ti->GetClassSignature(k, &sig, nullptr) != JVMTI_ERROR_NONE || !sig) return;
  auto it = gByClass->find(sig);
  dealloc(ti, sig);
  if (it != gByClass->end()) resolveClass(ti, k, it->second);
}

// Clases del boot classpath: si FindClass no las encuentra, no existen en esta version (las de la app pueden cargarse
// mas tarde y quedan pendientes hasta su ClassPrepare).
bool isBootClass(const char* cls) {
  static const char* const kPrefixes[] = {"java/", "javax/", "android/", "com/android/", "dalvik/", "libcore/",
                                          "sun/", "jdk/", "org/apache/harmony/"};
  for (const char* p : kPrefixes)
    if (std::strncmp(cls, p, std::strlen(p)) == 0) return true;
  return false;
}

// --- Extraccion de valores (solo JNI/JVMTI de lectura; nunca se ejecuta codigo Java de la app) ---

struct Ctx {
  jvmtiEnv* ti;
  JNIEnv* jni;
  jthread th;
  const Armed* a;
  bool own;  // sin excepcion Java ajena pendiente: se pueden leer objetos
  size_t maxStr, maxBytes;
};

// BYTES arr[off..off+len) (acotado al arreglo), cortado en maxBytes con marca y largo original.
void writeByteSlice(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, jbyteArray arr, jlong off, jlong len) {
  if (!arr) { w.valueNull(); return; }
  jlong alen = c.jni->GetArrayLength(arr);
  off = std::max<jlong>(0, std::min(off, alen));
  len = std::max<jlong>(0, std::min(len, alen - off));
  size_t total = static_cast<size_t>(len);
  size_t k = std::min(total, c.maxBytes);
  size_t mark = f.size();
  w.u8(13); w.u8(k < total ? 1 : 0); w.u32(static_cast<uint32_t>(total)); w.u32(static_cast<uint32_t>(k));
  if (k) {
    size_t at = f.size();
    f.resize(at + k);
    c.jni->GetByteArrayRegion(arr, static_cast<jsize>(off), static_cast<jsize>(k), reinterpret_cast<jbyte*>(&f[at]));
    if (c.jni->ExceptionCheck()) {
      c.jni->ExceptionClear();
      f.resize(mark);
      w.valueUnreadable();
    }
  }
}

bool paramObject(Ctx& c, int i, jobject& out) {
  out = nullptr;
  if (!gLocals || !c.own || i < 0 || static_cast<size_t>(i) >= c.a->slots.size()) return false;
  return c.ti->GetLocalObject(c.th, 0, c.a->slots[static_cast<size_t>(i)], &out) == JVMTI_ERROR_NONE;
}

bool paramInt(Ctx& c, int i, jint& out) {
  if (!gLocals || i < 0 || static_cast<size_t>(i) >= c.a->slots.size()) return false;
  return c.ti->GetLocalInt(c.th, 0, c.a->slots[static_cast<size_t>(i)], &out) == JVMTI_ERROR_NONE;
}

bool thisObject(Ctx& c, jobject& out) {
  out = nullptr;
  if (!gLocals || !c.own || c.a->isStatic) return false;
  return c.ti->GetLocalInstance(c.th, 0, &out) == JVMTI_ERROR_NONE && out;
}

uint64_t identity(Ctx& c, jobject o) {
  jint h = 0;
  if (!o || c.ti->GetObjectHashCode(o, &h) != JVMTI_ERROR_NONE) return 0;
  return static_cast<uint32_t>(h);
}

// Un objeto ya leido, escrito segun su descriptor declarado: byte[] -> BYTES completo; el resto como en la traza.
void writeObjectAs(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, const char* desc, jobject o) {
  if (std::strcmp(desc, "[B") == 0) {
    writeByteSlice(c, w, f, static_cast<jbyteArray>(o), 0, o ? c.jni->GetArrayLength(static_cast<jarray>(o)) : 0);
  } else {
    writeObject(c.ti, c.jni, o, w, c.maxStr);
  }
}

// Valor de un registro segun el descriptor (primitivo u objeto).
void writeRegister(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, const std::string& desc, int reg) {
  if (!gLocals) { w.valueUnreadable(); return; }
  if (isRef(desc.c_str())) {
    jobject o = nullptr;
    if (!c.own || c.ti->GetLocalObject(c.th, 0, reg, &o) != JVMTI_ERROR_NONE) { w.valueUnreadable(); return; }
    writeObjectAs(c, w, f, desc.c_str(), o);
    return;
  }
  writeArg(c.ti, c.jni, c.th, reg, static_cast<JType>(desc[0]), w, c.maxStr);
}

struct FieldInfo {
  bool found = false;
  jfieldID fid = nullptr;
  std::string sig;
};
std::mutex gFieldMu;
std::unordered_map<std::string, FieldInfo>* gFieldCache;  // "Lcls; nombre" -> campo (tambien negativos); acotado
constexpr size_t kFieldCacheMax = 512;

bool scanField(Ctx& c, jclass k, const char* name, FieldInfo& out) {
  jclass cur = k;
  bool owned = false;  // cur es una ref local propia (superclase) que hay que soltar
  for (int depth = 0; cur && depth < 10; depth++) {
    jint n = 0;
    jfieldID* fs = nullptr;
    if (c.ti->GetClassFields(cur, &n, &fs) != JVMTI_ERROR_NONE) break;
    bool found = false;
    for (jint i = 0; i < n && !found; i++) {
      char *nm = nullptr, *sg = nullptr;
      if (c.ti->GetFieldName(cur, fs[i], &nm, &sg, nullptr) == JVMTI_ERROR_NONE && nm && sg && std::strcmp(nm, name) == 0) {
        jint mods = 0;
        if (c.ti->GetFieldModifiers(cur, fs[i], &mods) == JVMTI_ERROR_NONE && !(mods & 0x0008)) {  // no estatico
          out.found = true;
          out.fid = fs[i];
          out.sig = sg;
          found = true;
        }
      }
      dealloc(c.ti, nm);
      dealloc(c.ti, sg);
    }
    dealloc(c.ti, fs);
    if (found) { if (owned) c.jni->DeleteLocalRef(cur); return true; }
    jclass sup = c.jni->GetSuperclass(cur);
    if (owned) c.jni->DeleteLocalRef(cur);
    cur = sup;
    owned = true;
  }
  if (owned && cur) c.jni->DeleteLocalRef(cur);
  return false;
}

// Campo `name` de la clase de `o` (o de sus superclases) por JVMTI: el descriptor no hace falta y no se usa GetFieldID
// (que construiria un NoSuchFieldError si el campo no existe: codigo Java dentro del callback). Con cache por
// (clase, nombre), tambien negativa: pensado para ganchos poco frecuentes o con pocas clases distintas.
bool findField(Ctx& c, jobject o, const char* name, jfieldID& fid, std::string& sig) {
  jclass k = c.jni->GetObjectClass(o);
  if (!k) return false;
  char* csig = nullptr;
  std::string key;
  if (c.ti->GetClassSignature(k, &csig, nullptr) == JVMTI_ERROR_NONE && csig) key = std::string(csig) + " " + name;
  dealloc(c.ti, csig);
  if (!key.empty()) {
    std::lock_guard<std::mutex> g(gFieldMu);
    if (gFieldCache) {
      auto it = gFieldCache->find(key);
      if (it != gFieldCache->end()) {
        c.jni->DeleteLocalRef(k);
        if (!it->second.found) return false;
        fid = it->second.fid;
        sig = it->second.sig;
        return true;
      }
    }
  }
  FieldInfo info;
  scanField(c, k, name, info);
  c.jni->DeleteLocalRef(k);
  if (!key.empty()) {
    std::lock_guard<std::mutex> g(gFieldMu);
    if (!gFieldCache) gFieldCache = new std::unordered_map<std::string, FieldInfo>;
    if (gFieldCache->size() < kFieldCacheMax) (*gFieldCache)[key] = info;
  }
  if (!info.found) return false;
  fid = info.fid;
  sig = info.sig;
  return true;
}

// Campo de objeto `name` de `o` (null si es null o no existe).
jobject objectFieldDyn(Ctx& c, jobject o, const char* name) {
  jfieldID fid = nullptr;
  std::string sig;
  if (!o || !findField(c, o, name, fid, sig) || (sig[0] != 'L' && sig[0] != '[')) return nullptr;
  return c.jni->GetObjectField(o, fid);
}

// INTENT_EXTRAS: "k=v, k=v" de intent.mExtras.mMap.mArray (pares clave/valor) leyendo solo campos. Un Bundle aun
// parcelado (mMap null) se anuncia como "(parcelado)": desparcelarlo ejecutaria codigo del framework.
void writeIntentExtras(Ctx& c, WireWriter& w, int argIdx) {
  jobject in = nullptr;
  if (!paramObject(c, argIdx, in)) { w.valueUnreadable(); return; }
  if (!in) { w.valueNull(); return; }
  jobject bundle = objectFieldDyn(c, in, "mExtras");
  std::string text;
  if (bundle) {
    jobject map = objectFieldDyn(c, bundle, "mMap");
    if (!map) {
      if (objectFieldDyn(c, bundle, "mParcelledData")) text = "(parcelado)";
    } else {
      jobject arr = objectFieldDyn(c, map, "mArray");
      jfieldID sizeF = nullptr;
      std::string sg;
      jint size = 0;
      if (arr && findField(c, map, "mSize", sizeF, sg) && sg == "I") size = c.jni->GetIntField(map, sizeF);
      jint len = arr ? c.jni->GetArrayLength(static_cast<jarray>(arr)) : 0;
      for (jint i = 0; i < size && i < 16 && 2 * i + 1 < len && text.size() < c.maxStr; i++) {
        jobject k = c.jni->GetObjectArrayElement(static_cast<jobjectArray>(arr), 2 * i);
        jobject v = c.jni->GetObjectArrayElement(static_cast<jobjectArray>(arr), 2 * i + 1);
        if (!text.empty()) text += ", ";
        std::string vt = objectText(c.ti, c.jni, v, 128);
        if (vt.size() >= 9 && vt.compare(vt.size() - 9, 9, "LazyValue") == 0) vt = "(parcelado)";  // Parcel$LazyValue
        text += objectText(c.ti, c.jni, k, 64) + "=" + vt;
        c.jni->DeleteLocalRef(k);
        c.jni->DeleteLocalRef(v);
      }
    }
  }
  w.valueString(text, c.maxStr);
}

// Object[] -> "[a, b]" (hasta 16 elementos), cada uno como objectText.
void writeObjectArrayText(Ctx& c, WireWriter& w, jobject arr) {
  if (!arr) { w.valueNull(); return; }
  jint len = c.jni->GetArrayLength(static_cast<jarray>(arr));
  std::string text = "[";
  for (jint i = 0; i < len && i < 16 && text.size() < c.maxStr; i++) {
    jobject e = c.jni->GetObjectArrayElement(static_cast<jobjectArray>(arr), i);
    if (i) text += ", ";
    text += objectText(c.ti, c.jni, e, 128);
    c.jni->DeleteLocalRef(e);
  }
  if (len > 16) text += ", ...";
  text += "]";
  w.valueString(text, c.maxStr);
}

void writeDottedField(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, jobject o, const char* path);

void writeField(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, const Step& s) {
  jobject o = nullptr;
  bool ok = s.a == -1 ? thisObject(c, o) : paramObject(c, s.a, o);
  if (!ok) { w.valueUnreadable(); return; }
  if (!o) { w.valueNull(); return; }
  writeDottedField(c, w, f, o, s.field);
}

// Un campo (con saltos opcionales) por JVMTI: "key" o "this$0.mFile.path". Intermedios null -> null. Nunca GetFieldID.
void writeDottedField(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, jobject o, const char* path) {
  std::string p(path);
  size_t start = 0;
  for (;;) {
    size_t dot = p.find('.', start);
    std::string name = p.substr(start, dot == std::string::npos ? std::string::npos : dot - start);
    jfieldID fid = nullptr;
    std::string sig;
    if (!findField(c, o, name.c_str(), fid, sig)) { w.valueUnreadable(); return; }
    if (dot == std::string::npos) {
      switch (sig[0]) {
        case 'Z': w.valueBool(c.jni->GetBooleanField(o, fid) != 0); break;
        case 'B': w.valueInt(c.jni->GetByteField(o, fid)); break;
        case 'C': w.valueChar(c.jni->GetCharField(o, fid)); break;
        case 'S': w.valueInt(c.jni->GetShortField(o, fid)); break;
        case 'I': w.valueInt(c.jni->GetIntField(o, fid)); break;
        case 'J': w.valueLong(c.jni->GetLongField(o, fid)); break;
        case 'F': w.valueFloat(c.jni->GetFloatField(o, fid)); break;
        case 'D': w.valueDouble(c.jni->GetDoubleField(o, fid)); break;
        default: writeObjectAs(c, w, f, sig.c_str(), c.jni->GetObjectField(o, fid)); break;
      }
      return;
    }
    if (sig[0] != 'L' && sig[0] != '[') { w.valueUnreadable(); return; }
    o = c.jni->GetObjectField(o, fid);
    if (!o) { w.valueNull(); return; }
    start = dot + 1;
  }
}

// Ordinal del paso `idx` entre los pasos ENTRY_* de la lista (indice en Saved::ref).
int entryOrdinal(const Extract& ex, size_t idx) {
  int n = 0;
  for (size_t i = 0; i < idx; i++) {
    StepOp op = ex.steps[i].op;
    if (op == StepOp::EntryArg || op == StepOp::EntryArgText || op == StepOp::EntryBytes || op == StepOp::EntryThisField) n++;
  }
  return n;
}

void writeStep(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, const Step& s, const ReturnSite* site, const Saved* saved,
               int refIdx) {
  switch (s.op) {
    case StepOp::ConstInt: w.valueInt(s.n); return;
    case StepOp::Outcome: w.valueString(!site && saved ? "threw" : "ok", 16); return;
    case StepOp::BufferBytes: {
      jobject o = nullptr;
      if (!paramObject(c, s.a, o)) { w.valueUnreadable(); return; }
      if (!o) { w.valueNull(); return; }
      int64_t total = 0;
      auto one = [&](jobject bb) {
        jfieldID fl = nullptr, fp = nullptr;
        std::string sl, sp;
        if (bb && findField(c, bb, "limit", fl, sl) && findField(c, bb, "position", fp, sp) && sl == "I" && sp == "I")
          total += std::max<jint>(0, c.jni->GetIntField(bb, fl) - c.jni->GetIntField(bb, fp));
      };
      if (c.a->params[static_cast<size_t>(s.a)][0] == '[') {
        jint n = c.jni->GetArrayLength(static_cast<jarray>(o));
        for (jint i = 0; i < n && i < 64; i++) {
          jobject e = c.jni->GetObjectArrayElement(static_cast<jobjectArray>(o), i);
          one(e);
          c.jni->DeleteLocalRef(e);
        }
      } else {
        one(o);
      }
      w.valueLong(total);
      return;
    }
    case StepOp::EntryThisField: {
      if (!saved || refIdx < 0 || refIdx >= kMaxEntryRefs || saved->rState[refIdx] == 0) { w.valueUnreadable(); return; }
      if (saved->rState[refIdx] == 1) { w.valueNull(); return; }
      writeDottedField(c, w, f, saved->ref[refIdx], s.field);
      return;
    }
    case StepOp::IntentExtras: writeIntentExtras(c, w, s.a); return;
    case StepOp::ElapsedUs:  // microsegundos medidos, emitidos como ms con decimales
      if (!saved || !saved->t0) { w.valueUnreadable(); return; }
      w.valueDouble(static_cast<double>((nowNanos() - saved->t0) / 1000ull) / 1000.0);
      return;
    case StepOp::EntryArg: case StepOp::EntryArgText: case StepOp::EntryBytes: {
      if (!saved || refIdx < 0 || refIdx >= kMaxEntryRefs || saved->rState[refIdx] == 0) { w.valueUnreadable(); return; }
      if (saved->rState[refIdx] == 1) { w.valueNull(); return; }
      jobject r = saved->ref[refIdx];
      if (s.op == StepOp::EntryBytes) writeByteSlice(c, w, f, static_cast<jbyteArray>(r), saved->rOff[refIdx], saved->rLen[refIdx]);
      else if (s.op == StepOp::EntryArgText) writeObjectArrayText(c, w, r);
      else writeObjectAs(c, w, f, c.a->params[static_cast<size_t>(s.a)].c_str(), r);
      return;
    }
    case StepOp::Arg: {
      size_t i = static_cast<size_t>(s.a);
      if (i >= c.a->slots.size()) { w.valueUnreadable(); return; }
      writeRegister(c, w, f, c.a->params[i], c.a->slots[i]);
      return;
    }
    case StepOp::ArgBytes: {
      jobject arr = nullptr;
      jint off = 0, len = 0;
      if (!paramObject(c, s.a, arr) || !paramInt(c, s.b, off) || !paramInt(c, s.c, len)) { w.valueUnreadable(); return; }
      writeByteSlice(c, w, f, static_cast<jbyteArray>(arr), off, len);
      return;
    }
    case StepOp::Ret:
      if (!site) { w.valueUnreadable(); return; }
      if (site->kind == 'V') { w.valueVoid(); return; }
      writeRegister(c, w, f, c.a->ret, site->reg);
      return;
    case StepOp::RetBytesFromEntry: {
      jint n = 0;
      if (!site || site->kind != 'I' || !saved || !saved->buf || !gLocals ||
          c.ti->GetLocalInt(c.th, 0, site->reg, &n) != JVMTI_ERROR_NONE) {
        w.valueUnreadable();
        return;
      }
      writeByteSlice(c, w, f, static_cast<jbyteArray>(saved->buf), saved->off, std::max<jint>(n, 0));
      return;
    }
    case StepOp::Field: writeField(c, w, f, s); return;
    case StepOp::ThisId: case StepOp::End: return;
  }
}

void emitHook(Ctx& c, uint8_t phase, const Extract& ex, uint64_t objId, const ReturnSite* site, const Saved* saved) {
  int nv = 0;
  for (uint8_t i = 0; i < ex.n; i++) if (ex.steps[i].op != StepOp::ThisId) nv++;
  c.maxStr = hookValueCap(c.maxStr, c.a->nVar[phase], kHookRingBytes);
  c.maxBytes = hookValueCap(c.maxBytes, c.a->nVar[phase], kHookRingBytes);
  size_t cap = std::max(c.maxStr, c.maxBytes);
  std::vector<uint8_t>& f = hookFrame();
  WireWriter w(f);
  w.begin(MSG_HOOK); w.u64(nowNanos()); w.u32(static_cast<uint32_t>(gettid())); w.u16(c.a->hook); w.u8(phase);
  w.u64(objId); w.u8(static_cast<uint8_t>(nv));
  for (uint8_t i = 0; i < ex.n; i++) {
    const Step& s = ex.steps[i];
    if (s.op == StepOp::ThisId) continue;
    if (f.size() + cap + kValueOverhead > kHookRingBytes) { w.valueUnreadable(); continue; }  // red de seguridad
    LocalFrame lf(c.jni);  // las refs locales de cada valor se sueltan enseguida
    if (!lf.ok) { w.valueUnreadable(); continue; }
    writeStep(c, w, f, s, site, saved, entryOrdinal(ex, i));
  }
  w.end();
  emit(f.data(), f.size(), Channel::Hooks);
  releaseHookFrameIfBig();
}

void releaseSaved(JNIEnv* jni, Saved& s) {
  if (s.buf) jni->DeleteGlobalRef(s.buf);
  s.buf = nullptr;
  for (int i = 0; i < kMaxEntryRefs; i++) {
    if (s.ref[i]) jni->DeleteGlobalRef(s.ref[i]);
    s.ref[i] = nullptr;
  }
}

// Descarta los estados de frames que ya no existen (a esta profundidad o mas): salieron por excepcion. Los ganchos con
// OUTCOME (sql.exec) emiten entonces su HOOK de retorno con "threw" (se descubre al siguiente disparo del hilo).
void popFrom(Ctx& c, jint depth) {
  while (tSavedN > 0 && tSaved[tSavedN - 1].depth >= depth) {
    Saved s = tSaved[--tSavedN];
    const HookSpec& hs = gTable[s.a->hook];
    if (hs.onReturn.has(StepOp::Outcome)) {
      Ctx u{c.ti, c.jni, c.th, s.a, c.own, currentMaxStr(), currentMaxBytes()};
      emitHook(u, 1, hs.onReturn, s.objId, nullptr, &s);
    }
    releaseSaved(c.jni, s);
  }
}

void onEntry(Ctx& c, const HookSpec& h) {
  uint64_t objId = 0;
  if (h.onEntry.has(StepOp::ThisId) || (c.a->saveEntry && h.onReturn.has(StepOp::ThisId))) {
    jobject self = nullptr;
    if (thisObject(c, self)) objId = identity(c, self);
  }
  if (c.a->saveEntry) {
    jint depth = 0;
    if (c.ti->GetFrameCount(c.th, &depth) == JVMTI_ERROR_NONE) {
      popFrom(c, depth);
      if (tSavedN == kMaxSaved) {  // lleno: se pierde el mas viejo
        releaseSaved(c.jni, tSaved[0]);
        std::memmove(&tSaved[0], &tSaved[1], sizeof(Saved) * (kMaxSaved - 1));
        tSavedN--;
      }
      Saved s{};
      s.a = c.a;
      s.depth = depth;
      s.objId = objId;
      s.t0 = nowNanos();
      bool gotBuf = false;
      int nref = 0;
      for (uint8_t i = 0; i < h.onReturn.n; i++) {
        const Step& st = h.onReturn.steps[i];
        if (st.op == StepOp::RetBytesFromEntry && !gotBuf) {
          gotBuf = true;
          jobject arr = nullptr;
          jint off = 0;
          if (paramObject(c, st.a, arr) && arr && (st.b < 0 || paramInt(c, st.b, off))) {  // b < 0: offset 0
            s.buf = c.jni->NewGlobalRef(arr);
            s.off = off;
          }
        } else if ((st.op == StepOp::EntryArg || st.op == StepOp::EntryArgText || st.op == StepOp::EntryBytes ||
                    st.op == StepOp::EntryThisField) && nref < kMaxEntryRefs) {
          jobject o = nullptr;
          if (st.op == StepOp::EntryThisField ? thisObject(c, o) : paramObject(c, st.a, o)) {
            if (!o) {
              s.rState[nref] = 1;
            } else if ((s.ref[nref] = c.jni->NewGlobalRef(o)) != nullptr) {
              s.rState[nref] = 2;
            }
          }
          if (st.op == StepOp::EntryBytes && !(paramInt(c, st.b, s.rOff[nref]) && paramInt(c, st.c, s.rLen[nref])))
            s.rState[nref] = 0;
          nref++;
        }
      }
      tSaved[tSavedN++] = s;
    }
  }
  if (c.a->entryEvent) emitHook(c, 0, h.onEntry, objId, nullptr, nullptr);
}

void onReturn(Ctx& c, const HookSpec& h, const ReturnSite& site) {
  Saved saved{};
  bool have = false;
  if (c.a->saveEntry) {
    jint depth = 0;
    if (c.ti->GetFrameCount(c.th, &depth) == JVMTI_ERROR_NONE) {
      popFrom(c, depth + 1);
      if (tSavedN > 0 && tSaved[tSavedN - 1].depth == depth && tSaved[tSavedN - 1].a == c.a) {
        saved = tSaved[--tSavedN];
        have = true;
      }
    }
  }
  if (!have && c.a->cap && c.a->saveEntry) return;  // su entrada se descarto por el tope (ya contado)
  uint64_t objId = have ? saved.objId : 0;
  if (!have && h.onReturn.has(StepOp::ThisId)) {
    jobject self = nullptr;
    if (thisObject(c, self)) objId = identity(c, self);
  }
  emitHook(c, 1, h.onReturn, objId, &site, have ? &saved : nullptr);
  if (have) releaseSaved(c.jni, saved);
}

}  // namespace

void hooksInit(jvmtiEnv* ti, JNIEnv* jni) {
  gTable = hookTable(&gCount);
  if (gCount > 0xFFFF) gCount = 0xFFFF;
  gStatus = new std::atomic<uint8_t>[gCount];
  for (size_t i = 0; i < gCount; i++) gStatus[i].store(kPending);
  auto* byClass = new std::unordered_map<std::string, std::vector<uint16_t>>;

  jvmtiCapabilities caps{};
  ti->GetCapabilities(&caps);
  gLocals = caps.can_access_local_variables;
  bool can = caps.can_generate_breakpoint_events && caps.can_get_bytecodes;
  for (size_t i = 0; i < gCount; i++) {
    std::string why;
    auto id = static_cast<uint16_t>(i);
    if (gTable[i].virt) { setStatus(id, kAvailable, nullptr); continue; }  // sin metodo: solo su HOOK_DEF (events.cpp)
    if (!validateHook(gTable[i], why)) { setStatus(id, kUnavailable, ("gancho invalido: " + why).c_str()); continue; }
    if (!can) { setStatus(id, kUnavailable, "sin capacidad de breakpoints"); continue; }
    (*byClass)[std::string("L") + gTable[i].cls + ";"].push_back(id);
  }
  if (!can || byClass->empty()) { HLOG("ganchos: %zu en la tabla, ninguno armable", gCount); return; }
  gByClass = byClass;  // solo lectura desde aqui

  // ClassPrepare antes de recorrer las cargadas: una clase preparada entre medio se resuelve dos veces (idempotente).
  ti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_BREAKPOINT, nullptr);
  ti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_CLASS_PREPARE, nullptr);

  jint n = 0;
  jclass* ks = nullptr;
  if (ti->GetLoadedClasses(&n, &ks) == JVMTI_ERROR_NONE && ks) {
    for (jint i = 0; i < n; i++) {
      jint st = 0;
      if (ti->GetClassStatus(ks[i], &st) == JVMTI_ERROR_NONE && (st & JVMTI_CLASS_STATUS_PREPARED) &&
          !(st & (JVMTI_CLASS_STATUS_ARRAY | JVMTI_CLASS_STATUS_PRIMITIVE)))
        resolveIfHooked(ti, ks[i]);
      jni->DeleteLocalRef(ks[i]);
    }
    dealloc(ti, ks);
  }

  // Clases del sistema que no estaban cargadas: cargarlas (sin inicializar) para saber si existen en esta version.
  for (const auto& e : *gByClass) {
    uint16_t id = e.second.front();
    if (gStatus[id].load(std::memory_order_acquire) != kPending || !isBootClass(gTable[id].cls)) continue;
    jclass k = jni->FindClass(gTable[id].cls);
    if (!k) {
      jni->ExceptionClear();
      for (uint16_t j : e.second) setStatus(j, kUnavailable, "la clase no existe en esta version");
      continue;
    }
    resolveClass(ti, k, e.second);
    jni->DeleteLocalRef(k);
  }
  HLOG("ganchos: %zu en la tabla, %d metodos armados", gCount, gArmedN.load());
}

std::vector<uint8_t>& hookFrameBuf() { return hookFrame(); }
void hookFrameDone() { releaseHookFrameIfBig(); }

uint64_t hookNowNanos() { return nowNanos(); }

void hooksMarkUnavailable(uint16_t id, const char* why) {
  if (gStatus && id < gCount) setStatus(id, kUnavailable, why, true);
}

void hooksOnClassPrepare(jvmtiEnv* ti, JNIEnv*, jclass k) {
  if (!gByClass) return;
  resolveIfHooked(ti, k);
}

void hooksOnBreakpoint(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation loc) {
  if (!gTable) return;
  const Armed* a = findArmed(m);
  if (!a) return;
  const HookSpec& h = gTable[a->hook];
  ClearOwnException clear{jni, !jni->ExceptionCheck()};  // nunca tocar una excepcion que no sea nuestra
  LocalFrame lf(jni);
  if (!lf.ok) { countDropped(Channel::Hooks); return; }
  if (loc == 0 && a->entryBp) {
    if (a->cap && !a->rate.take(nowNanos())) {  // gancho caliente: el exceso se cuenta y no se procesa
      countDropped(Channel::Hooks);
    } else {
      Ctx c{ti, jni, th, a, clear.own, currentMaxStr(), currentMaxBytes()};
      onEntry(c, h);
    }
  }
  if (h.onReturn.n == 0) return;
  for (const ReturnSite& s : a->sites) {
    if (s.location != loc) continue;
    Ctx c{ti, jni, th, a, clear.own, currentMaxStr(), currentMaxBytes()};
    onReturn(c, h, s);
    break;
  }
}

}  // namespace insp
