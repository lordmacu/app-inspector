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
#include "fieldcache.h"
#include "emitter.h"
#include "hookstate.h"
#include "hooktable.h"
#include "sig.h"
#include "values.h"
#include "wire.h"

#define HLOG(...) __android_log_print(ANDROID_LOG_INFO, "inspector", __VA_ARGS__)

namespace insp {

namespace {

constexpr int kMaxArmed = 4096;
constexpr int kMaxSaved = 16;
// Presupuesto por trama HOOK: ver hookValueCap (hooktable.h).
constexpr size_t kValueOverhead = 4096;  // cabecera de un valor (firma de clase de un OBJECT, etc.)

// Un metodo con breakpoints puestos. Inmutable una vez publicado (salvo la cache de campos); nunca se libera (el
// jmethodID puede quedar invalido si la clase se descarga, pero entonces no dispara).
struct Armed {
  jmethodID m = nullptr;
  uint16_t hook = 0;
  bool isStatic = false;
  bool entryBp = false;      // breakpoint en la location 0
  bool entryEvent = false;   // emite HOOK fase 0
  bool saveEntry = false;    // el retorno usa estado guardado en la entrada
  bool zeroIsTarget = false; // la location 0 es destino de un salto: suprimir entradas repetidas
  bool track = false;        // apila la entrada en tSaved (saveEntry || zeroIsTarget)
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
jclass gByteArray;  // global ref de [B: toda operacion de arreglo se hace solo sobre instancias de [B

// ClassPrepare que llegaron con el hilo ocupado (tBusy) o terminando: se arman en el siguiente callback de ganchos.
std::mutex gDeferMu;
std::vector<jclass> gDeferred;  // global refs
std::atomic<bool> gHasDeferred{false};

// Lo que el retorno necesita de la entrada, por paso de onReturn: refs como global refs (se leen en el retorno: el
// contenido del arreglo o el campo DESPUES de la llamada) y primitivos tal cual. Los registros de argumentos no se
// leen en el retorno: d8/R8 pueden haberlos reutilizado.
struct SavedStep {
  jobject ref;  // global ref (o nullptr)
  jlong prim;   // bits del primitivo (ARG primitivo)
  jint i1, i2;  // offset/largo (ARG_BYTES, RET_BYTES_FROM_ENTRY)
  bool ok;
};
struct Saved {
  int32_t depth;
  const void* key;  // Armed*
  bool ambiguous;   // no se sabe a que llamada pertenece: el retorno no usa lo capturado (UNREADABLE)
  uint64_t objId;
  uint64_t t0;  // instante de la entrada (ELAPSED_US)
  SavedStep st[kMaxSteps];
};

void releaseSaved(JNIEnv* jni, Saved& s) {
  for (SavedStep& st : s.st) {
    if (st.ref) jni->DeleteGlobalRef(st.ref);
    st.ref = nullptr;
    st.ok = false;
  }
}

// Suelta lo capturado de un Saved al salir del ambito (tambien si emitHook lanza).
struct SavedGuard {
  JNIEnv* jni;
  Saved* s;
  ~SavedGuard() { if (s) releaseSaved(jni, *s); }
};
// Tipos triviales: sin destructor thread_local (ver el invariante de agent.cpp). Se vacia en ThreadEnd.
thread_local FrameStack<Saved, kMaxSaved> tSaved;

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

// HOOK_DEF al registro del emisor (nunca por emit). Solo en transiciones de estado (hookTransition): una vez por
// gancho, otra si un gancho "no disponible" aparece luego en otro class loader, y "no disponible" forzado si fallo su
// armado y no le queda otro. La trama se arma ANTES del CAS (si falta memoria, el estado no cambia). Devuelve false si
// el registro rechazo el HOOK_DEF: el gancho queda no disponible y NO se le ponen breakpoints.
bool setStatus(uint16_t id, uint8_t st, const char* why, bool force = false) {
  const HookSpec& h = gTable[id];
  std::string name = st == kHookUnavailable ? std::string(kUnavailablePrefix) + h.name : std::string(h.name);
  std::vector<uint8_t> f;
  WireWriter w(f);
  w.begin(MSG_HOOK_DEF); w.u16(id); w.str(h.category); w.str(name); w.end();
  uint8_t cur = gStatus[id].load(std::memory_order_acquire);
  for (;;) {
    if (!hookTransition(cur, st, force)) return true;
    if (gStatus[id].compare_exchange_weak(cur, st, std::memory_order_acq_rel)) break;
  }
  if (!emitterRegisterHookDef(f.data(), f.size())) {
    gStatus[id].store(kHookUnavailable, std::memory_order_release);
    HLOG("gancho %u %s.%s%s: no disponible - HOOK_DEF rechazado por el registro (sin breakpoints)", id, h.cls, h.method,
         h.sig);
    return false;
  }
  HLOG("gancho %u %s.%s%s: %s%s%s", id, h.cls, h.method, h.sig, st == kHookAvailable ? "activo" : "no disponible",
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
      case StepOp::EntryArgText: case StepOp::IntentExtras: n++; break;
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

bool armedElsewhere(uint16_t id) {
  for (int i = 0; i < std::min(gArmedN.load(std::memory_order_acquire), kMaxArmed); i++) {
    const Armed* a = gArmed[i].load(std::memory_order_acquire);
    if (a && a->hook == id) return true;
  }
  return false;
}

// Pone los breakpoints de un metodo. Con gArmMu tomado.
void arm(jvmtiEnv* ti, uint16_t id, jmethodID m) {
  // Dedup por (m, hook): ClassPrepare + GetLoadedClasses arman la misma clase dos veces. Si un loader de la app se
  // descarga y su ArtMethod* se reutiliza para la misma clase recargada, aqui se saltaria el re-armado (raro).
  for (int i = 0; i < std::min(gArmedN.load(std::memory_order_acquire), kMaxArmed); i++) {
    const Armed* a = gArmed[i].load(std::memory_order_acquire);
    if (a && a->m == m && a->hook == id) return;
  }
  const HookSpec& h = gTable[id];
  jint mods = 0;
  if (ti->GetMethodModifiers(m, &mods) != JVMTI_ERROR_NONE) { setStatus(id, kHookUnavailable, "modificadores"); return; }
  if (mods & (0x0100 | 0x0400)) { setStatus(id, kHookUnavailable, "nativo o abstracto"); return; }  // ACC_NATIVE/ABSTRACT
  int idx = gArmedN.load(std::memory_order_acquire);
  if (idx >= kMaxArmed) { setStatus(id, kHookUnavailable, "tabla de armados llena"); return; }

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

  jint n = 0;
  unsigned char* code = nullptr;
  if (ti->GetBytecodes(m, &n, &code) != JVMTI_ERROR_NONE || !code) {
    setStatus(id, kHookUnavailable, "GetBytecodes");
    return;
  }
  bool wantReturn = h.onReturn.n > 0;
  // El retorno solo lee en vivo el registro del return*; lo demas (ARG, ARG_BYTES, FIELD, THIS_ID, el buffer de
  // RET_BYTES_FROM_ENTRY) se guarda en la entrada. Con solo RET no hace falta breakpoint de entrada.
  const Extract& r = h.onReturn;
  a->saveEntry = r.has(StepOp::Arg) || r.has(StepOp::ArgBytes) || r.has(StepOp::Field) || r.has(StepOp::ThisId) ||
                 r.has(StepOp::RetBytesFromEntry) || r.has(StepOp::EntryArgText) || r.has(StepOp::ElapsedUs) ||
                 r.has(StepOp::Outcome);
  a->cap = hotCap(h);
  a->rate.setLimit(a->cap);
  a->zeroIsTarget = isBranchTarget(code, static_cast<size_t>(n), 0);
  a->track = a->saveEntry || a->zeroIsTarget;
  if (wantReturn || a->zeroIsTarget) a->sites = findReturns(code, static_cast<size_t>(n));  // con bucle: el retorno desapila
  dealloc(ti, code);
  a->entryEvent = h.onEntry.n > 0 || !wantReturn;  // sin pasos: el disparo en la entrada es el evento
  a->entryBp = a->entryEvent || a->track;
  a->nVar[0] = countVar(h.onEntry, *a, false);
  a->nVar[1] = countVar(h.onReturn, *a, true);
  if (a->zeroIsTarget) HLOG("gancho %u: la location 0 es destino de un salto (se suprimen entradas repetidas)", id);

  // El HOOK_DEF va al registro ANTES de cualquier breakpoint: ningun HOOK de este gancho sale sin su definicion.
  if (!setStatus(id, kHookAvailable, nullptr)) return;

  // Publicar antes de poner los breakpoints: uno puede disparar enseguida en otro hilo.
  Armed* pub = a.release();
  gArmed[idx].store(pub, std::memory_order_release);
  gArmedN.store(idx + 1, std::memory_order_release);

  std::vector<jlocation> set;  // los que puso este armado (para deshacerlos si falla alguno)
  bool ok = true;
  auto put = [&](jlocation loc) {
    jvmtiError e = ti->SetBreakpoint(m, loc);
    if (e == JVMTI_ERROR_NONE) set.push_back(loc);
    else if (e != JVMTI_ERROR_DUPLICATE) ok = false;
  };
  if (pub->entryBp) put(0);
  for (const ReturnSite& s : pub->sites)
    if (ok && !(s.location == 0 && pub->entryBp)) put(s.location);
  if (!ok) {
    // Fallo parcial: se deshace todo (un HOOK nunca sale con medio armado) y se despublica (sin liberar: un callback
    // puede estar leyendolo). "No disponible" solo si el gancho no quedo armado en otra clase.
    for (jlocation loc : set) ti->ClearBreakpoint(m, loc);
    gArmed[idx].store(nullptr, std::memory_order_release);
    if (!armedElsewhere(id)) setStatus(id, kHookUnavailable, "SetBreakpoint", true);
    else HLOG("gancho %u: SetBreakpoint fallo en una clase; sigue armado en otra", id);
    return;
  }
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
    else setStatus(id, kHookUnavailable, "el metodo no existe en esta version");
  }
  dealloc(ti, ms);
}

const std::vector<uint16_t>* hookedIds(jvmtiEnv* ti, jclass k) {
  char* sig = nullptr;
  if (ti->GetClassSignature(k, &sig, nullptr) != JVMTI_ERROR_NONE || !sig) return nullptr;
  auto it = gByClass->find(sig);
  dealloc(ti, sig);
  return it != gByClass->end() ? &it->second : nullptr;
}

void resolveIfHooked(jvmtiEnv* ti, jclass k) {
  if (const std::vector<uint16_t>* ids = hookedIds(ti, k)) resolveClass(ti, k, *ids);
}

void drainDeferred(jvmtiEnv* ti, JNIEnv* jni) {
  if (!gHasDeferred.load(std::memory_order_acquire)) return;
  std::vector<jclass> todo;
  {
    std::lock_guard<std::mutex> g(gDeferMu);
    todo.swap(gDeferred);
    gHasDeferred.store(false, std::memory_order_release);
  }
  for (jclass k : todo) {
    resolveIfHooked(ti, k);
    jni->DeleteGlobalRef(k);
  }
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
  bool unwound = false;  // emision tardia de un frame que salio por excepcion (OUTCOME = "threw")
};

bool isByteArray(Ctx& c, jobject o) { return o && gByteArray && c.jni->IsInstanceOf(o, gByteArray); }

// BYTES arr[off..off+len) (acotado al arreglo), cortado en maxBytes con marca y largo original. Si `arr` no es un
// byte[] (registro reutilizado, tabla mal escrita), UNREADABLE: nunca una operacion de arreglo sobre otra cosa.
void writeByteSlice(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, jobject arr, jlong off, jlong len) {
  if (!arr) { w.valueNull(); return; }
  if (!isByteArray(c, arr)) { w.valueUnreadable(); return; }
  auto ba = static_cast<jbyteArray>(arr);
  jlong alen = c.jni->GetArrayLength(ba);
  off = std::max<jlong>(0, std::min(off, alen));
  len = std::max<jlong>(0, std::min(len, alen - off));
  size_t total = static_cast<size_t>(len);
  size_t k = std::min(total, c.maxBytes);
  size_t mark = f.size();
  w.u8(13); w.u8(k < total ? 1 : 0); w.u32(static_cast<uint32_t>(total)); w.u32(static_cast<uint32_t>(k));
  if (k) {
    size_t at = f.size();
    f.resize(at + k);
    c.jni->GetByteArrayRegion(ba, static_cast<jsize>(off), static_cast<jsize>(k), reinterpret_cast<jbyte*>(&f[at]));
    if (c.jni->ExceptionCheck()) {
      c.jni->ExceptionClear();
      f.resize(mark);
      w.valueUnreadable();
    }
  }
}

// Lee el parametro i (en la entrada): ref local u bits del primitivo segun el descriptor.
bool readParam(Ctx& c, int i, SavedStep& st) {
  st = SavedStep{};
  if (!gLocals || i < 0 || static_cast<size_t>(i) >= c.a->slots.size()) return false;
  int slot = c.a->slots[static_cast<size_t>(i)];
  const std::string& d = c.a->params[static_cast<size_t>(i)];
  jvmtiError e;
  switch (d[0]) {
    case 'L': case '[':
      if (!c.own) return false;
      e = c.ti->GetLocalObject(c.th, 0, slot, &st.ref);
      break;
    case 'J': { jlong v = 0; e = c.ti->GetLocalLong(c.th, 0, slot, &v); st.prim = v; break; }
    case 'D': { jdouble v = 0; e = c.ti->GetLocalDouble(c.th, 0, slot, &v); std::memcpy(&st.prim, &v, sizeof v); break; }
    case 'F': { jfloat v = 0; e = c.ti->GetLocalFloat(c.th, 0, slot, &v); std::memcpy(&st.prim, &v, sizeof v); break; }
    default: { jint v = 0; e = c.ti->GetLocalInt(c.th, 0, slot, &v); st.prim = v; break; }
  }
  st.ok = e == JVMTI_ERROR_NONE;
  return st.ok;
}

bool paramInt(Ctx& c, int i, jint& out) {
  SavedStep st;
  if (!readParam(c, i, st) || isRef(c.a->params[static_cast<size_t>(i)].c_str())) return false;
  out = static_cast<jint>(st.prim);
  return true;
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
    writeByteSlice(c, w, f, o, 0, isByteArray(c, o) ? c.jni->GetArrayLength(static_cast<jarray>(o)) : 0);
  } else {
    writeObject(c.ti, c.jni, o, w, c.maxStr);
  }
}

// Valor guardado (o recien leido) segun el descriptor.
void writeValue(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, const std::string& desc, const SavedStep& st) {
  if (!st.ok) { w.valueUnreadable(); return; }
  switch (desc[0]) {
    case 'L': case '[': writeObjectAs(c, w, f, desc.c_str(), st.ref); return;
    case 'J': w.valueLong(st.prim); return;
    case 'D': { jdouble v; std::memcpy(&v, &st.prim, sizeof v); w.valueDouble(v); return; }
    case 'F': { jfloat v; std::memcpy(&v, &st.prim, sizeof v); w.valueFloat(v); return; }
    case 'Z': w.valueBool(st.prim != 0); return;
    case 'C': w.valueChar(static_cast<uint16_t>(st.prim)); return;
    default: w.valueInt(static_cast<jint>(st.prim)); return;
  }
}

// Valor del registro de un return* segun el tipo de retorno (el unico registro que se lee en el retorno).
void writeReturnRegister(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, const ReturnSite& site) {
  if (site.kind == 'V') { w.valueVoid(); return; }
  if (!gLocals) { w.valueUnreadable(); return; }
  const std::string& d = c.a->ret;
  if (isRef(d.c_str())) {
    jobject o = nullptr;
    if (!c.own || c.ti->GetLocalObject(c.th, 0, site.reg, &o) != JVMTI_ERROR_NONE) { w.valueUnreadable(); return; }
    writeObjectAs(c, w, f, d.c_str(), o);
    return;
  }
  writeArg(c.ti, c.jni, c.th, site.reg, static_cast<JType>(d[0]), w, c.maxStr);
}

struct FieldInfo {
  bool found = false;
  jfieldID fid = nullptr;
  std::string sig;
};
std::mutex gFieldMu;
// (clase EXACTA, nombre) -> campo, tambien negativos; la clase es una weak global ref validada con IsSameObject: dos clases
// homonimas de class loaders distintos no comparten jfieldID y una clase descargada deja de acertar (sin fijarla).
FieldCache<jweak, FieldInfo>* gFieldCache;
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
// (clase, nombre), tambien negativa.
bool findField(Ctx& c, jobject o, const char* name, jfieldID& fid, std::string& sig) {
  jclass k = c.jni->GetObjectClass(o);
  if (!k) return false;
  {
    std::lock_guard<std::mutex> g(gFieldMu);
    if (gFieldCache) {
      const FieldInfo* hit =
          gFieldCache->find(name, [&](jweak w) { return c.jni->IsSameObject(w, k) == JNI_TRUE; });
      if (hit) {
        c.jni->DeleteLocalRef(k);
        if (!hit->found) return false;
        fid = hit->fid;
        sig = hit->sig;
        return true;
      }
    }
  }
  FieldInfo info;
  scanField(c, k, name, info);
  jweak weak = c.jni->NewWeakGlobalRef(k);
  c.jni->DeleteLocalRef(k);
  if (weak) {
    std::lock_guard<std::mutex> g(gFieldMu);
    if (!gFieldCache) gFieldCache = new FieldCache<jweak, FieldInfo>(kFieldCacheMax);
    if (!gFieldCache->insert(name, weak, info)) c.jni->DeleteWeakGlobalRef(weak);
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
  SavedStep st;
  if (!readParam(c, argIdx, st)) { w.valueUnreadable(); return; }
  jobject in = st.ref;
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

// BUFFER_BYTES: bytes restantes (limit - position) de un ByteBuffer o de un ByteBuffer[] (hasta 64), solo campos.
void writeBufferBytes(Ctx& c, WireWriter& w, int argIdx) {
  SavedStep st;
  if (!readParam(c, argIdx, st)) { w.valueUnreadable(); return; }
  jobject o = st.ref;
  if (!o) { w.valueNull(); return; }
  int64_t total = 0;
  auto one = [&](jobject bb) {
    jfieldID fl = nullptr, fp = nullptr;
    std::string sl, sp;
    if (bb && findField(c, bb, "limit", fl, sl) && findField(c, bb, "position", fp, sp) && sl == "I" && sp == "I")
      total += std::max<jint>(0, c.jni->GetIntField(bb, fl) - c.jni->GetIntField(bb, fp));
  };
  if (c.a->params[static_cast<size_t>(argIdx)][0] == '[') {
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
}

// Un campo (con saltos opcionales) por JVMTI: "key" o "this$0.mFile.path". Intermedios null -> null. Nunca GetFieldID.
void writeDottedField(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, jobject o, const char* path) {
  if (!o) { w.valueNull(); return; }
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

// Dueño de un FIELD en la entrada: this (-1) o el parametro.
bool fieldOwner(Ctx& c, const Step& s, jobject& o) {
  if (s.a == -1) return thisObject(c, o);
  SavedStep st;
  if (!readParam(c, s.a, st)) return false;
  o = st.ref;
  return true;
}

// Entrada: lee en vivo (location 0, registros intactos).
void writeEntryStep(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, int idx, const Step& s) {
  switch (s.op) {
    case StepOp::Arg: {
      SavedStep st;
      readParam(c, s.a, st);
      writeValue(c, w, f, c.a->params[static_cast<size_t>(s.a)], st);
      return;
    }
    case StepOp::ArgBytes: {
      SavedStep arr;
      jint off = 0, len = 0;
      if (!readParam(c, s.a, arr) || !paramInt(c, s.b, off) || !paramInt(c, s.c, len)) { w.valueUnreadable(); return; }
      writeByteSlice(c, w, f, arr.ref, off, len);
      return;
    }
    case StepOp::Field: {
      jobject o = nullptr;
      if (!fieldOwner(c, s, o)) { w.valueUnreadable(); return; }
      writeDottedField(c, w, f, o, s.field);
      return;
    }
    case StepOp::ConstInt: w.valueInt(s.n); return;
    case StepOp::ConstNull: w.valueNull(); return;
    case StepOp::IntentExtras: writeIntentExtras(c, w, s.a); return;
    case StepOp::BufferBytes: writeBufferBytes(c, w, s.a); return;
    default: w.valueUnreadable(); return;  // RET* no van en la entrada (validateHook)
  }
}

// Retorno: solo el registro de retorno en vivo; todo lo demas sale de lo guardado en la entrada.
void writeReturnStep(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, int idx, const Step& s, const ReturnSite& site,
                     const Saved* saved) {
  const SavedStep* st = saved ? &saved->st[idx] : nullptr;
  switch (s.op) {
    case StepOp::Ret: writeReturnRegister(c, w, f, site); return;
    case StepOp::RetBytesFromEntry: {
      jint n = 0;
      if (!st || !st->ok || site.kind != 'I' || !gLocals || c.ti->GetLocalInt(c.th, 0, site.reg, &n) != JVMTI_ERROR_NONE) {
        w.valueUnreadable();
        return;
      }
      writeByteSlice(c, w, f, st->ref, st->i1, std::max<jint>(n, 0));
      return;
    }
    case StepOp::Arg:
      if (!st) { w.valueUnreadable(); return; }
      writeValue(c, w, f, c.a->params[static_cast<size_t>(s.a)], *st);
      return;
    case StepOp::ArgBytes:
      if (!st || !st->ok) { w.valueUnreadable(); return; }
      writeByteSlice(c, w, f, st->ref, st->i1, st->i2);
      return;
    case StepOp::Field:
      if (!st || !st->ok) { w.valueUnreadable(); return; }
      writeDottedField(c, w, f, st->ref, s.field);
      return;
    case StepOp::ConstInt: w.valueInt(s.n); return;
    case StepOp::ConstNull: w.valueNull(); return;
    case StepOp::ElapsedUs:  // microsegundos medidos, emitidos como ms con decimales
      if (c.unwound || !saved || !saved->t0) { w.valueUnreadable(); return; }  // unwound: se descubrio despues, sin duracion
      w.valueDouble(static_cast<double>((nowNanos() - saved->t0) / 1000ull) / 1000.0);
      return;
    case StepOp::Outcome: w.valueString(c.unwound ? "threw" : "ok", 16); return;
    case StepOp::EntryArgText:
      if (!st || !st->ok) { w.valueUnreadable(); return; }
      writeObjectArrayText(c, w, st->ref);
      return;
    default: w.valueUnreadable(); return;
  }
}

// Guarda en la entrada lo que necesita el paso `s` de onReturn (refs como global refs).
void saveStep(Ctx& c, const Step& s, SavedStep& out) {
  out = SavedStep{};
  SavedStep tmp;
  jobject local = nullptr;
  switch (s.op) {
    case StepOp::Arg:
    case StepOp::EntryArgText:
      if (!readParam(c, s.a, tmp)) return;
      out = tmp;
      local = tmp.ref;
      break;
    case StepOp::ArgBytes:
    case StepOp::RetBytesFromEntry: {
      jint off = 0, len = 0;
      if (!readParam(c, s.a, tmp) || (s.b >= 0 && !paramInt(c, s.b, off))) return;  // b < 0: offset 0
      if (s.op == StepOp::ArgBytes && !paramInt(c, s.c, len)) return;
      local = tmp.ref;
      out.i1 = off;
      out.i2 = len;
      out.ok = true;
      break;
    }
    case StepOp::Field:
      if (!fieldOwner(c, s, local)) return;
      out.ok = true;
      break;
    default: return;
  }
  if (local) {
    out.ref = c.jni->NewGlobalRef(local);
    if (!out.ref) out.ok = false;
  } else {
    out.ref = nullptr;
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
    if (phase == 0) writeEntryStep(c, w, f, i, s);
    else writeReturnStep(c, w, f, i, s, *site, saved);
  }
  w.end();
  emit(f.data(), f.size(), Channel::Hooks);
  releaseHookFrameIfBig();
}

// Libera un estado descartado. Si es de un frame que salio por excepcion (e.depth >= liveFrom) y su gancho tiene OUTCOME
// (sql.exec), emite su HOOK de retorno con "threw": se descubre en el siguiente disparo del hilo.
void releaseDropped(Ctx& c, Saved& e, jint liveFrom) {
  SavedGuard guard{c.jni, &e};  // suelta las refs aunque emitHook lance
  if (e.depth >= liveFrom && !e.ambiguous && e.key) {
    const Armed* a = static_cast<const Armed*>(e.key);
    const HookSpec& hs = gTable[a->hook];
    if (hs.onReturn.has(StepOp::Outcome)) {
      Ctx u{c.ti, c.jni, c.th, a, c.own, currentMaxStr(), currentMaxBytes()};
      u.unwound = true;
      ReturnSite rs{};
      rs.kind = 'V';
      emitHook(u, 1, hs.onReturn, e.objId, &rs, &e);
    }
  }
}

void onEntry(Ctx& c, const HookSpec& h) {
  jint depth = 0;
  bool tracked = c.a->track && c.ti->GetFrameCount(c.th, &depth) == JVMTI_ERROR_NONE;
  if (c.a->track && !tracked && c.a->cap) countDropped(Channel::Hooks);  // sin profundidad no se apila: su retorno no saldra
  // Location 0 como cabeza de un bucle y ya hay una entrada de este metodo a esta profundidad: puede ser otra vuelta
  // del mismo frame o una llamada NUEVA tras otra que salio por excepcion; no se distingue. No se emite la entrada
  // (descarte contado) y el frame queda ambiguo: su retorno sale con UNREADABLE en lo capturado, nunca con datos de
  // otra llamada.
  if (tracked && c.a->zeroIsTarget && tSaved.topIs(depth, c.a)) {
    tSaved.markTopAmbiguous([&](Saved& e) { releaseSaved(c.jni, e); });
    countDropped(Channel::Hooks);
    return;
  }
  uint64_t objId = 0;
  if (h.onEntry.has(StepOp::ThisId) || h.onReturn.has(StepOp::ThisId)) {
    LocalFrame lf(c.jni);
    jobject self = nullptr;
    if (lf.ok && thisObject(c, self)) objId = identity(c, self);
  }
  if (tracked) {
    Saved s{};
    s.depth = depth;
    s.key = c.a;
    s.objId = objId;
    s.t0 = nowNanos();
    if (c.a->saveEntry) {
      LocalFrame lf(c.jni);
      for (uint8_t i = 0; i < h.onReturn.n && lf.ok; i++) saveStep(c, h.onReturn.steps[i], s.st[i]);
    }
    SavedGuard own{c.jni, &s};  // las refs del Saved nuevo se sueltan si push lanza antes de apilarlo
    if (tSaved.push(s, [&](Saved& e) { releaseDropped(c, e, depth); })) countDropped(Channel::Hooks);
    own.s = nullptr;  // apilado: ahora es de tSaved
  }
  if (c.a->entryEvent) emitHook(c, 0, h.onEntry, objId, nullptr, nullptr);
}

void onReturn(Ctx& c, const HookSpec& h, const ReturnSite& site) {
  Saved saved{};
  bool have = false;
  jint depth = 0;
  if (c.a->track && c.ti->GetFrameCount(c.th, &depth) == JVMTI_ERROR_NONE)
    have = tSaved.popMatch(depth, c.a, saved, [&](Saved& e) { releaseDropped(c, e, depth + 1); });
  SavedGuard guard{c.jni, have ? &saved : nullptr};  // se suelta aunque emitHook lance
  if (!have && c.a->cap && c.a->saveEntry) return;  // su entrada se descarto por el tope (ya contado)
  bool usable = have && !saved.ambiguous;
  for (uint8_t i = 0; i < h.onReturn.n; i++)
    if (h.onReturn.steps[i].op == StepOp::Outcome && h.onReturn.steps[i].a == 1) return;  // OUTCOME_THREW_ONLY: retorno normal, nada
  if (h.onReturn.n > 0) emitHook(c, 1, h.onReturn, usable ? saved.objId : 0, &site, usable ? &saved : nullptr);
}

}  // namespace

void hooksInit(jvmtiEnv* ti, JNIEnv* jni) {
  gTable = hookTable(&gCount);
  if (gCount > 0xFFFF) gCount = 0xFFFF;
  gStatus = new std::atomic<uint8_t>[gCount];
  for (size_t i = 0; i < gCount; i++) gStatus[i].store(kHookPending);
  auto* byClass = new std::unordered_map<std::string, std::vector<uint16_t>>;

  jclass ba = jni->FindClass("[B");
  if (ba) { gByteArray = static_cast<jclass>(jni->NewGlobalRef(ba)); jni->DeleteLocalRef(ba); }
  else jni->ExceptionClear();

  jvmtiCapabilities caps{};
  ti->GetCapabilities(&caps);
  gLocals = caps.can_access_local_variables;
  bool can = caps.can_generate_breakpoint_events && caps.can_get_bytecodes && gByteArray;
  for (size_t i = 0; i < gCount; i++) {
    std::string why;
    auto id = static_cast<uint16_t>(i);
    if (gTable[i].virt) { setStatus(id, kHookAvailable, nullptr); continue; }  // sin metodo: solo su HOOK_DEF (events.cpp)
    if (!validateHook(gTable, i, why)) { setStatus(id, kHookUnavailable, ("gancho invalido: " + why).c_str()); continue; }
    if (!can) { setStatus(id, kHookUnavailable, "sin breakpoints"); continue; }
    (*byClass)[std::string("L") + gTable[i].cls + ";"].push_back(id);
  }
  if (!can || byClass->empty()) { HLOG("ganchos: %zu en la tabla, ninguno armable", gCount); return; }
  // El evento Breakpoint (en ART instala un listener global) solo si queda al menos un gancho armable.
  if (ti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_BREAKPOINT, nullptr) != JVMTI_ERROR_NONE) {
    HLOG("ganchos: no se pudo habilitar el evento Breakpoint");
    for (const auto& e : *byClass)
      for (uint16_t j : e.second) setStatus(j, kHookUnavailable, "sin evento Breakpoint");
    return;
  }
  gByClass = byClass;  // solo lectura desde aqui

  // El fin de hilo suelta las global refs guardadas en la entrada (tSaved).
  if (ti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_THREAD_END, nullptr) != JVMTI_ERROR_NONE)
    HLOG("ganchos: no se pudo habilitar ThreadEnd (los estados de hilos muertos no se liberan)");
  // ClassPrepare antes de recorrer las cargadas: una clase preparada entre medio se resuelve dos veces (idempotente).
  bool prepare = ti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_CLASS_PREPARE, nullptr) == JVMTI_ERROR_NONE;
  if (!prepare) HLOG("ganchos: no se pudo habilitar ClassPrepare (solo clases ya cargadas o del sistema)");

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
    if (gStatus[id].load(std::memory_order_acquire) != kHookPending) continue;
    if (!isBootClass(gTable[id].cls)) {
      if (!prepare) for (uint16_t j : e.second) setStatus(j, kHookUnavailable, "sin ClassPrepare");
      continue;
    }
    jclass k = jni->FindClass(gTable[id].cls);
    if (!k) {
      jni->ExceptionClear();
      for (uint16_t j : e.second) setStatus(j, kHookUnavailable, "la clase no existe en esta version");
      continue;
    }
    resolveClass(ti, k, e.second);
    jni->DeleteLocalRef(k);
  }
  HLOG("ganchos: %zu en la tabla, %d metodos armados", gCount, gArmedN.load());
}

void hooksOnClassPrepare(jvmtiEnv* ti, JNIEnv* jni, jclass k) {
  if (!gByClass) return;
  drainDeferred(ti, jni);
  resolveIfHooked(ti, k);
}

void hooksDeferClass(jvmtiEnv* ti, JNIEnv* jni, jclass k) {
  if (!gByClass) return;
  if (!hookedIds(ti, k)) return;
  auto g = static_cast<jclass>(jni->NewGlobalRef(k));
  if (!g) return;
  {
    std::lock_guard<std::mutex> lock(gDeferMu);
    gDeferred.push_back(g);
    gHasDeferred.store(true, std::memory_order_release);
  }
  HLOG("ganchos: ClassPrepare de una clase enganchada con el hilo ocupado: se arma en el siguiente callback");
}

void hooksOnBreakpoint(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation loc) {
  if (!gTable) return;
  if (gByClass) drainDeferred(ti, jni);
  const Armed* a = findArmed(m);
  if (!a) return;
  const HookSpec& h = gTable[a->hook];
  ClearOwnException clear{jni, !jni->ExceptionCheck()};  // nunca tocar una excepcion que no sea nuestra
  LocalFrame lf(jni);
  if (!lf.ok) { countDropped(Channel::Hooks); return; }
  if (loc == 0 && a->entryBp) {
    if (a->cap && !a->rate.take(nowNanos())) {  // gancho caliente: el exceso se cuenta y no se procesa
      countDropped(Channel::Hooks);
      if (a->track) {
        // Su retorno no tiene que emparejarse con el Saved viejo de una llamada que lanzo (misma profundidad): se sacan los
        // frames que ya no existen (emitiendo sus "threw") para que popMatch no encuentre nada.
        Ctx c{ti, jni, th, a, clear.own, currentMaxStr(), currentMaxBytes()};
        jint depth = 0;
        if (ti->GetFrameCount(th, &depth) == JVMTI_ERROR_NONE)
          tSaved.popFrom(depth, [&](Saved& e) { releaseDropped(c, e, depth); });
      }
    } else {
      Ctx c{ti, jni, th, a, clear.own, currentMaxStr(), currentMaxBytes()};
      onEntry(c, h);
    }
  }
  for (const ReturnSite& s : a->sites) {
    if (s.location != loc) continue;
    Ctx c{ti, jni, th, a, clear.own, currentMaxStr(), currentMaxBytes()};
    onReturn(c, h, s);
    break;
  }
}

uint64_t hookNowNanos() { return nowNanos(); }

void hooksMarkUnavailable(uint16_t id, const char* why) {
  if (gStatus && id < gCount) setStatus(id, kHookUnavailable, why, true);
}

std::vector<uint8_t>& hookFrameBuf() { return hookFrame(); }
void hookFrameDone() { releaseHookFrameIfBig(); }

void hooksOnThreadEnd(JNIEnv* jni) {
  tSaved.clear([&](Saved& e) { releaseSaved(jni, e); });
}

}  // namespace insp
