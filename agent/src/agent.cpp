// Agente JVMTI: se carga al arrancar la app via wrap.<pkg> + -agentpath (ver docs/notes/2026-11-30-sigsys-child.md).
#include <android/log.h>
#include <jni.h>
#include <link.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <new>
#include <string>
#include <vector>

#include "alloc.h"
#include "apicall.h"
#include "apiwire.h"
#include "bpmux.h"
#include "classdump.h"
#include "emitter.h"
#include "filter.h"
#include "budget.h"
#include "events.h"
#include "hooks.h"
#include "hooktable.h"
#include "ivnet.h"
#include "ivbreak.h"
#include "ivrules.h"
#include "ivstate.h"
#include "ivvalue.h"
#include "jvmti.h"
#include "launchcfg.h"
#include "memthread.h"
#include "nativehook.h"
#include "nativescan.h"
#include "mainrun.h"
#include "options.h"
#include "server.h"
#include "sig.h"
#include "sslhook.h"
#include "mapscloak.h"
#include "statewatch.h"
#include "memcap.h"
#include "values.h"
#include "wire.h"
#include "util.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "inspector", __VA_ARGS__)

namespace {

using namespace insp;

constexpr uint32_t kDefaultMaxStr = 4096;
constexpr uint32_t kMaxMaxStr = 64 * 1024;  // un STRING tiene que caber en el ring (kRingBytes = 128 KiB)
// Tope de BYTES por evento de gancho (CMD_LIMITS v2); igual que STRING, tiene que caber en el ring de ganchos.
constexpr uint32_t kDefaultMaxBytes = 64 * 1024;
constexpr uint32_t kMaxMaxBytes = 64 * 1024;
// Pasado este tamano, los argumentos que faltan van como UNREADABLE: la trama sigue cabiendo en el ring y tFrame
// queda acotado (presupuesto + un valor de a lo sumo kMaxMaxStr + firmas).
constexpr size_t kFrameBudget = kRingBytes - kMaxMaxStr - 4096;
constexpr size_t kCacheBits = 19;
constexpr size_t kCacheSize = size_t{1} << kCacheBits;
constexpr int kMaxProbe = 64;
// Tras un THREAD descartado (ring lleno), el hilo deja pasar N eventos antes de reintentarlo: no rehacer
// GetThreadInfo en cada callback justo cuando la app ya va cargada.
constexpr uint32_t kThreadNameRetryEvents = 1024;
// JVMTI limitado que el Zygote ofrece a apps release (android:debuggable=false): GetEnv(JVMTI_VERSION_1_2 = 0x30010200)
// falla ("runtime is not debuggable") y solo entra este best-effort. Solo lo usa el camino attach (ver commonInit).
constexpr jint kArtTiVersion = 0x70010200;

jvmtiEnv* gTi;
JavaVM* gVm;
Options gOpt;
// Archivo de arranque (cfg=): leido en Agent_OnLoad; sus ganchos se instalan en VMInit y sus exc se suman al filtro
// del launch (launchFilter) en cada desconexion.
LaunchConfig gCfg;
pid_t gActivePid = -1;
bool gCanLocals;
bool gCanTag;
bool gCanAlloc;
bool gCanClassDump;  // can_retransform_classes + can_generate_all_class_hook_events concedidas (CAP_CLASS_DUMP)
bool gCanEarly;  // can_force_early_return (solo con allow intervene)
bool gCanStep;   // can_generate_single_step_events (solo con allow intervene)
bool gCanFieldMod;  // can_generate_field_modification_events (capacidad aparte: sin ella no se anuncia CAP_STATE)
// Intervencion (fase 7): 0 = VMInit aun no decidio, 1 = no disponible (sin permiso o sin breakpoints), 2 = lista.
std::atomic<int> gIvState{0};
std::atomic<bool> gMemOn{false};  // hilo inspector-mem en marcha
uint32_t gCaps;  // bits de AGENT_CAPS (VMInit)
std::atomic<bool> gCapture{false};
std::atomic<uint32_t> gEpoch{0};  // cambia con START y FILTERS: los hilos reinician su profundidad
std::atomic<uint32_t> gMaxStr{kDefaultMaxStr};
std::atomic<uint32_t> gMaxBytes{kDefaultMaxBytes};
std::atomic<uint32_t> gGen{1};  // generacion del filtro: invalida la cache de decisiones
std::atomic<const Filter*> gFilter;
std::mutex gCtlMu;
std::atomic<bool> gCacheFullLogged{false};
// Cambia al conectar un cliente y con START: cada hilo vuelve a emitir su THREAD antes de su siguiente evento
// (asi el cliente conoce el nombre de hilos que nacieron antes de la captura; ver announceThread).
std::atomic<uint32_t> gNamesGen{1};

// Cache jmethodID -> decision del filtro (por generacion) + MethodInfo. Sin locks: open addressing con CAS.
struct CacheEntry {
  std::atomic<jmethodID> key;
  std::atomic<uint32_t> state;  // (gen << 1) | match; 0 = sin calcular
  std::atomic<MethodInfo*> info;
};
CacheEntry* gCache;

thread_local bool tBusy;
// I6: el hilo corre codigo de la app pedido por CALL (inspector-call o --on-main). tBusy sigue puesto (sin traza ni
// ganchos), pero las escrituras de estado (campos vigilados y ganchos `state`) si salen. Dentro de un callback del agente
// (BusyGuard) vuelve a false: lo que el propio agente ejecuta (lectura inicial, recorridos del heap) nunca reentra.
thread_local bool tInCall;
// API_OBSERVE: durante ese CALL solo disparan las capturas armadas (nunca breakpoints, reglas, ivnet ni ganchos comunes).
thread_local bool tObserve;
thread_local uint32_t tCallId;  // reqId del CALL observado en curso (0 = ninguno): marca cada captura con la llamada que la disparó
thread_local int tDepth;
thread_local uint32_t tEpoch;
thread_local uint32_t tTid;
thread_local uint32_t tNamedGen;  // trivial; generacion de gNamesGen para la que este hilo ya emitio THREAD
thread_local uint32_t tNameFailedGen;  // trivial; generacion en la que fallo el ultimo THREAD
thread_local uint32_t tNameRetryIn;    // trivial; eventos que faltan para reintentar el THREAD de tNameFailedGen
thread_local std::vector<uint8_t> tFrame;

// Invariante de orden de thread_local: tFrame (y el bufer de values.cpp) tienen destructor; tRing (emitter.cpp)
// tambien, y es el que marca tDead. frameBuf() construye tRing justo DESPUES de tFrame, asi que su destructor corre
// ANTES (orden inverso de construccion). bionic corre todos los destructores thread_local antes de los de las
// pthread keys, donde ART desadjunta el hilo y puede volver a ejecutar Java (y llamar a los callbacks): para
// entonces tDead ya es true y ningun callback toca un thread_local destruido. Todo acceso a tFrame pasa por aqui.
std::vector<uint8_t>& frameBuf() {
  std::vector<uint8_t>& f = tFrame;
  touchThreadRing();
  f.clear();
  return f;
}

// Tras una trama grande se devuelve la memoria: tFrame no queda inflado para siempre en ese hilo.
void releaseFrameIfBig() {
  if (tFrame.capacity() > kRingBytes) std::vector<uint8_t>().swap(tFrame);
}

struct BusyGuard {  // restaura lo anterior: un callback anidado en una llamada de CALL (tInCall) no apaga su guardia
  bool prevBusy = tBusy, prevCall = tInCall;
  BusyGuard() { tBusy = true; tInCall = false; }
  ~BusyGuard() { tBusy = prevBusy; tInCall = prevCall; }
};


uint32_t tid() { return tTid ? tTid : (tTid = static_cast<uint32_t>(gettid())); }

bool active() { return getpid() == gActivePid; }  // los hijos por fork heredan el agente: se ignoran

void syncDepth() {
  uint32_t e = gEpoch.load(std::memory_order_relaxed);
  if (e != tEpoch) { tEpoch = e; tDepth = 0; }
}


bool classSigOf(JNIEnv* jni, jmethodID m, std::string& out) {
  jclass k = nullptr;
  char* sig = nullptr;
  if (gTi->GetMethodDeclaringClass(m, &k) != JVMTI_ERROR_NONE || !k) return false;
  bool ok = gTi->GetClassSignature(k, &sig, nullptr) == JVMTI_ERROR_NONE && sig;
  if (ok) out = sig;
  dealloc(gTi, sig);
  jni->DeleteLocalRef(k);
  return ok;
}

MethodInfo* buildInfo(jmethodID m, std::string cls) {
  char *name = nullptr, *sig = nullptr;
  if (gTi->GetMethodName(m, &name, &sig, nullptr) != JVMTI_ERROR_NONE || !name || !sig) {
    dealloc(gTi, name);
    dealloc(gTi, sig);
    return nullptr;
  }
  auto* mi = new (std::nothrow) MethodInfo;
  if (mi) try {
    mi->cls = std::move(cls);
    mi->name = name;
    mi->sig = sig;
    mi->sigOk = parseSignature(mi->sig, mi->parsed);
    jint mods = 0, argsSize = 0, maxLocals = 0;
    if (mi->sigOk && gTi->GetMethodModifiers(m, &mods) == JVMTI_ERROR_NONE &&
        gTi->GetArgumentsSize(m, &argsSize) == JVMTI_ERROR_NONE &&
        gTi->GetMaxLocals(m, &maxLocals) == JVMTI_ERROR_NONE) {
      mi->slots = argSlots(mi->parsed, (mods & 0x0008) != 0, maxLocals, argsSize);  // 0x0008 = ACC_STATIC
    }
  } catch (...) {  // sin memoria copiando cadenas: el metodo no se traza (el llamador lo trata como no coincidente)
    delete mi;
    mi = nullptr;
  }
  dealloc(gTi, name);
  dealloc(gTi, sig);
  return mi;
}

// MethodInfo si el metodo pasa el filtro vigente; nullptr si no.
MethodInfo* lookup(JNIEnv* jni, jmethodID m) {
  size_t h = static_cast<size_t>((reinterpret_cast<uintptr_t>(m) >> 3) * 0x9E3779B97F4A7C15ull >> (64 - kCacheBits));
  for (int p = 0; p < kMaxProbe; p++) {
    CacheEntry& e = gCache[(h + p) & (kCacheSize - 1)];
    jmethodID k = e.key.load(std::memory_order_acquire);
    if (!k) {
      jmethodID expected = nullptr;
      k = e.key.compare_exchange_strong(expected, m, std::memory_order_acq_rel) ? m : expected;
    }
    if (k != m) continue;
    uint32_t g = gGen.load(std::memory_order_acquire);  // generacion antes que filtro (setFilter publica al reves)
    uint32_t st = e.state.load(std::memory_order_acquire);
    if ((st >> 1) == g) return (st & 1) ? e.info.load(std::memory_order_acquire) : nullptr;
    const Filter* f = gFilter.load(std::memory_order_acquire);
    MethodInfo* mi = e.info.load(std::memory_order_acquire);
    bool match = false;
    if (mi) {
      match = f->matches(mi->cls);
    } else {
      std::string cls;
      if (classSigOf(jni, m, cls) && f->matches(cls)) {
        if (MethodInfo* built = buildInfo(m, std::move(cls))) {
          MethodInfo* expected = nullptr;
          if (e.info.compare_exchange_strong(expected, built, std::memory_order_acq_rel)) mi = built;
          else { delete built; mi = expected; }
          match = true;
        }
      }
    }
    e.state.store((g << 1) | (match ? 1u : 0u), std::memory_order_release);
    return match ? mi : nullptr;
  }
  // Zona de la tabla saturada: decidir sin cache; si el metodo pasaba el filtro, el evento se pierde y se cuenta.
  std::string cls;
  if (classSigOf(jni, m, cls) && gFilter.load(std::memory_order_acquire)->matches(cls)) {
    countDropped(Channel::Trace, DropWhy::CacheFull);
    if (!gCacheFullLogged.exchange(true)) LOGI("cache de metodos saturada: eventos descartados (ver DROPPED)");
  }
  return nullptr;
}

uint16_t depth16() { return static_cast<uint16_t>(std::min(tDepth, 0xFFFF)); }

// THREAD (u32 tid, str nombre) del hilo actual. Solo JVMTI (no ejecuta Java de la app). true si quedo encolado.
bool emitThreadName(jvmtiEnv* ti, JNIEnv* jni, jthread th) {
  jvmtiThreadInfo info{};
  if (ti->GetThreadInfo(th, &info) != JVMTI_ERROR_NONE) return false;
  if (info.thread_group) jni->DeleteLocalRef(info.thread_group);
  if (info.context_class_loader) jni->DeleteLocalRef(info.context_class_loader);
  struct Name {
    char* p;
    ~Name() { dealloc(gTi, p); }
  } name{info.name};
  std::vector<uint8_t>& f = frameBuf();
  WireWriter w(f);
  w.begin(MSG_THREAD); w.u32(tid()); w.str(name.p ? name.p : ""); w.end();
  return emit(f.data(), f.size());
}

// Si el THREAD se descarto, se reintenta tras kThreadNameRetryEvents eventos (o enseguida si cambia la generacion).
void noteThreadName(uint32_t g, bool ok) {
  if (ok) { tNamedGen = g; return; }
  tNameFailedGen = g;
  tNameRetryIn = kThreadNameRetryEvents;
}

// Antes del primer evento de este hilo para el cliente/captura vigente: su THREAD (nada de [tid] sin nombre aunque
// el hilo naciera antes de encender la captura). Solo sin excepcion Java pendiente; si no, en el siguiente evento.
void announceThread(jvmtiEnv* ti, JNIEnv* jni, jthread th) {
  uint32_t g = gNamesGen.load(std::memory_order_relaxed);
  if (tNamedGen == g || jni->ExceptionCheck()) return;
  if (tNameFailedGen == g && tNameRetryIn > 0) { tNameRetryIn--; return; }
  noteThreadName(g, emitThreadName(ti, jni, th));
}

void methodEntry(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m) {
  MethodInfo* mi = lookup(jni, m);
  if (!mi) return;
  announceThread(ti, jni, th);
  syncDepth();
  ClearOwnException clear{jni, !jni->ExceptionCheck()};  // nunca tocar una excepcion que no sea nuestra
  uint16_t depth = depth16();
  tDepth++;
  LocalFrame lf(jni);
  if (!lf.ok) return;
  size_t maxStr = gMaxStr.load(std::memory_order_relaxed);
  size_t argc = std::min<size_t>(mi->parsed.params.size(), 255);
  std::vector<uint8_t>& f = frameBuf();
  WireWriter w(f);
  w.begin(3); w.u64(monoNs()); w.u32(tid()); w.u16(depth); w.u64(methodKey(mi));
  w.u8(static_cast<uint8_t>(argc));
  for (size_t i = 0; i < argc; i++) {
    if (clear.own && gCanLocals && i < mi->slots.size() && f.size() <= kFrameBudget)
      writeArg(ti, jni, th, mi->slots[i], mi->parsed.params[i], w, maxStr);
    else
      w.valueUnreadable();
  }
  w.end();
  emit(f.data(), f.size());
  releaseFrameIfBig();
}

void methodExit(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jboolean threw, jvalue rv) {
  MethodInfo* mi = lookup(jni, m);
  if (!mi) return;
  announceThread(ti, jni, th);
  syncDepth();
  if (tDepth > 0) tDepth--;
  ClearOwnException clear{jni, !jni->ExceptionCheck()};
  LocalFrame lf(jni);
  if (!lf.ok) return;
  JType ret = mi->sigOk ? mi->parsed.ret : JType::Void;
  bool ref = ret == JType::Object || ret == JType::Array;
  std::vector<uint8_t>& f = frameBuf();
  WireWriter w(f);
  w.begin(4); w.u64(monoNs()); w.u32(tid()); w.u16(depth16()); w.u64(methodKey(mi)); w.u8(threw ? 1 : 0);
  if (threw) w.valueVoid();
  else if (!mi->sigOk || (!clear.own && ref)) w.valueUnreadable();
  else writeReturn(ti, jni, ret, rv, w, gMaxStr.load(std::memory_order_relaxed));
  w.end();
  emit(f.data(), f.size());
  releaseFrameIfBig();
}

// Los callbacks nunca dejan escapar una excepcion C++ (std::terminate tumbaria la app): se descarta y se cuenta.
void JNICALL onMethodEntry(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m) {
  if (tBusy || threadExiting() || !gCapture.load(std::memory_order_relaxed) || !active() || insp::shouldSkipThread(gOpt.traceMain, tid(), static_cast<uint32_t>(getpid()))) return;
  BusyGuard busy;
  try { methodEntry(ti, jni, th, m); } catch (...) { countDropped(Channel::Trace, DropWhy::CppException); }
}

void JNICALL onMethodExit(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jboolean threw, jvalue rv) {
  if (tBusy || threadExiting() || !gCapture.load(std::memory_order_relaxed) || !active() || insp::shouldSkipThread(gOpt.traceMain, tid(), static_cast<uint32_t>(getpid()))) return;
  BusyGuard busy;
  try { methodExit(ti, jni, th, m, threw, rv); } catch (...) { countDropped(Channel::Trace, DropWhy::CppException); }
}

// Ganchos virtuales async.thread.begin/end (fase 6): ids por nombre en VMInit (-1 = sin ganchos o no estan).
std::atomic<int> gThreadBeginHook{-1}, gThreadEndHook{-1};

// HOOK sintetico del hilo actual, como exception.throw: objId = hash del Thread, sin valores. Solo con la captura
// encendida (la categoria async va con ella), proceso activo y sin reentrada (lo miran los callbacks).
void asyncEmitThread(bool begin, JNIEnv*, jthread th) {
  int id = (begin ? gThreadBeginHook : gThreadEndHook).load(std::memory_order_acquire);
  if (id < 0 || hooksUnavailable(static_cast<uint16_t>(id))) return;
  jint hash = 0;
  if (!th || gTi->GetObjectHashCode(th, &hash) != JVMTI_ERROR_NONE) return;
  insp::HookFrameBusy busy;
  std::vector<uint8_t>& f = hookFrameBuf();
  WireWriter w(f);
  w.begin(MSG_HOOK); w.u64(hookNowNanos()); w.u32(tid()); w.u16(static_cast<uint16_t>(id)); w.u8(0);
  w.u64(static_cast<uint32_t>(hash)); w.u8(0);
  w.end();
  if (!emit(f.data(), f.size(), Channel::Hooks)) hooksNoteDrop(static_cast<uint16_t>(id));
  hookFrameDone();
}

void JNICALL onThreadStart(jvmtiEnv* ti, JNIEnv* jni, jthread th) {
  if (tBusy || threadExiting() || !gCapture.load(std::memory_order_relaxed) || !active()) return;
  BusyGuard busy;
  try {
    uint32_t g = gNamesGen.load(std::memory_order_relaxed);
    noteThreadName(g, emitThreadName(ti, jni, th));
    asyncEmitThread(true, jni, th);
  } catch (...) {
    countDropped(Channel::Trace, DropWhy::CppException);
  }
}

// Ganchos (hooks.cpp): siempre activos, no dependen de la captura. Mismas guardias que la traza.
void JNICALL onBreakpoint(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation loc) {
  if (!active()) return;
  if (tBusy && tInCall && !threadExiting()) {  // CALL corriendo codigo de la app: solo los ganchos `state` (I6)
    BusyGuard busy;
    try {
      announceThread(ti, jni, th);
      if (!hooksOnStateBreakpoint(ti, jni, th, m, loc)) {
        if (tObserve) hooksOnBreakpoint(ti, jni, th, m, loc, true);  // API_OBSERVE: solo capturas, nunca iv/reglas/ganchos comunes
        else countDropped(Channel::Hooks, DropWhy::Busy);
      }
    } catch (...) { countDropped(Channel::Hooks, DropWhy::CppException); }
    return;
  }
  if (tBusy || threadExiting()) { countDropped(Channel::Hooks, DropWhy::Busy); return; }  // disparo perdido: contado
  BusyGuard busy;
  try {
    if (apiCallOnBreakpoint(ti, jni, th, m, loc)) return;  // CALL --on-main: corre la llamada en el hilo principal
    announceThread(ti, jni, th);  // el THREAD (canal de traza) antes del HOOK: nada de [tid] sin nombre
    bool forced = hooksOnBreakpoint(ti, jni, th, m, loc);
    // Intervencion: despues de los ganchos (findArmed), los oyentes de bpmux. Un ForceEarlyReturn corta el disparo: si un
    // gancho ya sirvio una lectura falsa, un segundo ForceEarlyReturn en el mismo sitio fallaria.
    if (!forced && gIvState.load(std::memory_order_acquire) == 2) {
      BpListener ls[BpMux::kPerSite];
      size_t n = bpmux().listeners(m, loc, ls, BpMux::kPerSite);
      if (n && ls[n - 1].kind != BpKind::Hook) {
        // Reglas (devolver/argumento) primero; si una devolvio, el metodo ya no corre: no se pausa. Si no, puntos de parada.
        if (ivRulesOnEntry(ti, jni, th, m, ls, n)) hooksForgetFrame(ti, jni, th, m);
        else if (ivBreakOnEntry(ti, jni, th, m, loc, ls, n)) hooksForgetFrame(ti, jni, th, m);  // accion force-return (G3): olvidar el marco falso
      }
    }
  } catch (...) {
    countDropped(Channel::Hooks, DropWhy::CppException);
  }
}

// Paso a paso (fase 7, Task 4): solo del hilo que esta avanzando (SINGLE_STEP se habilita por hilo). Guarda rapida por
// el thread_local de ivbreak; al pararse vuelve a pausar el propio hilo.
void JNICALL onSingleStep(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation loc) {
  if (!active() || tBusy || threadExiting()) return;
  BusyGuard busy;
  try { ivBreakOnSingleStep(ti, jni, th, m, loc); } catch (...) { countDropped(Channel::Hooks, DropWhy::CppException); }
}

// Eventos de excepciones (events.cpp): activos segun exc=, con un tope total (throw + catch) de kExceptionsPerSecond.
RateWindow gExcRate{kExceptionsPerSecond};

// stats=1: cuenta el evento y su tiempo dentro del callback (en el gancho virtual con id `id`; -1 = no se cuenta).
struct ExcStat {
  int id;
  uint64_t t0;
  ~ExcStat() { if (t0 && id >= 0) hooksNoteHit(static_cast<uint16_t>(id), monoNs() - t0); }
};
int gExcThrowHook = -1, gExcCatchHook = -1;

// Estado en vivo (statewatch.cpp): cada escritura de un campo vigilado. Un disparo perdido deja mal el valor actual: se cuenta.
void JNICALL onFieldModification(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation loc, jclass fk, jobject o,
                                 jfieldID f, char type, jvalue v) {
  if (!active()) return;
  if ((tBusy && !tInCall) || threadExiting()) { countDropped(Channel::Hooks, DropWhy::Busy); return; }  // CALL: si (I6)
  BusyGuard busy;
  try {
    announceThread(ti, jni, th);
    stateOnFieldModification(ti, jni, m, loc, fk, o, f, type, v);
  } catch (...) { countDropped(Channel::Hooks, DropWhy::CppException); }
}

void JNICALL onException(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation loc, jobject ex, jmethodID, jlocation) {
  if (tBusy || threadExiting() || !active()) return;
  BusyGuard busy;
  ExcStat stat{gExcThrowHook, gOpt.stats ? monoNs() : 0};
  try {
    if (!gExcRate.take(monoNs())) { countDropped(Channel::Hooks, DropWhy::ExcCap); return; }  // un solo cobro, aqui
    announceThread(ti, jni, th);
    eventsOnException(ti, jni, m, loc, ex);
  } catch (...) { countDropped(Channel::Hooks, DropWhy::CppException); }
}

void JNICALL onExceptionCatch(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation loc, jobject ex) {
  if (tBusy || threadExiting() || !active()) return;
  BusyGuard busy;
  ExcStat stat{gExcCatchHook, gOpt.stats ? monoNs() : 0};
  try {
    if (!gExcRate.take(monoNs())) { countDropped(Channel::Hooks, DropWhy::ExcCap); return; }
    announceThread(ti, jni, th);
    eventsOnExceptionCatch(ti, jni, m, loc, ex);
  } catch (...) { countDropped(Channel::Hooks, DropWhy::CppException); }
}

// webviewdbg=1 (B0b): habilita el debugging del WebView en el hilo UI de ESTE proceso. Una sola vez (flag atomico).
std::atomic<bool> gWvPosted{false};  // true solo cuando el one-shot quedo ENCOLADO (una sola habilitacion efectiva)
std::atomic<bool> gWvWant{false};    // WebView vista pero el encolado fallo (Looper aun no listo): reintentar
std::atomic<int> gWvTries{0};
constexpr int kWvMaxTries = 300;     // reintentos acotados (uno por ClassPrepare)
std::mutex gWvMu;
void webviewEnableOnUi(JNIEnv* jni) {
  jclass c = jni->FindClass("android/webkit/WebView");
  jmethodID m = c ? jni->GetStaticMethodID(c, "setWebContentsDebuggingEnabled", "(Z)V") : nullptr;
  if (c && m) jni->CallStaticVoidMethod(c, m, JNI_TRUE);
  bool err = jni->ExceptionCheck();
  if (err) jni->ExceptionClear();
  if (c) jni->DeleteLocalRef(c);
  LOGI("webviewdbg: setWebContentsDebuggingEnabled(true) %s", c && m && !err ? "ok" : "fallo");
}
void webviewPost(jvmtiEnv* ti, JNIEnv* jni) {
  std::unique_lock<std::mutex> lk(gWvMu, std::try_to_lock);
  if (!lk.owns_lock() || gWvPosted.load()) return;
  bool ok = false;
  try { ok = mainRunOnce(ti, jni, webviewEnableOnUi); } catch (...) {}
  if (ok) { gWvPosted.store(true); gWvWant.store(false); return; }
  gWvWant.store(true);
  int n = gWvTries.fetch_add(1) + 1;
  if (n == kWvMaxTries) { gWvWant.store(false); LOGI("webviewdbg: no se pudo habilitar (Looper no disponible)"); }
}
void webviewOnClassPrepare(jvmtiEnv* ti, JNIEnv* jni, jclass k) {
  if (!gOpt.webviewDbg || gWvPosted.load()) return;
  if (gWvWant.load()) { webviewPost(ti, jni); return; }  // reintento en cualquier clase
  if (gWvTries.load() >= kWvMaxTries) return;
  char* sig = nullptr;
  if (ti->GetClassSignature(k, &sig, nullptr) != JVMTI_ERROR_NONE || !sig) return;
  bool hit = std::strcmp(sig, "Landroid/webkit/WebView;") == 0;
  ti->Deallocate(reinterpret_cast<unsigned char*>(sig));
  if (hit) webviewPost(ti, jni);
}
void webviewScanLoaded(jvmtiEnv* ti, JNIEnv* jni) {
  ti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_CLASS_PREPARE, nullptr);  // idempotente; sin hooks=1 nadie mas lo habilita
  jint n = 0; jclass* cs = nullptr;
  if (ti->GetLoadedClasses(&n, &cs) != JVMTI_ERROR_NONE) return;
  for (jint i = 0; i < n && !gWvPosted.load(); i++) webviewOnClassPrepare(ti, jni, cs[i]);
  for (jint i = 0; i < n; i++) jni->DeleteLocalRef(cs[i]);
  ti->Deallocate(reinterpret_cast<unsigned char*>(cs));
}

void JNICALL onClassPrepare(jvmtiEnv* ti, JNIEnv* jni, jthread, jclass k) {
  if (!active()) return;
  if (gOpt.webviewDbg) webviewOnClassPrepare(ti, jni, k);  // antes de las guardias: no depende de ganchos
  if (tBusy || threadExiting()) {  // no se arma aqui, pero tampoco se pierde: se difiere (y se loguea)
    try { hooksDeferClass(ti, jni, k); } catch (...) { countDropped(Channel::Hooks, DropWhy::CppException); }
    return;
  }
  BusyGuard busy;
  try { hooksOnClassPrepare(ti, jni, k); } catch (...) { countDropped(Channel::Hooks, DropWhy::CppException); }
  // shortcut: una regla pendiente cuya clase se prepara con el hilo ocupado (arriba) no se instala; diferirla como los ganchos si aparece.
  // shortcut (igual que las reglas): un bp pre-armado cuya clase se prepara con el hilo ocupado no se arma; diferirlo si aparece.
  if (gIvState.load(std::memory_order_acquire) == 2) {
    try { ivRulesOnClassPrepare(ti, jni, k); } catch (...) { countDropped(Channel::Hooks, DropWhy::CppException); }
    try { ivBreakOnClassPrepare(ti, jni, k); } catch (...) { countDropped(Channel::Hooks, DropWhy::CppException); }
  }
  // shortcut: una vigilancia de campo cuya clase se prepara con el hilo ocupado (arriba) no se arma; si pasa, se arma al reiniciar la vigilancia (STATE_WATCH idempotente).
  try { stateOnClassPrepare(ti, jni, k); } catch (...) { countDropped(Channel::Hooks, DropWhy::CppException); }
}

// Sin guardia de tBusy/threadExiting: solo toca el estado trivial de ganchos del hilo (tSaved) y suelta global refs.
// async.thread.end solo con las guardias de siempre (un fin de hilo durante otro callback o terminando se pierde).
void JNICALL onThreadEnd(jvmtiEnv* ti, JNIEnv* jni, jthread th) {
  if (!active()) return;
  if (!tBusy && !threadExiting() && gCapture.load(std::memory_order_relaxed)) {
    BusyGuard busy;
    try { asyncEmitThread(false, jni, th); } catch (...) { countDropped(Channel::Hooks, DropWhy::CppException); }
  }
  try { hooksOnThreadEnd(jni); } catch (...) {}
  if (gIvState.load(std::memory_order_acquire) == 2) try { ivBreakOnThreadEnd(ti); } catch (...) {}
}

// Solo los llaman VMInit y el hilo servidor.
void setCapture(bool on) {
  std::lock_guard<std::mutex> g(gCtlMu);
  if (on) { gEpoch.fetch_add(1); gNamesGen.fetch_add(1); }
  gCapture.store(on);
  hooksSetCategoryEnabled(gTi, "async", on);  // traspasos entre hilos solo con captura (fase 6)
  jvmtiEventMode mode = on ? JVMTI_ENABLE : JVMTI_DISABLE;
  jvmtiError a = gTi->SetEventNotificationMode(mode, JVMTI_EVENT_METHOD_ENTRY, nullptr);
  jvmtiError b = gTi->SetEventNotificationMode(mode, JVMTI_EVENT_METHOD_EXIT, nullptr);
  LOGI("captura %s (entry=%d exit=%d)", on ? "encendida" : "apagada", a, b);
}

void setFilter(Filter f) {
  std::lock_guard<std::mutex> g(gCtlMu);
  // shortcut: los filtros viejos no se liberan (un callback puede estar leyendolos); cambian pocas veces por sesion.
  const Filter* cur = gFilter.load(std::memory_order_acquire);
  if (!cur || !(*cur == f)) gFilter.store(new Filter(std::move(f)), std::memory_order_release);  // igual: no se filtra otro Filter en cada reconexion
  gGen.fetch_add(1, std::memory_order_acq_rel);
  gEpoch.fetch_add(1);
}

void cmdStart() { setCapture(true); }
void cmdStop() { setCapture(false); }
void cmdFilters(std::vector<std::string> inc, std::vector<std::string> exc) {
  Filter f;
  f.set(std::move(inc), std::move(exc));
  setFilter(std::move(f));
}
// Filtro del launch: include pedido (si hay, con los inc del cfg) + exclusiones del preset "app" + exc del cfg.
Filter launchFilter() {
  std::vector<std::string> exc = Filter::appExclude();
  exc.insert(exc.end(), gCfg.exclude.begin(), gCfg.exclude.end());
  Filter f;
  f.set(gOpt.include, std::move(exc));
  return f;
}

std::atomic<bool> gScanNewClient{false};  // cliente nuevo: el hilo inspector-scan re-emite NATIVE_LIBS
void cmdConnected() { gNamesGen.fetch_add(1); gScanNewClient.store(true); }
constexpr size_t kHooksAddMaxLines = 64;
// Hilo servidor, DURANTE el comando: la respuesta va a la cola del cliente actual (emitterQueueReply no lleva la
// generacion del cliente; llamarla despues, desde otro hilo, podria entregarla a otro cliente).
void cmdHooksAdd(uint32_t reqId, std::vector<std::string> lines) {
  uint8_t status = 0;
  std::vector<HookAddResult> r;
  // hooksInit corre en VMInit despues de abrir el socket: un cliente muy temprano espera a que termine (acotado).
  for (int i = 0; gOpt.hooks && hooksDynamicState() == 0 && i < 500; i++) usleep(10 * 1000);
  JNIEnv* jni = nullptr;
  if (!gOpt.hooks || hooksDynamicState() != 2 || gVm->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6) != JNI_OK || !jni) {
    status = 2;
  } else if (lines.size() > kHooksAddMaxLines) {
    status = 1;
  } else {
    try {
      hooksAddDynamic(gTi, jni, lines, r);
    } catch (...) {  // sin memoria: nada a medias en la respuesta
      status = 2;
      r.clear();
      LOGI("HOOKS_ADD: error interno");
    }
  }
  std::vector<uint8_t> f;
  WireWriter(f).hooksResult(reqId, status, r);
  if (!emitterQueueReply(f.data(), f.size())) LOGI("HOOKS_ADD %u: respuesta descartada (sin cliente o cola llena)", reqId);
}
// Memoria (fase 5): el hilo servidor solo deposita en el casillero; todo el trabajo es de inspector-mem.
void cmdMem(const MemCmd& c) {
  if (c.type == CMD_ALLOC_STOP && allocStopRequest(c.gen, c.reqId)) return;  // la corrida contesta; no pasa por el casillero
  // NATIVE_HOOK_SET parchea codigo de la app (intervencion): solo con allow intervene (misma compuerta que la fase 7).
  if (c.type == CMD_NATIVE_HOOK_SET && !gCfg.allowIntervene) {
    std::vector<uint8_t> f;
    WireWriter w(f);
    writeReplyStatus(w, c.reqId, 9, 0, 0, "no permitido: la app no tiene permiso de intervenir (allow intervene)");
    for (int i = 0; i < 50 && !emitterReply(c.gen, f.data(), f.size()) && emitterClientGen() == c.gen; i++) usleep(10 * 1000);
    return;
  }
  if (gMemOn.load() && memPost(c)) return;
  uint8_t st = gMemOn.load() ? 1 : 2;
  std::vector<uint8_t> f;
  WireWriter w(f);
  writeReplyStatus(w, c.reqId, st, 0, 0, st == 1 ? "ocupado: hay otra consulta de memoria en curso" : "no soportado");
  // Cada pedido rechazado recibe su respuesta: con la cola llena se reintenta un rato corto (hasta 0,5 s: el hilo
  // servidor no se queda colgado de un cliente que no lee) mientras siga el mismo cliente.
  for (int i = 0; i < 50 && !emitterReply(c.gen, f.data(), f.size()) && emitterClientGen() == c.gen; i++) usleep(10 * 1000);
}
// CALL (fase 9): el permiso `allow call` NO lo controla el servidor (no hay compuerta CAP_CALL), lo decide este hook.
// Sin el permiso, CALL_RESULT status 9 (no permitido). Con el, va al casillero de inspector-call (apiCallPost).
void cmdCall(const ApiCmd& c) {
  if (!gCfg.allowCall) {
    std::vector<uint8_t> f;
    WireWriter w(f);
    writeCallResultHead(w, c.reqId, 9, 0, 0);
    w.valueVoid(); w.str(""); w.str(""); w.end();
    for (int i = 0; i < 50 && !emitterReply(c.gen, f.data(), f.size()) && emitterClientGen() == c.gen; i++) usleep(10 * 1000);
    return;
  }
  apiCallPost(c);
}
void cmdLimits(uint32_t maxStr, bool hasMaxBytes, uint32_t maxBytes) {
  gMaxStr.store(std::min(maxStr, kMaxMaxStr));
  if (hasMaxBytes) gMaxBytes.store(std::min(maxBytes, kMaxMaxBytes));
}
// Deshacer todo (hilo servidor): IV_CLEAR_ALL (motivo 2) o cliente que se va (motivo 3). Se loguea: los e2e lo miden.
void clearAllIv(uint8_t reason) {
  IvSnapshot b = ivSnapshot();
  ivClearAll(gTi, reason);
  IvSnapshot a = ivSnapshot();
  LOGI("intervenir: deshacer todo (motivo %u): reglas %zu -> %zu, puntos %zu -> %zu, red %zu -> %zu, en pausa %zu -> %zu", reason,
       b.rules, a.rules, b.breakpoints, a.breakpoints, b.netRules, a.netRules, b.parked, a.parked);
}

// Intervencion (fase 7, 0x8C-0x96): hilo servidor, durante el comando; siempre termina en un REPLY_STATUS.
void cmdIv(const IvCmd& c) {
  IvReply r;
  if (!gCfg.allowIntervene) {
    r.status = 9;
    r.msg = "no permitido: la app no tiene permiso de intervenir (allow intervene)";
  } else {
    for (int i = 0; gIvState.load() == 0 && i < 500; i++) usleep(10 * 1000);  // VMInit todavia armando (acotado)
    JNIEnv* jni = nullptr;
    if (gIvState.load() != 2 || gVm->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6) != JNI_OK || !jni) {
      r.status = 2;
      r.msg = "no soportado: sin breakpoints (hooks=0 o sin capacidades)";
    } else {
      try {
        switch (c.type) {
          case CMD_IV_RULE_SET: r = ivRulesSet(gTi, jni, c); break;
          case CMD_IV_RULE_CLEAR: r = ivRulesClear(gTi, jni, c.id); break;
          case CMD_IV_NET_RULE_SET: r.status = ivnetRuleSet(c, r.msg); r.count = r.status == 0 ? 1 : 0; break;
          case CMD_IV_NET_RULE_CLEAR: { bool had = ivnetRuleClear(c.id); r.count = had ? 1 : 0; if (!had) { r.status = 3; r.msg = "no existe esa regla de red"; } break; }
          case CMD_IV_BP_SET: r = ivBreakSet(gTi, jni, c); break;
          case CMD_IV_BP_CLEAR: r = ivBreakClear(gTi, c.id); break;
          case CMD_IV_RESUME: r = ivBreakResume(gTi, c); break;
          // IV_INSPECT / IV_SET_LOCAL: el hilo en pausa contesta (IV_FRAME / REPLY_STATUS + IV_EVENT 2). Si no esta en
          // pausa, el servidor contesta status 7 aqui.
          case CMD_IV_INSPECT: if (ivBreakInspect(c)) { if (jni->ExceptionCheck()) jni->ExceptionClear(); return; } r.status = 7; r.msg = "no está en pausa"; break;
          case CMD_IV_SET_LOCAL: if (ivBreakSetLocal(c)) { if (jni->ExceptionCheck()) jni->ExceptionClear(); return; } r.status = 7; r.msg = "no está en pausa"; break;
          case CMD_IV_FORCE_RETURN: if (ivBreakForceReturn(c)) { if (jni->ExceptionCheck()) jni->ExceptionClear(); return; } r.status = 7; r.msg = "no está en pausa"; break;
          case CMD_IV_CLEAR_ALL: clearAllIv(kIvReasonClearAll); r.msg = "todo deshecho"; break;
          default: r.status = 2; r.msg = "no soportado todavía"; break;  // puntos de parada (Task 4)
        }
      } catch (...) {  // sin memoria: el estado nunca queda a medias (las altas publican al final)
        r = IvReply{4, 0, "error interno"};
      }
      if (jni->ExceptionCheck()) jni->ExceptionClear();
    }
  }
  std::vector<uint8_t> f;
  WireWriter w(f);
  writeReplyStatus(w, c.reqId, r.status, r.count, 0, r.msg);
  if (!emitterQueueReply(f.data(), f.size())) LOGI("intervenir %u: respuesta descartada (sin cliente o cola llena)", c.reqId);
}

// Estado en vivo (0x9F-0xA1): hilo servidor, durante el comando; siempre termina en un REPLY_STATUS. No mira allow intervene.
void cmdState(const StateCmd& c) {
  for (int i = 0; !stateReady() && i < 500; i++) usleep(10 * 1000);  // VMInit todavia armando (acotado)
  StateReply r;
  JNIEnv* jni = nullptr;
  if (!stateReady() || gVm->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6) != JNI_OK || !jni) {
    r = {2, 0, "el agente todavía está arrancando"};
  } else {
    try {
      if (c.type == CMD_STATE_FRAMEWORKS) {  // contenedores estandar: pone o quita los breakpoints de la categoria state
        hooksSetCategoryEnabled(gTi, kStateCategory, c.on != 0);
        r = {0, c.on, c.on ? "contenedores encendidos" : "contenedores apagados"};
      } else {
        r = c.type == CMD_STATE_UNWATCH ? stateUnwatch(gTi, jni, c.watchId) : stateWatch(gTi, jni, c);
      }
    } catch (...) {
      r = {4, 0, "error interno"};
    }
    if (jni->ExceptionCheck()) jni->ExceptionClear();
  }
  std::vector<uint8_t> f;
  stateReplyFrame(f, c.reqId, r);
  if (!emitterQueueReply(f.data(), f.size())) LOGI("estado %u: respuesta descartada (sin cliente o cola llena)", c.reqId);
}

// La configuracion es por conexion: al irse el cliente se apaga la captura y vuelven los valores por defecto.
void cmdDisconnected() {
  setCapture(false);
  gMaxStr.store(kDefaultMaxStr);
  gMaxBytes.store(kDefaultMaxBytes);
  setFilter(launchFilter());
  memRequestClear();  // los handles de objeto de este cliente se borran en inspector-mem
  if (gIvState.load() == 2) clearAllIv(kIvReasonDisconnected);  // cliente que se va: la app vuelve a lo normal
  else if (gCfg.allowIntervene) nativeHookClearAll();           // hooks=0: native-hook solo pide allow intervene
}

// Hilo emisor, al final de cada vuelta: diagnosticos al log (nunca desde un callback de la app).
void emitterTick() {
  try { hooksLogStats(); } catch (...) {}
}

void JNICALL emitterThread(jvmtiEnv*, JNIEnv*, void*) {
  emitterLoop(static_cast<uint32_t>(gActivePid), gOpt.process, &gCapture);
}

void JNICALL serverThread(jvmtiEnv*, JNIEnv*, void* arg) {
  static const ServerHooks hooks{cmdStart, cmdStop, cmdFilters, cmdLimits, cmdDisconnected, cmdConnected, cmdHooksAdd, cmdMem, cmdIv, cmdCall, cmdState};
  serverLoop(static_cast<int>(reinterpret_cast<intptr_t>(arg)), gOpt.uid, hooks);
}

// Corre con el lock del loader tomado: sin excepciones hacia libc y pocas asignaciones (solo nombres con ".so"; el
// clasificador los vuelve a mirar por nombre de archivo).
int dlCollect(dl_phdr_info* info, size_t, void* arg) {
  try {
    const char* n = info->dlpi_name;
    if (n && n[0] == '/' && std::strstr(n, ".so")) static_cast<std::vector<std::string>*>(arg)->emplace_back(n);
    return 0;
  } catch (...) { return 1; }
}

// /proc/self/maps (los .so sueltos) + dl_iterate_phdr (los de dentro del APK: maps solo muestra base.apk).
std::vector<NativeLib> scanNativeNow() {
  std::vector<std::string> paths = pathsFromMaps(readMaps());
  paths.reserve(paths.size() + 512);
  dl_iterate_phdr(dlCollect, &paths);
  return scanPaths(paths);
}

// Hilo propio: el escaneo nunca corre en un callback. Escanea al arrancar, cada 200 ms si un gancho lib.load marco
// gNativeDirty (y unas vueltas mas: la marca se pone al ENTRAR a loadLibrary, antes de que el .so este mapeado), cada
// 30 s de respaldo (hooks=0) y al conectar un cliente. Emite solo si el conjunto cambio o hay cliente nuevo.
void JNICALL scanThread(jvmtiEnv*, JNIEnv*, void*) {
  std::vector<NativeLib> last;
  bool first = true;
  bool nativeTlsDone = false;
  bool memCapDone = false;
  bool mapsCloakDone = false;
  int follow = 0;
  uint64_t lastScan = 0;
  for (;;) {
    bool fresh = gNativeDirty.exchange(false);
    bool dirty = fresh;
    if (fresh) follow = 200;  // tras loadLibrary: sondea ~2 s en saltos de 10 ms, para enganchar la .so apenas se mapee (captura la llamada temprana antes de que corra)
    else if (follow > 0) { dirty = true; follow--; }
    bool client = gScanNewClient.exchange(false);
    uint64_t now = monoNs();
    // El escaneo completo (maps + dl_iterate_phdr) mantiene el ritmo viejo de 200 ms; solo los intentos baratos van a 10 ms.
    bool full = first || fresh || client || now - lastScan >= (dirty ? 200'000'000ull : 30'000'000'000ull);
    if (full || dirty) {
      try {
        if (gOpt.nativeTls && !nativeTlsDone) nativeTlsDone = sslHookTry();  // libs recien cargadas
        if (!gOpt.memCapModule.empty() && !memCapDone) memCapDone = memCapTry(gOpt.memCapModule.c_str());  // idem para la captura por GOT
        // Anti-anti-tamper: GOT-patch de open/syscall de libranger para que sus lecturas crudas de maps no
        // vean libopenjdkjvmti. No-op en apps sin libranger (Kino incl.): elfGotHook no reescribe nada.
        if (!mapsCloakDone) mapsCloakDone = mapsCloakTry("ranger");
        nativeHookPrearmTry();  // pre-armados del cfg que esperan su modulo (sin pestillo: VMInit los encola despues de arrancar este hilo)
        if (full) {
          lastScan = now;
          std::vector<NativeLib> cur = scanNativeNow();
          bool changed = !cur.empty() && (first || cur.size() != last.size());
          for (size_t i = 0; !changed && i < cur.size(); i++)
            changed = cur[i].kind != last[i].kind || cur[i].path != last[i].path;
          if (changed || (client && !cur.empty())) {
            std::vector<uint8_t> f;
            WireWriter w(f);
            w.nativeLibs(cur);
            emit(f.data(), f.size(), Channel::Hooks);
            LOGI("nativas: %zu librerias (nuevo=%d)", cur.size(), client ? 1 : 0);
          }
          last = std::move(cur);
          first = false;
        }
      } catch (...) { countDropped(Channel::Hooks, DropWhy::CppException); }
    }
    // 200 ms solo mientras hay marcas recientes; en reposo 1 s. Ventana de carga: una .so cargada por dlopen desde
    // codigo nativo (sin Runtime.loadLibrary0, p. ej. libapp.so de Flutter o WebView) no marca nada: aparece en el
    // respaldo de 30 s o al reconectar.
    struct timespec ts{follow > 0 ? 0 : 1, follow > 0 ? 10'000'000 : 0};
    nanosleep(&ts, nullptr);
  }
}

bool startAgentThread(JNIEnv* jni, const char* name, jvmtiStartFunction fn, void* arg) {
  jclass tc = jni->FindClass("java/lang/Thread");
  jmethodID ctor = tc ? jni->GetMethodID(tc, "<init>", "(Ljava/lang/String;)V") : nullptr;
  jstring n = ctor ? jni->NewStringUTF(name) : nullptr;
  jobject t = n ? jni->NewObject(tc, ctor, n) : nullptr;
  bool ok = t && gTi->RunAgentThread(t, fn, arg, JVMTI_THREAD_NORM_PRIORITY) == JVMTI_ERROR_NONE;
  if (jni->ExceptionCheck()) jni->ExceptionClear();
  if (t) jni->DeleteLocalRef(t);
  if (n) jni->DeleteLocalRef(n);
  if (tc) jni->DeleteLocalRef(tc);
  return ok;
}

uint64_t gLoadNs;  // Agent_OnLoad (CLOCK_MONOTONIC)

// Lo que requiere una VM viva: socket, hilos del agente, ganchos, eventos, captura. Lo llaman VMInit (camino -agentpath
// al arrancar) y Agent_OnAttach (camino attach-agent, con la VM ya inicializada). El llamador garantiza active().
void vmInitSetup(JNIEnv* jni, jthread mainThread) {
  uint64_t t0 = monoNs();
  initValues(jni);
  bpmuxSetEnv(gTi);  // antes de hooksInit: el motor pone sus breakpoints por bpmux
  emitterSetCaps(0);  // antes del servidor: un cliente temprano recibe AGENT_CAPS (0 bits) justo despues de HELLO
  int lfd = serverListen(gActivePid);
  if (lfd < 0) { LOGI("inactivo: motivo=socket @inspector.%d", gActivePid); return; }
  bool ok = startAgentThread(jni, "AppMetricsEmit", emitterThread, nullptr) &&
            startAgentThread(jni, "AppLocalSvc", serverThread, reinterpret_cast<void*>(static_cast<intptr_t>(lfd)));
  LOGI("VMInit pid=%d socket=@inspector.%d hilos=%d trace=%d", gActivePid, gActivePid, ok, gOpt.traceFromStart);
  if (!ok) LOGI("inactivo: motivo=hilos");
  if (ok && !startAgentThread(jni, "LibScanWorker", scanThread, nullptr)) LOGI("escaneo nativo: sin hilo");
  if (ok) {
    hooksSetStats(gOpt.stats);
    // Ids de los ganchos de excepciones antes de que eventsInit habilite los eventos que los leen.
    size_t n = 0;
    const HookSpec* t = hookTable(&n);
    for (size_t i = 0; i < n; i++) {
      if (!(t[i].flags & kHookVirtual)) continue;
      if (std::strcmp(t[i].name, "exception.throw") == 0) gExcThrowHook = static_cast<int>(i);
      if (std::strcmp(t[i].name, "exception.catch") == 0) gExcCatchHook = static_cast<int>(i);
    }
    if (gOpt.hooks) {
      hooksSetIntervene(gCfg.allowIntervene && gCanEarly);  // ALPN (fase 7): solo con permiso y ForceEarlyReturn
      // `frameworks on` (I1): la categoria state nace encendida y los presets del cfg se arman ya con breakpoints, antes de
      // Application.onCreate; si no, las escrituras hasta que conecta la PC (~1 s) se perdian.
      if (gCfg.frameworks && gCanLocals) hooksSetCategoryEnabled(gTi, kStateCategory, true);  // sin locals: ver CAP_STATE_FW
      try { hooksInit(gTi, jni, testHooksFor(gOpt.process)); } catch (...) { LOGI("ganchos: error al iniciar"); }
      try { hooksInitDynamic(gTi, jni, gCfg.hooks); } catch (...) { LOGI("cfg: error al instalar los ganchos"); }
      // Despues de hooksInit (sus HOOK_DEF ya salieron): un START temprano no emite un HOOK sin definicion.
      for (size_t i = 0; i < n; i++) {
        if (!(t[i].flags & kHookVirtual)) continue;
        if (std::strcmp(t[i].name, "async.thread.begin") == 0) gThreadBeginHook.store(static_cast<int>(i));
        if (std::strcmp(t[i].name, "async.thread.end") == 0) gThreadEndHook.store(static_cast<int>(i));
      }
      std::vector<std::string>().swap(gCfg.hooks);
    } else {
      LOGI("ganchos: desactivados (hooks=0)");
    }
    // AGENT_CAPS (fase 5): las capturas solo si el motor de ganchos dinamicos esta listo; las Tasks 3-5 suman sus bits aqui.
    gCaps = gOpt.hooks && hooksDynamicState() == 2 ? CAP_CAPTURE : 0;
    // Heap (Task 3): hilo inspector-mem propio; necesita can_tag_objects.
    if (gCanTag) gMemOn.store(startAgentThread(jni, "HeapSampler", memThreadMain, nullptr));
    if (gMemOn.load()) gCaps |= CAP_HEAP | CAP_HEAP_TEXT | CAP_CLASSES_ASSIGNABLE | CAP_NATIVE_FIND_RANGE | CAP_NHOOK_INSN | CAP_DEX_SCAN | CAP_CLASSES_DECLARES | CAP_CLASSES_ANNOTATIONS | CAP_CLASSES_ALL | (gCanClassDump ? CAP_CLASS_DUMP : 0);  // texto: IterateThroughHeap con callbacks de primitivos (nota del heap, paso 0)
    else LOGI("memoria: no disponible (tags=%d)", gCanTag);
    if (gMemOn.load() && gCanAlloc) gCaps |= CAP_ALLOC;
    // CALL (fase 9): solo con `allow call`. Dos hilos del agente: inspector-call ejecuta, inspector-callwd vigila el tiempo.
    if (gCfg.allowCall) {
      bool c1 = startAgentThread(jni, "AppRpcExec", apiCallThreadMain, nullptr);
      bool c2 = c1 && startAgentThread(jni, "AppRpcWatch", apiCallWatchdogMain, nullptr);
      if (c1 && c2) gCaps |= CAP_CALL | CAP_CALL_OBSERVE;
      else LOGI("call: no se pudieron arrancar los hilos de CALL");
    }
    // Intervencion (fase 7): solo con allow intervene y con breakpoints; el bit 8 (pasos) lo usa la Task 4.
    // native-hook set solo pide allow intervene (no los hooks de Java): su limpieza se registra aparte
    if (gCfg.allowIntervene)
      ivRegisterPart(IvPartKind::NativeHooks, IvPart{[]() -> size_t { return nativeHookInstalled(); }, [](jvmtiEnv*, uint8_t) { nativeHookClearAll(); }});
    // Pre-armados (Ronda 5): los del cfg se arman ya si su modulo esta cargado (libcrypto del sistema lo esta desde zygote) y
    // si no, inspector-scan los reintenta tras cada carga; asi el primer disparo del arranque no se pierde.
    if (gCfg.allowIntervene && !gCfg.nhooks.empty()) {
      nativeHookPrearm(gCfg.nhooks);
      gOnLibLoaded.store(nativeHookPrearmTry, std::memory_order_release);  // al volver loadLibrary, en el hilo de la app: sin carrera
      try { nativeHookPrearmTry(); } catch (...) { LOGI("nhook pre-armado: error al armar"); }
    }
    if (gCfg.allowIntervene && gOpt.hooks && hooksDynamicState() == 2 && ivValueInit(jni)) {
      ivRulesInit(gVm, gCanEarly, gCanLocals);
      ivnetSetCanForceReturn(gCanEarly);
      ivnetSetVm(gVm);
      ivRegisterPart(IvPartKind::Rules, IvPart{ivRulesCount, ivRulesClearAll});
      ivRegisterPart(IvPartKind::NetRules, IvPart{ivnetRuleCount, [](jvmtiEnv*, uint8_t) { ivnetClearAll(); }});
      ivRegisterPart(IvPartKind::Alpn, IvPart{[]() -> size_t { return ivnetAlpnDegrading() ? 1 : 0; }, [](jvmtiEnv*, uint8_t) {}});
      ivBreakInit(gVm, gTi, gCanStep, mainThread);  // registra las partes Breakpoints, Steps y Parked
      gCaps |= CAP_INTERVENE | CAP_HOLD | (gCanEarly ? CAP_EARLY_RETURN : 0) | (gCanStep ? CAP_STEP : 0);
      gIvState.store(2);
      LOGI("intervenir: permitido (devolver=%d pasos=%d)", gCanEarly, gCanStep);
      if (!gCfg.bps.empty()) { try { ivBreakPrearm(gTi, jni, gCfg.bps); } catch (...) { LOGI("bp pre-armado: error al armar"); } }
    } else {
      if (jni->ExceptionCheck()) jni->ExceptionClear();
      gIvState.store(1);
      if (gCfg.allowIntervene) LOGI("intervenir: no disponible (hooks=%d estado=%d)", gOpt.hooks, hooksDynamicState());
    }
    // Estado en vivo: los comandos se aceptan siempre; CAP_STATE solo con la capacidad de modificacion de campos.
    stateInit(gTi, gCanFieldMod);
    gCaps |= CAP_STATE_CMDS | (gCanFieldMod ? CAP_STATE : 0);
    // Contenedores: ganchos dinamicos de categoria state. Sin can_access_local_variables no se lee `this` y todo contenedor
    // saldria con objId 0 (una sola fila): no se anuncia y el Inspector dice que no estan disponibles (T16).
    if (gOpt.hooks && hooksDynamicState() == 2 && gCanLocals) gCaps |= CAP_STATE_FW;
    else if (gOpt.hooks) LOGI("estado: contenedores no disponibles (dinamicos=%d locals=%d)", hooksDynamicState(), gCanLocals);
    emitterSetCaps(gCaps);
    try { stateWatchCfg(gTi, jni, gCfg.watches); } catch (...) { LOGI("estado: error al instalar las vigilancias del cfg"); }
    try { eventsInit(gTi, jni, gOpt.hooks ? gOpt.exc : 0); } catch (...) { LOGI("eventos: error al iniciar"); }
    // Recien ahora el tick del emisor: lee el estado de hooksInit (publicado por el store release de emitterSetTick).
    emitterSetTick(emitterTick);
  }
  if (gOpt.webviewDbg) webviewScanLoaded(gTi, jni);
  if (gOpt.nativeTls) { try { sslHookTry(); } catch (...) { LOGI("nativetls: error al iniciar"); } }
  if (!gOpt.memCapModule.empty()) { try { memCapTry(gOpt.memCapModule.c_str()); } catch (...) { LOGI("memcap: error al iniciar"); } }
  if (ok && gOpt.traceFromStart) setCapture(true);
  uint64_t t1 = monoNs();
  LOGI("tiempos: OnLoad->VMInit %llu ms, VMInit %llu ms", static_cast<unsigned long long>((t0 - gLoadNs) / 1000000),
       static_cast<unsigned long long>((t1 - t0) / 1000000));
}

void JNICALL onVMInit(jvmtiEnv*, JNIEnv* jni, jthread mainThread) {
  if (!active()) return;
  vmInitSetup(jni, mainThread);
}

std::string selfCmdline() {
  char b[256] = {0};
  FILE* f = fopen("/proc/self/cmdline", "re");
  if (!f) return "";
  size_t n = fread(b, 1, sizeof b - 1, f);
  fclose(f);
  return std::string(b, strnlen(b, n));  // hasta el primer \0
}

// Pide las capacidades que necesitamos (de las potenciales). OnLoad: todo o nada (si falla, inactivo). Attach ([live]):
// el Zygote precarga un JVMTI restringido (kArtTiVersion); si el bloque entero no entra, se agregan de a una y se
// sigue con las que haya (socket, pantallas, traza y memoria básica tienen que andar aun con menos). Devuelve false
// solo cuando OnLoad no pudo agregar ninguna. Fija [gCanLocals] con lo efectivamente concedido.
bool addWantedCapabilities(bool live) {
  jvmtiCapabilities pot{};
  gTi->GetPotentialCapabilities(&pot);
  jvmtiCapabilities want{};
  want.can_generate_method_entry_events = pot.can_generate_method_entry_events;
  want.can_generate_method_exit_events = pot.can_generate_method_exit_events;
  want.can_access_local_variables = pot.can_access_local_variables;
  want.can_tag_objects = pot.can_tag_objects;
  want.can_generate_breakpoint_events = pot.can_generate_breakpoint_events;  // ganchos (hooks.cpp)
  want.can_get_bytecodes = pot.can_get_bytecodes;
  want.can_generate_exception_events = pot.can_generate_exception_events;  // eventos (events.cpp)
  want.can_get_line_numbers = pot.can_get_line_numbers;
  want.can_generate_vm_object_alloc_events = pot.can_generate_vm_object_alloc_events;  // alloc.cpp (fase 5)
  if (gCfg.allowCall) want.can_signal_thread = pot.can_signal_thread;  // CALL: InterruptThread al vencer (fase 9)
  if (gCfg.allowIntervene) {  // fase 7: solo con permiso (sin permiso, las mismas capacidades que la fase 6)
    want.can_force_early_return = pot.can_force_early_return;
    want.can_generate_single_step_events = pot.can_generate_single_step_events;
    LOGI("intervenir: potenciales devolver=%d pasos=%d", pot.can_force_early_return, pot.can_generate_single_step_events);
  }
  jvmtiError capErr = gTi->AddCapabilities(&want);
  if (capErr != JVMTI_ERROR_NONE && gCfg.allowIntervene) {  // las extra nunca dejan inactivo al agente
    LOGI("intervenir: AddCapabilities con las extra fallo (%d): sin ellas", capErr);
    want.can_force_early_return = 0;
    want.can_generate_single_step_events = 0;
    capErr = gTi->AddCapabilities(&want);
  }
  if (capErr == JVMTI_ERROR_NONE) {
    gCanEarly = want.can_force_early_return;
    gCanStep = want.can_generate_single_step_events;
    gCanLocals = want.can_access_local_variables;
    gCanTag = want.can_tag_objects;
    gCanAlloc = want.can_generate_vm_object_alloc_events;
    allocSetAvailable(gCanTag && gCanAlloc);
    return true;
  }
  if (!live) { LOGI("inactivo: motivo=capacidades"); return false; }
  // JVMTI restringido del attach: agregar de a una, quedarse con las que entren.
  LOGI("attach: bloque de capacidades rechazado; se agregan de a una (JVMTI restringido)");
#define TRY_CAP(field, label) do { \
    if (want.field) { jvmtiCapabilities c{}; c.field = 1; jvmtiError e = gTi->AddCapabilities(&c); \
      LOGI("attach cap %s: %s (err=%d)", label, e == JVMTI_ERROR_NONE ? "ok" : "denegada", e); } \
  } while (0)
  TRY_CAP(can_generate_method_entry_events, "method_entry");
  TRY_CAP(can_generate_method_exit_events, "method_exit");
  TRY_CAP(can_access_local_variables, "access_local_variables");
  TRY_CAP(can_tag_objects, "tag_objects");
  TRY_CAP(can_generate_breakpoint_events, "breakpoint");
  TRY_CAP(can_get_bytecodes, "get_bytecodes");
  TRY_CAP(can_generate_exception_events, "exception");
  TRY_CAP(can_get_line_numbers, "get_line_numbers");
  TRY_CAP(can_generate_vm_object_alloc_events, "vm_object_alloc");
  TRY_CAP(can_signal_thread, "signal_thread");
  TRY_CAP(can_force_early_return, "force_early_return");
  TRY_CAP(can_generate_single_step_events, "single_step");
#undef TRY_CAP
  jvmtiCapabilities eff{};
  gTi->GetCapabilities(&eff);
  gCanLocals = eff.can_access_local_variables;
  gCanTag = eff.can_tag_objects;
  gCanAlloc = eff.can_generate_vm_object_alloc_events;
  gCanEarly = eff.can_force_early_return;
  gCanStep = eff.can_generate_single_step_events;
  allocSetAvailable(gCanTag && gCanAlloc);
  LOGI("attach capacidades efectivas: entry=%d exit=%d locals=%d tag=%d bp=%d bytecodes=%d exc=%d lines=%d alloc=%d devolver=%d pasos=%d",
       eff.can_generate_method_entry_events, eff.can_generate_method_exit_events, eff.can_access_local_variables,
       eff.can_tag_objects, eff.can_generate_breakpoint_events, eff.can_get_bytecodes,
       eff.can_generate_exception_events, eff.can_get_line_numbers, eff.can_generate_vm_object_alloc_events,
       eff.can_force_early_return, eff.can_generate_single_step_events);
  return true;
}

// Capacidades de CLASS_DUMP, aparte del bloque obligatorio: si el JVMTI (restringido en el attach) no las concede, el agente
// sigue activo y solo no reporta CAP_CLASS_DUMP.
bool addClassDumpCapabilities() {
  jvmtiCapabilities pot{};
  gTi->GetPotentialCapabilities(&pot);
  if (!pot.can_retransform_classes || !pot.can_generate_all_class_hook_events) {
    LOGI("class-dump: el ROM no ofrece retransform/all_class_hook");
    return false;
  }
  jvmtiCapabilities c{};
  c.can_retransform_classes = 1;
  c.can_generate_all_class_hook_events = 1;
  jvmtiError e = gTi->AddCapabilities(&c);
  LOGI("class-dump: %s (err=%d)", e == JVMTI_ERROR_NONE ? "disponible" : "denegado", e);
  return e == JVMTI_ERROR_NONE;
}

// Capacidad aparte (fuera del bloque obligatorio): un ROM sin ella deja el agente activo, solo sin vigilar campos.
bool addFieldModCapability() {
  jvmtiCapabilities pot{};
  gTi->GetPotentialCapabilities(&pot);
  if (!pot.can_generate_field_modification_events) {
    LOGI("estado: el ROM no ofrece can_generate_field_modification_events");
    return false;
  }
  jvmtiCapabilities c{};
  c.can_generate_field_modification_events = 1;
  jvmtiError e = gTi->AddCapabilities(&c);
  LOGI("estado: vigilar campos %s (err=%d)", e == JVMTI_ERROR_NONE ? "disponible" : "denegado", e);
  return e == JVMTI_ERROR_NONE;
}

// Inicialización común de Agent_OnLoad y Agent_OnAttach hasta dejar los callbacks armados. [live]=true en el attach
// (VM ya inicializada): capacidades defensivas y NO se habilita VM_INIT (ya disparó; el llamador corre vmInitSetup a
// mano). Devuelve false si el agente debe quedar inactivo (el llamador devuelve JNI_OK, nunca JNI_ERR).
bool commonInit(JavaVM* vm, char* options, bool live) {
  gLoadNs = monoNs();
  gOpt = parseOptions(options ? options : "");
  std::string cmd = selfCmdline();
  // shouldActivate(): solo el proceso pedido (ver docs/notes/2026-11-30-sigsys-child.md).
  if (gOpt.uid < 0 || gOpt.process.empty() || cmd != gOpt.process) {
    LOGI("inactivo: motivo=%s cmdline=[%s] proc=[%s] uid=%d",
         gOpt.uid < 0 || gOpt.process.empty() ? "opciones" : "cmdline", cmd.c_str(), gOpt.process.c_str(), gOpt.uid);
    return false;
  }
  // Lo antes posible (antes de cargar clases de la app y de Application.onCreate): oculta libopenjdkjvmti y el agente de
  // /proc/self/maps, para que un anti-tamper que escanea maps al init no detecte el agente JVMTI y no congele el arranque.
  mapsCloakInstall();
  // OnLoad/wrap: runtime debuggable → versión completa. Attach a una app release: el runtime NO es debuggable, la
  // completa falla y solo entra kArtTiVersion (limitado); se reintenta con esa y se sigue (caps defensivas abajo).
  jint tiVer = JVMTI_VERSION_1_2;
  if (vm->GetEnv(reinterpret_cast<void**>(&gTi), tiVer) != JNI_OK || !gTi) {
    if (!live) { LOGI("inactivo: motivo=jvmti"); return false; }
    tiVer = kArtTiVersion;
    if (vm->GetEnv(reinterpret_cast<void**>(&gTi), tiVer) != JNI_OK || !gTi) { LOGI("inactivo: motivo=jvmti"); return false; }
  }
  LOGI("jvmti env version=0x%x via=%s", tiVer, live ? "attach" : "onload");
  gVm = vm;
  if (!gOpt.cfgPath.empty()) {  // fuera de todo callback; un cfg ilegible no impide el arranque
    std::string text;
    try {
      if (readLaunchConfigFile(gOpt.cfgPath.c_str(), text)) {
        gCfg = parseLaunchConfig(text);
        gOpt.include.insert(gOpt.include.end(), gCfg.include.begin(), gCfg.include.end());
        LOGI("cfg: %zu ganchos, %zu inc, %zu exc, intervenir=%d, %d lineas descartadas", gCfg.hooks.size(), gCfg.include.size(),
             gCfg.exclude.size(), gCfg.allowIntervene, gCfg.badLines);
      } else {
        LOGI("cfg: no se pudo leer %s (o pasa de %zu bytes): sin archivo de arranque", gOpt.cfgPath.c_str(), kLaunchMaxBytes);
      }
    } catch (...) {
      gCfg = LaunchConfig();
      LOGI("cfg: sin memoria al leerlo: sin archivo de arranque");
    }
  }
  gCache = static_cast<CacheEntry*>(calloc(kCacheSize, sizeof(CacheEntry)));
  if (!gCache) { LOGI("inactivo: motivo=memoria"); return false; }
  try {
    gFilter.store(new Filter(launchFilter()));
  } catch (...) {
    LOGI("inactivo: motivo=memoria");
    return false;
  }

  if (!addWantedCapabilities(live)) return false;
  gCanFieldMod = addFieldModCapability();
  gCanClassDump = addClassDumpCapabilities();

  jvmtiEventCallbacks cb{};
  cb.VMInit = onVMInit;
  cb.MethodEntry = onMethodEntry;
  cb.MethodExit = onMethodExit;
  cb.ThreadStart = onThreadStart;
  cb.Breakpoint = onBreakpoint;
  cb.ClassPrepare = onClassPrepare;
  cb.Exception = onException;
  cb.ExceptionCatch = onExceptionCatch;
  cb.ThreadEnd = onThreadEnd;
  cb.SingleStep = onSingleStep;  // fase 7: habilitado por hilo solo mientras avanza paso a paso
  cb.VMObjectAlloc = onVMObjectAlloc;  // habilitado solo durante una corrida (alloc.cpp)
  cb.FieldModification = onFieldModification;  // habilitado solo mientras haya campos vigilados (statewatch.cpp)
  cb.ClassFileLoadHook = classDumpFileLoadHook;  // habilitado solo durante CLASS_DUMP (classdump.cpp)
  gTi->SetEventCallbacks(&cb, sizeof cb);
  gActivePid = getpid();
  if (!live) gTi->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_VM_INIT, nullptr);  // en attach ya disparó
  gTi->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_THREAD_START, nullptr);
  LOGI("activo pid=%d proc=%s uid=%d trace=%d main=%d locals=%d include=%zu via=%s", gActivePid, gOpt.process.c_str(), gOpt.uid,
       gOpt.traceFromStart, gOpt.traceMain, gCanLocals, gOpt.include.size(), live ? "attach" : "onload");
  return true;
}

}  // namespace

namespace insp {
uint32_t currentMaxStr() { return gMaxStr.load(std::memory_order_relaxed); }
uint32_t currentMaxBytes() { return gMaxBytes.load(std::memory_order_relaxed); }
bool captureActive() { return !threadExiting() && gCapture.load(std::memory_order_relaxed) && active(); }
// TLS nativo: independiente de la traza de metodos (gCapture se apaga por contrapresion). Sin cliente los HOOK van al backlog
// acotado del emisor, asi no se pierde el preface de las conexiones abiertas antes de que el Inspector se conecte.
bool nativeTlsActive() { return (gOpt.nativeTls || !gOpt.memCapModule.empty()) && !threadExiting() && active(); }
bool nativeHookActive() {
  // tBusy: el hilo arma su propio frame. EXCEPCION I6: durante el tramo JNI observado de un CALL (tInCall && tObserve) SÍ
  // emitimos los ganchos nativos, para capturar la cripto nativa que ejecuta el propio método llamado (p. ej. el HMAC del
  // X-Sign del oráculo), aislada a esa llamada. Las guardas finas (hookFrameBusy, tInHit) siguen evitando la reentrada.
  if ((tBusy && !(tInCall && tObserve)) || threadExiting() || !active() || nativeHookInstalled() == 0) return false;
  // Un memcpy enganchado dentro de emitHook: reentrar reescribiria tHookFrame a medio armar. Disparo perdido, contado.
  if (hookFrameBusy()) { countDropped(Channel::Hooks, DropWhy::Busy); return false; }
  return true;
}
// Guardia de reentrada para inspector-call: mientras ejecuta la llamada, su propio hilo no traza ni dispara ganchos
// (los callbacks ven tBusy). En el hilo principal la pone onBreakpoint (BusyGuard).
void apiBusyBegin() { tBusy = true; }
void apiBusyEnd() { tBusy = false; }
// Solo alrededor de la llamada JNI al metodo pedido: sus escrituras de estado salen (I6); el resto de CALL sigue con tBusy.
void apiInCallBegin(bool observe, uint32_t reqId) { tInCall = true; tObserve = observe; tCallId = observe ? reqId : 0; }
uint32_t apiObserveId() { return tCallId; }
void apiInCallEnd() { tInCall = false; tObserve = false; tCallId = 0; }
}  // namespace insp

// Camino -agentpath (wrap, al arrancar): el resto del arranque (socket, hilos, ganchos) lo hace onVMInit cuando la VM
// termine de inicializar. Nunca devuelve JNI_ERR: abortaria el arranque de la app. Si algo falla, el agente queda inactivo.
extern "C" JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM* vm, char* options, void*) {
  commonInit(vm, options, /*live=*/false);
  return JNI_OK;
}

// Camino attach-agent (sigiloso, app ya viva): ART llama aqui con la VM inicializada y busca este simbolo; sin el deja
// "No Agent_OnAttach callback found". VMInit ya disparo, asi que tras la init comun corremos vmInitSetup a mano (socket,
// hilos, ganchos, eventos, captura) con un JNIEnv del hilo del attach. Nunca devuelve JNI_ERR.
extern "C" JNIEXPORT jint JNICALL Agent_OnAttach(JavaVM* vm, char* options, void*) {
  if (!commonInit(vm, options, /*live=*/true)) return JNI_OK;
  JNIEnv* jni = nullptr;
  if (gVm->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6) != JNI_OK || !jni) {
    LOGI("inactivo: motivo=jnienv-attach");
    return JNI_OK;
  }
  // En el attach (VM ya viva) no hay jthread de VM_INIT: el hilo del attach sirve de referencia para ivBreakInit.
  jthread cur = nullptr;
  gTi->GetCurrentThread(&cur);
  hooksSetAttached(true);  // las clases de la app ya estan cargadas: hooksInit las arma sin esperar ClassPrepare
  vmInitSetup(jni, cur);
  return JNI_OK;
}
