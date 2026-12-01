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
  bool wantId = false;          // THIS_ID o ID_FIELD en alguna fase
  jfieldID idField = nullptr;   // ID_FIELD resuelto en la clase del metodo (nullptr: el objId es this)
};

const HookSpec* gTable;
size_t gCount;
std::atomic<uint8_t>* gStatus;
std::unordered_map<std::string, std::vector<uint16_t>>* gByClass;  // "Lcom/x/Y;" -> hookIds; solo lectura tras init
std::mutex gArmMu;
std::atomic<Armed*> gArmed[kMaxArmed];
std::atomic<int> gArmedN{0};
bool gLocals;
int gConnHook = -1;  // hookId del gancho virtual net.conn
ConnSeenSet gSeen;   // objIds ya anunciados con net.conn

// Campos de java.nio.Buffer/ByteBuffer y java.net.DatagramPacket (clases de arranque: los jfieldID no caducan).
struct NetFields {
  bool buf = false, packet = false;
  jfieldID position = nullptr, hb = nullptr, offset = nullptr;
  jfieldID pBuf = nullptr, pOffset = nullptr, pLength = nullptr;
} gNet;

// Estado guardado en la entrada para el retorno (por hilo). Tipos triviales: sin destructor thread_local (ver el
// invariante de agent.cpp); las global refs que queden al morir el hilo se pierden (acotadas por kMaxSaved).
struct Saved {
  const Armed* a;
  jint depth;
  jobject buf;  // global ref (o nullptr): byte[] de RET_BYTES_FROM_ENTRY, ByteBuffer de BUF_FROM_ENTRY o DatagramPacket
  jint off;     // offset del byte[] o position del ByteBuffer en la entrada
  uint64_t objId;
  bool skip;    // kHookInner llamado debajo de un kHookOuter: el retorno no emite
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
    HLOG("gancho %u %s: no disponible - HOOK_DEF rechazado por el registro (sin breakpoints)", id, h.name);
    return false;
  }
  HLOG("gancho %u %s %s.%s%s: %s%s%s", id, h.name, h.cls ? h.cls : "(virtual)", h.method ? h.method : "",
       h.sig ? h.sig : "", st == kAvailable ? "activo" : "no disponible", why ? " - " : "", why ? why : "");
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
      case StepOp::ArgBytes: case StepOp::RetBytesFromEntry: case StepOp::BufFromEntry: case StepOp::Packet: n++; break;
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

// Campo de instancia declarado en k con ese nombre y firma (solo JVMTI); nullptr si no esta.
jfieldID declaredField(jvmtiEnv* ti, jclass k, const char* name, const char* sig) {
  jint n = 0;
  jfieldID* fs = nullptr;
  if (!k || ti->GetClassFields(k, &n, &fs) != JVMTI_ERROR_NONE) return nullptr;
  jfieldID found = nullptr;
  for (jint i = 0; i < n && !found; i++) {
    char *fn = nullptr, *fsig = nullptr;
    if (ti->GetFieldName(k, fs[i], &fn, &fsig, nullptr) == JVMTI_ERROR_NONE && fn && fsig &&
        std::strcmp(fn, name) == 0 && std::strcmp(fsig, sig) == 0) {
      jint mods = 0;
      if (ti->GetFieldModifiers(k, fs[i], &mods) == JVMTI_ERROR_NONE && !(mods & 0x0008)) found = fs[i];
    }
    dealloc(ti, fn);
    dealloc(ti, fsig);
  }
  dealloc(ti, fs);
  return found;
}

const Step* findStep(const Extract& ex, StepOp op) {
  for (uint8_t i = 0; i < ex.n; i++)
    if (ex.steps[i].op == op) return &ex.steps[i];
  return nullptr;
}

// Pone los breakpoints de un metodo. Con gArmMu tomado.
void arm(jvmtiEnv* ti, jclass k, uint16_t id, jmethodID m) {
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
  a->wantId = h.onEntry.has(StepOp::ThisId) || h.onEntry.has(StepOp::IdField) || h.onReturn.has(StepOp::ThisId) ||
              h.onReturn.has(StepOp::IdField);
  const Step* idf = findStep(h.onEntry, StepOp::IdField);
  if (!idf) idf = findStep(h.onReturn, StepOp::IdField);
  if (idf) {
    a->idField = declaredField(ti, k, idf->field, idf->fieldSig);
    if (!a->idField) HLOG("gancho %u %s: campo %s no esta en la clase; objId = this", id, h.name, idf->field);
  }
  a->saveEntry = h.onReturn.has(StepOp::RetBytesFromEntry) || h.onReturn.has(StepOp::BufFromEntry) ||
                 h.onReturn.has(StepOp::Packet) || h.onReturn.has(StepOp::ThisId) || h.onReturn.has(StepOp::IdField) ||
                 ((h.flags & kHookInner) && wantReturn);  // recordar el "callado" hasta el retorno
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
    if (found) arm(ti, k, id, found);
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
  int64_t bytesTotal = -1;  // largo original del ultimo BYTES escrito (-1: ninguno o ilegible)
};

// BYTES arr[off..off+len) (acotado al arreglo), cortado en maxBytes con marca y largo original.
void writeByteSlice(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, jbyteArray arr, jlong off, jlong len) {
  if (!arr) { w.valueNull(); return; }
  jlong alen = c.jni->GetArrayLength(arr);
  off = std::max<jlong>(0, std::min(off, alen));
  len = std::max<jlong>(0, std::min(len, alen - off));
  size_t total = static_cast<size_t>(len);
  c.bytesTotal = static_cast<int64_t>(total);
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

void writeField(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, const Step& s) {
  jobject o = nullptr;
  bool ok = s.a == -1 ? thisObject(c, o) : paramObject(c, s.a, o);
  if (!ok) { w.valueUnreadable(); return; }
  if (!o) { w.valueNull(); return; }
  jclass k = c.jni->GetObjectClass(o);
  jfieldID fid = k ? c.jni->GetFieldID(k, s.field, s.fieldSig) : nullptr;
  if (!fid) { c.jni->ExceptionClear(); w.valueUnreadable(); return; }
  switch (s.fieldSig[0]) {
    case 'Z': w.valueBool(c.jni->GetBooleanField(o, fid) != 0); break;
    case 'B': w.valueInt(c.jni->GetByteField(o, fid)); break;
    case 'C': w.valueChar(c.jni->GetCharField(o, fid)); break;
    case 'S': w.valueInt(c.jni->GetShortField(o, fid)); break;
    case 'I': w.valueInt(c.jni->GetIntField(o, fid)); break;
    case 'J': w.valueLong(c.jni->GetLongField(o, fid)); break;
    case 'F': w.valueFloat(c.jni->GetFloatField(o, fid)); break;
    case 'D': w.valueDouble(c.jni->GetDoubleField(o, fid)); break;
    default: writeObjectAs(c, w, f, s.fieldSig, c.jni->GetObjectField(o, fid)); break;
  }
}

// BYTES de un ByteBuffer en [from, to) de sus posiciones: heap (o directo de Android con arreglo respaldo) por
// hb/offset; directo sin arreglo por GetDirectBufferAddress. Acotado a la capacidad, cortado en maxBytes con marca.
void writeBufSlice(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, jobject buf, jint from, jint to) {
  if (!buf) { w.valueNull(); return; }
  if (!c.own || !gNet.buf) { w.valueUnreadable(); return; }
  jlong n = std::max<jlong>(0, static_cast<jlong>(to) - from);
  jobject hb = c.jni->GetObjectField(buf, gNet.hb);
  if (hb) {
    jint off = c.jni->GetIntField(buf, gNet.offset);
    writeByteSlice(c, w, f, static_cast<jbyteArray>(hb), static_cast<jlong>(off) + from, n);
    return;
  }
  auto* addr = static_cast<const uint8_t*>(c.jni->GetDirectBufferAddress(buf));
  jlong cap = c.jni->GetDirectBufferCapacity(buf);
  if (!addr || cap < 0) { w.valueUnreadable(); return; }
  jlong start = std::max<jlong>(0, std::min<jlong>(from, cap));
  n = std::min(n, cap - start);
  c.bytesTotal = n;
  w.valueBytes(addr + start, static_cast<size_t>(n), c.maxBytes);
}

// BYTES de un DatagramPacket: buf[offset..offset+length].
void writePacket(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, jobject p) {
  if (!p) { w.valueNull(); return; }
  if (!c.own || !gNet.packet) { w.valueUnreadable(); return; }
  jobject arr = c.jni->GetObjectField(p, gNet.pBuf);
  jint off = c.jni->GetIntField(p, gNet.pOffset);
  jint len = c.jni->GetIntField(p, gNet.pLength);
  writeByteSlice(c, w, f, static_cast<jbyteArray>(arr), off, len);
}

void writeStep(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, const Step& s, const ReturnSite* site, const Saved* saved) {
  switch (s.op) {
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
    case StepOp::BufFromEntry: {
      if (!saved || !saved->buf || !c.own || !gNet.buf) { w.valueUnreadable(); return; }
      jint now = c.jni->GetIntField(saved->buf, gNet.position);
      writeBufSlice(c, w, f, saved->buf, saved->off, now);
      return;
    }
    case StepOp::Packet: {
      if (site) {  // retorno: el paquete guardado en la entrada (su length ya es el recibido)
        if (!saved || !saved->buf) { w.valueUnreadable(); return; }
        writePacket(c, w, f, saved->buf);
        return;
      }
      jobject p = nullptr;
      if (!paramObject(c, s.a, p)) { w.valueUnreadable(); return; }
      writePacket(c, w, f, p);
      return;
    }
    case StepOp::Field: writeField(c, w, f, s); return;
    case StepOp::ThisId: case StepOp::IdField: case StepOp::End: return;
  }
}

bool isIdStep(StepOp op) { return op == StepOp::ThisId || op == StepOp::IdField; }

void emitHook(Ctx& c, uint8_t phase, const Extract& ex, uint64_t objId, const ReturnSite* site, const Saved* saved) {
  int nv = 0;
  for (uint8_t i = 0; i < ex.n; i++) if (!isIdStep(ex.steps[i].op)) nv++;
  c.maxStr = hookValueCap(c.maxStr, c.a->nVar[phase], kHookRingBytes);
  c.maxBytes = hookValueCap(c.maxBytes, c.a->nVar[phase], kHookRingBytes);
  size_t cap = std::max(c.maxStr, c.maxBytes);
  std::vector<uint8_t>& f = hookFrame();
  WireWriter w(f);
  w.begin(MSG_HOOK); w.u64(nowNanos()); w.u32(static_cast<uint32_t>(gettid())); w.u16(c.a->hook); w.u8(phase);
  w.u64(objId); w.u8(static_cast<uint8_t>(nv));
  for (uint8_t i = 0; i < ex.n; i++) {
    const Step& s = ex.steps[i];
    if (isIdStep(s.op)) continue;
    if (f.size() + cap + kValueOverhead > kHookRingBytes) { w.valueUnreadable(); continue; }  // red de seguridad
    LocalFrame lf(c.jni);  // las refs locales de cada valor se sueltan enseguida
    if (!lf.ok) { w.valueUnreadable(); continue; }
    writeStep(c, w, f, s, site, saved);
  }
  w.end();
  // Red: una lectura/escritura sin bytes (EOF, handshake del SSLEngine, 0 consumidos) no es trafico: no se emite.
  if ((gTable[c.a->hook].flags & kHookConn) && c.bytesTotal == 0) { releaseHookFrameIfBig(); return; }
  emit(f.data(), f.size(), Channel::Hooks);
  releaseHookFrameIfBig();
}

// --- net.conn: host/puerto de la conexion leidos de campos (solo la primera vez por objId) ---

struct ConnInfo {
  std::string host;
  jint port = -1;
  bool done() const { return !host.empty() && port > 0; }
};

// Campo de instancia por nombre (en la clase de o o sus superclases); sig = su descriptor.
jfieldID fieldByName(Ctx& c, jobject o, const char* name, std::string& sig) {
  jclass k = c.jni->GetObjectClass(o);
  for (int depth = 0; k && depth < 12; depth++) {
    jint n = 0;
    jfieldID* fs = nullptr;
    jfieldID found = nullptr;
    if (c.ti->GetClassFields(k, &n, &fs) == JVMTI_ERROR_NONE) {
      for (jint i = 0; i < n && !found; i++) {
        char *fn = nullptr, *fsig = nullptr;
        if (c.ti->GetFieldName(k, fs[i], &fn, &fsig, nullptr) == JVMTI_ERROR_NONE && fn && fsig &&
            std::strcmp(fn, name) == 0) {
          jint mods = 0;
          if (c.ti->GetFieldModifiers(k, fs[i], &mods) == JVMTI_ERROR_NONE && !(mods & 0x0008)) {
            found = fs[i];
            sig = fsig;
          }
        }
        dealloc(c.ti, fn);
        dealloc(c.ti, fsig);
      }
      dealloc(c.ti, fs);
    }
    if (found) return found;
    k = c.jni->GetSuperclass(k);
  }
  return nullptr;
}

jobject objField(Ctx& c, jobject o, const char* name, std::string* sigOut = nullptr) {
  if (!o) return nullptr;
  std::string sig;
  jfieldID f = fieldByName(c, o, name, sig);
  if (!f || sig.empty() || (sig[0] != 'L' && sig[0] != '[')) return nullptr;
  if (sigOut) *sigOut = sig;
  return c.jni->GetObjectField(o, f);
}

bool intField(Ctx& c, jobject o, const char* name, jint& out) {
  if (!o) return false;
  std::string sig;
  jfieldID f = fieldByName(c, o, name, sig);
  if (!f || sig != "I") return false;
  out = c.jni->GetIntField(o, f);
  return true;
}

bool strField(Ctx& c, jobject o, const char* name, std::string& out) {
  std::string sig;
  jobject s = objField(c, o, name, &sig);
  if (!s || sig != "Ljava/lang/String;") return false;
  const char* u = c.jni->GetStringUTFChars(static_cast<jstring>(s), nullptr);
  if (!u) { c.jni->ExceptionClear(); return false; }
  out = u;
  c.jni->ReleaseStringUTFChars(static_cast<jstring>(s), u);
  return !out.empty();
}

// Texto de un InetAddress: el nombre si lo tiene (resuelto por DNS); si no, la IP (v4 o v6).
std::string inetHost(Ctx& c, jobject ia) {
  if (!ia) return {};
  jobject holder = objField(c, ia, "holder");
  std::string host;
  if (holder && strField(c, holder, "hostName", host)) return host;
  jobject h6 = objField(c, ia, "holder6");
  if (h6) {
    jobject ip = objField(c, h6, "ipaddress");
    if (ip && c.jni->GetArrayLength(static_cast<jarray>(ip)) == 16) {
      uint8_t b[16];
      c.jni->GetByteArrayRegion(static_cast<jbyteArray>(ip), 0, 16, reinterpret_cast<jbyte*>(b));
      if (!c.jni->ExceptionCheck()) return formatIPv6(b);
      c.jni->ExceptionClear();
    }
  }
  jint addr = 0;
  if (holder && intField(c, holder, "address", addr)) return formatIPv4(addr);
  return {};
}

void setHost(ConnInfo& ci, std::string h) { if (ci.host.empty() && !h.empty()) ci.host = std::move(h); }
void setPort(ConnInfo& ci, jint p) { if (ci.port <= 0 && p > 0) ci.port = p; }

// Recorre las formas conocidas (por nombre de campo) hasta tener host y puerto:
//  - socket de Conscrypt (peerHostname/peerPort; si faltan, peerInfoProvider y el socket envuelto) y ConscryptEngine
//    (peerHostname + peerInfoProvider: val$host/val$port o this$0 = el socket);
//  - canales NIO (remoteAddress), Socket/DatagramSocket (impl), SocketImpl y DatagramPacket (address/port),
//    DatagramSocket conectado (connectedAddress/connectedPort), InetSocketAddress (holder: hostname/addr/port).
void resolveConn(Ctx& c, jobject o, ConnInfo& ci, int depth) {
  if (!o || depth > 4 || ci.done()) return;
  LocalFrame lf(c.jni);
  if (!lf.ok) return;
  std::string s, sig;
  jint p = 0;
  if (strField(c, o, "peerHostname", s) || fieldByName(c, o, "peerHostname", sig)) {
    setHost(ci, s);
    if (intField(c, o, "peerPort", p)) setPort(ci, p);
    if (!ci.done()) {
      jobject pip = objField(c, o, "peerInfoProvider");
      std::string h;
      if (pip && strField(c, pip, "val$host", h)) setHost(ci, h);
      if (pip && intField(c, pip, "val$port", p)) setPort(ci, p);
      if (pip) resolveConn(c, objField(c, pip, "this$0"), ci, depth + 1);
    }
    resolveConn(c, objField(c, o, "socket"), ci, depth + 1);
    return;
  }
  jobject holder = objField(c, o, "holder", &sig);
  if (holder && sig == "Ljava/net/InetSocketAddress$InetSocketAddressHolder;") {
    std::string h;
    if (strField(c, holder, "hostname", h)) setHost(ci, h);
    setHost(ci, inetHost(c, objField(c, holder, "addr")));
    if (intField(c, holder, "port", p)) setPort(ci, p);
    return;
  }
  resolveConn(c, objField(c, o, "remoteAddress"), ci, depth + 1);
  jobject ia = objField(c, o, "address", &sig);
  if (ia && sig == "Ljava/net/InetAddress;") {
    setHost(ci, inetHost(c, ia));
    if (intField(c, o, "port", p)) setPort(ci, p);
  }
  jobject ca = objField(c, o, "connectedAddress", &sig);
  if (ca && sig == "Ljava/net/InetAddress;") {
    setHost(ci, inetHost(c, ca));
    if (intField(c, o, "connectedPort", p)) setPort(ci, p);
  }
  resolveConn(c, objField(c, o, "impl"), ci, depth + 1);
}

// Emite net.conn si objId aun no se anuncio y se pudo leer el host de alguno de los candidatos.
void maybeConn(Ctx& c, const HookSpec& h, uint8_t phase, uint64_t objId, jobject a, jobject b) {
  if (gConnHook < 0 || !(h.flags & kHookConn) || !objId || !c.own || gSeen.contains(objId)) return;
  ConnInfo ci;
  resolveConn(c, a, ci, 0);
  resolveConn(c, b, ci, 0);
  if (c.jni->ExceptionCheck()) c.jni->ExceptionClear();
  if (ci.host.empty() || !gSeen.insert(objId)) return;
  std::vector<uint8_t>& f = hookFrame();
  WireWriter w(f);
  w.begin(MSG_HOOK); w.u64(nowNanos()); w.u32(static_cast<uint32_t>(gettid())); w.u16(static_cast<uint16_t>(gConnHook));
  w.u8(phase); w.u64(objId); w.u8(3);
  w.valueString(ci.host, c.maxStr);
  w.valueInt(ci.port);
  w.valueBool((h.flags & kHookTls) != 0);
  w.end();
  emit(f.data(), f.size(), Channel::Hooks);
}

// Un gancho kHookInner (SSLEngine, TCP) llamado debajo de un kHookOuter (stream de ConscryptEngineSocket): esos bytes
// ya salieron en claro como tls.*; no se duplican (ni su cifrado).
bool underOuter(Ctx& c) {
  jvmtiFrameInfo fr[12];
  jint n = 0;
  if (c.ti->GetStackTrace(c.th, 1, 12, fr, &n) != JVMTI_ERROR_NONE) return false;
  for (jint i = 0; i < n; i++) {
    const Armed* a = findArmed(fr[i].method);
    if (a && (gTable[a->hook].flags & kHookOuter)) return true;
  }
  return false;
}

// Objeto que identifica la conexion: this.<ID_FIELD> (o this si falta/null).
jobject idObject(Ctx& c) {
  jobject self = nullptr;
  if (!thisObject(c, self)) return nullptr;
  if (c.a->idField) {
    jobject o = c.jni->GetObjectField(self, c.a->idField);
    if (o) return o;
  }
  return self;
}

void releaseSaved(JNIEnv* jni, Saved& s) {
  if (s.buf) jni->DeleteGlobalRef(s.buf);
  s.buf = nullptr;
}

// Descarta los estados de frames que ya no existen (a esta profundidad o mas): salieron por excepcion.
void popFrom(JNIEnv* jni, jint depth) {
  while (tSavedN > 0 && tSaved[tSavedN - 1].depth >= depth) releaseSaved(jni, tSaved[--tSavedN]);
}

// El argumento i como global ref (para leerlo en el retorno).
jobject saveParam(Ctx& c, int i) {
  jobject o = nullptr;
  return paramObject(c, i, o) && o ? c.jni->NewGlobalRef(o) : nullptr;
}

void onEntry(Ctx& c, const HookSpec& h) {
  bool skip = (h.flags & kHookInner) && underOuter(c);
  uint64_t objId = 0;
  if (!skip && c.a->wantId) {
    jobject id = idObject(c);
    objId = identity(c, id);
    jobject peer = nullptr;
    if (h.peerArg >= 0) paramObject(c, h.peerArg, peer);
    maybeConn(c, h, 0, objId, id, peer);
  }
  if (c.a->saveEntry) {
    jint depth = 0;
    if (c.ti->GetFrameCount(c.th, &depth) == JVMTI_ERROR_NONE) {
      popFrom(c.jni, depth);
      if (tSavedN == kMaxSaved) {  // lleno: se pierde el mas viejo
        releaseSaved(c.jni, tSaved[0]);
        std::memmove(&tSaved[0], &tSaved[1], sizeof(Saved) * (kMaxSaved - 1));
        tSavedN--;
      }
      Saved s{c.a, depth, nullptr, 0, objId, skip};
      for (uint8_t i = 0; i < h.onReturn.n && !skip; i++) {
        const Step& st = h.onReturn.steps[i];
        if (st.op == StepOp::RetBytesFromEntry) {
          jobject arr = nullptr;
          jint off = 0;
          if (paramObject(c, st.a, arr) && arr && paramInt(c, st.b, off)) {
            s.buf = c.jni->NewGlobalRef(arr);
            s.off = off;
          }
          break;
        }
        if (st.op == StepOp::BufFromEntry) {
          s.buf = gNet.buf ? saveParam(c, st.a) : nullptr;
          if (s.buf) s.off = c.jni->GetIntField(s.buf, gNet.position);
          break;
        }
        if (st.op == StepOp::Packet) {
          s.buf = saveParam(c, st.a);
          break;
        }
      }
      tSaved[tSavedN++] = s;
    }
  }
  if (!skip && c.a->entryEvent) emitHook(c, 0, h.onEntry, objId, nullptr, nullptr);
}

void onReturn(Ctx& c, const HookSpec& h, const ReturnSite& site) {
  Saved saved{nullptr, 0, nullptr, 0, 0, false};
  bool have = false;
  if (c.a->saveEntry) {
    jint depth = 0;
    if (c.ti->GetFrameCount(c.th, &depth) == JVMTI_ERROR_NONE) {
      popFrom(c.jni, depth + 1);
      if (tSavedN > 0 && tSaved[tSavedN - 1].depth == depth && tSaved[tSavedN - 1].a == c.a) {
        saved = tSaved[--tSavedN];
        have = true;
      }
    }
  }
  if ((have && saved.skip) || (!have && (h.flags & kHookInner))) {
    if (have) releaseSaved(c.jni, saved);
    return;
  }
  uint64_t objId = have ? saved.objId : 0;
  if (!have && c.a->wantId) objId = identity(c, idObject(c));
  if (objId && (h.flags & kHookConn) && !gSeen.contains(objId)) {
    // Recepcion UDP sin conectar: el remitente recien se conoce al volver (paquete guardado o SocketAddress devuelto).
    jobject ret = nullptr;
    if (site.kind == 'L' && gLocals && c.own) c.ti->GetLocalObject(c.th, 0, site.reg, &ret);
    jobject pkt = have && h.onReturn.has(StepOp::Packet) ? saved.buf : nullptr;
    maybeConn(c, h, 1, objId, pkt, ret);
  }
  emitHook(c, 1, h.onReturn, objId, &site, have ? &saved : nullptr);
  if (have) releaseSaved(c.jni, saved);
}

// jfieldID de Buffer/ByteBuffer/DatagramPacket (clases de arranque). Si falta alguno, esos pasos dan UNREADABLE.
void initNetFields(JNIEnv* jni) {
  auto field = [&](jclass k, const char* name, const char* sig) -> jfieldID {
    jfieldID f = k ? jni->GetFieldID(k, name, sig) : nullptr;
    if (!f) jni->ExceptionClear();
    return f;
  };
  jclass buf = jni->FindClass("java/nio/Buffer");
  if (!buf) jni->ExceptionClear();
  jclass bb = jni->FindClass("java/nio/ByteBuffer");
  if (!bb) jni->ExceptionClear();
  gNet.position = field(buf, "position", "I");
  gNet.hb = field(bb, "hb", "[B");
  gNet.offset = field(bb, "offset", "I");
  gNet.buf = gNet.position && gNet.hb && gNet.offset;
  jclass dp = jni->FindClass("java/net/DatagramPacket");
  if (!dp) jni->ExceptionClear();
  gNet.pBuf = field(dp, "buf", "[B");
  gNet.pOffset = field(dp, "offset", "I");
  gNet.pLength = field(dp, "length", "I");
  gNet.packet = gNet.pBuf && gNet.pOffset && gNet.pLength;
  for (jclass k : {buf, bb, dp}) if (k) jni->DeleteLocalRef(k);
  if (!gNet.buf || !gNet.packet) HLOG("ganchos de red: campos de ByteBuffer=%d DatagramPacket=%d", gNet.buf, gNet.packet);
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
    if (!validateHook(gTable[i], why)) { setStatus(id, kUnavailable, ("gancho invalido: " + why).c_str()); continue; }
    if (!can) { setStatus(id, kUnavailable, "sin capacidad de breakpoints"); continue; }
    if (gTable[i].flags & kHookVirtual) {  // sin metodo: su HOOK_DEF sale ya; lo emite el motor
      if (setStatus(id, kAvailable, nullptr) && std::strcmp(gTable[i].name, kNetConnName) == 0) gConnHook = id;
      continue;
    }
    (*byClass)[std::string("L") + gTable[i].cls + ";"].push_back(id);
  }
  initNetFields(jni);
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
    Ctx c{ti, jni, th, a, clear.own, currentMaxStr(), currentMaxBytes()};
    onEntry(c, h);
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
