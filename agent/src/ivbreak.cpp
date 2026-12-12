#include "ivbreak.h"

#include <android/log.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <cstring>
#include <functional>
#include <mutex>
#include <string>
#include <vector>

#include "emitter.h"
#include "handles.h"
#include "hooks.h"       // currentMaxStr
#include "hooktable.h"   // splitSignature
#include "ivcond.h"
#include "ivrules.h"    // forceReturnValue, ivCanEarlyReturn, ivEmitEvent
#include "ivstate.h"
#include "ivvalue.h"
#include "launchcfg.h"     // BpLine (pre-armados)
#include "lines.h"
#include "memwire.h"     // writeReplyStatus
#include "park.h"
#include "sig.h"
#include "steps.h"
#include "values.h"      // writeObject
#include "wire.h"
#include "util.h"

#define BLOG(...) __android_log_print(ANDROID_LOG_INFO, "inspector", __VA_ARGS__)

namespace insp {

// Partes de ivstate (definidas al final; ivBreakInit las registra).
void ivBreakClearAll(jvmtiEnv*, uint8_t);
void ivStepClearAll(jvmtiEnv*, uint8_t);
void ivParkedClearAll(jvmtiEnv*, uint8_t);

namespace {

// Tipos de IV_EVENT que emite esta parte.
constexpr uint8_t kEvSetLocal = 2;    // un local cambiado en una pausa
constexpr uint8_t kEvForceReturn = 9; // el marco 0 de un hilo en pausa devuelto a la fuerza (G2); 3/4/7 ya los pinta el cliente
constexpr uint8_t kEvMainBlocked = 5; // el hilo principal lleva >=2 s bloqueado mientras otro hilo esta en pausa
constexpr uint8_t kEvParkFull = 6;    // tope de 4 hilos en pausa: no se pudo pausar

// Tipo de accion automatica de un breakpoint (G3); igual que el sufijo del wire.
constexpr uint8_t kBpActSetLocal = 0, kBpActForceReturn = 1;

constexpr size_t kMaxBreaks = 256;
constexpr uint16_t kMaxFrames = 32;
constexpr uint16_t kMaxLocals = 200;

JavaVM* gVm = nullptr;
jvmtiEnv* gTi = nullptr;
bool gCanStep = false;
jthread gMainThread = nullptr;  // global ref (para el vigia)


// --- Breakpoints (mismo patron de "pin" que las reglas de valores) ---
struct Breakpoint {
  uint16_t id = 0;
  jmethodID m = nullptr;
  jlocation loc = 0;
  bool mainOnly = false, once = false;
  uint32_t timeoutMs = 0;  // 0 = por defecto
  Cond cond;
  bool isStatic = false;
  std::vector<std::string> params;
  std::vector<int> slots;
  std::atomic<bool> on{true};      // once: se apaga al primer disparo
  std::atomic<uint32_t> users{0};  // fijado durante el disparo (nunca durante la pausa)
  std::string classSig, method, sig;
  // Accion automatica (G3): al disparar y pasar la condicion, se ejecuta en el hilo y continua (sin pausar).
  bool hasAction = false;
  uint8_t actionType = 0;  // kBpActSetLocal / kBpActForceReturn
  uint16_t actDepth = 0, actSlot = 0;
  IValue actValue;
};

std::atomic<Breakpoint*> gBpSlots[kMaxBreaks];
std::atomic<uint16_t> gBpIds[kMaxBreaks];
std::mutex gBpMu;
std::vector<Breakpoint*>& gBpFree = *new std::vector<Breakpoint*>;  // cascarones reusables (nunca se liberan)

Breakpoint* pinBp(uint16_t id) {
  for (size_t i = 0; i < kMaxBreaks; i++) {
    Breakpoint* b = gBpSlots[i].load(std::memory_order_acquire);
    if (!b || gBpIds[i].load(std::memory_order_acquire) != id) continue;
    b->users.fetch_add(1, std::memory_order_seq_cst);
    if (gBpSlots[i].load(std::memory_order_seq_cst) == b && b->id == id) return b;
    b->users.fetch_sub(1, std::memory_order_release);
  }
  return nullptr;
}
void unpinBp(Breakpoint* b) { b->users.fetch_sub(1, std::memory_order_release); }

// Con gBpMu: despublica la ranura i, quita su breakpoint y reusa el cascaron. Como el pin NUNCA se sostiene durante la
// pausa (ivBreakOnEntry lo suelta antes de pausar), la espera de users==0 es de microsegundos.
void dropBp(size_t i) {
  Breakpoint* b = gBpSlots[i].load(std::memory_order_relaxed);
  if (!b) return;
  gBpSlots[i].store(nullptr, std::memory_order_seq_cst);
  bpmux().remove(b->m, b->loc, BpListener{BpKind::Break, b->id});
  for (int k = 0; k < 1000 && b->users.load(std::memory_order_seq_cst) != 0; k++) usleep(1000);
  if (b->users.load(std::memory_order_seq_cst) != 0) { BLOG("intervenir: punto %u en uso al quitarlo", b->id); return; }
  try { gBpFree.push_back(b); } catch (...) {}
}

int bpSlotOf(uint16_t id) {  // con gBpMu
  for (size_t i = 0; i < kMaxBreaks; i++) {
    Breakpoint* b = gBpSlots[i].load(std::memory_order_relaxed);
    if (b && b->id == id) return static_cast<int>(i);
  }
  return -1;
}

// --- Registro de hilos en pausa (el TODO de park.h: lock propio, se borra la entrada ANTES de destruir el casillero) ---
struct ParkEntry { uint32_t parkId; ParkSlot* slot; uint16_t bpId; };
std::mutex gParkMu;
std::vector<ParkEntry>& gParked = *new std::vector<ParkEntry>;

// --- Hilos avanzando paso a paso (para apagar SINGLE_STEP en deshacer todo / desconexion) ---
struct StepThread { uint32_t tid; jthread th; };  // th = global ref
std::mutex gStepMu;
std::vector<StepThread>& gStepThreads = *new std::vector<StepThread>;
thread_local bool tlStepping = false;
thread_local StepState tlStep;
thread_local uint16_t tlStepBpId = 0;

void registerStepThread(JNIEnv* jni, jthread th) {
  jthread g = jni->NewGlobalRef(th);
  if (!g) return;
  std::lock_guard<std::mutex> lk(gStepMu);
  gStepThreads.push_back({static_cast<uint32_t>(gettid()), g});
}
void unregisterStepThread(JNIEnv* jni) {
  uint32_t t = static_cast<uint32_t>(gettid());
  std::lock_guard<std::mutex> lk(gStepMu);
  for (size_t i = 0; i < gStepThreads.size(); i++)
    if (gStepThreads[i].tid == t) {
      jni->DeleteGlobalRef(gStepThreads[i].th);
      gStepThreads.erase(gStepThreads.begin() + i);
      return;
    }
}

// --- Respuestas del hilo en pausa (emitterReply con la generacion del cliente que lo pauso) ---
void replyStatus(uint64_t gen, uint32_t reqId, uint8_t status, uint32_t count, std::string_view msg) {
  std::vector<uint8_t> f;
  WireWriter w(f);
  writeReplyStatus(w, reqId, status, count, 0, msg);
  emitterReply(gen, f.data(), f.size());
}

uint32_t clampTimeout(uint32_t req, bool isMain) {
  uint32_t def = isMain ? 20000 : 120000, max = isMain ? 60000 : 600000;
  if (req == 0) return def;
  return req > max ? max : req;
}

// --- Lectura de un marco: locales planeados (sin leer valores) y luego sus valores ---
struct LocalPlan { std::string name, sig; uint16_t slot; bool readable; };

// Plan de los locales vivos del metodo m en la location loc. Con tabla, los que cubren loc; sin tabla (APK release),
// v<slot> hasta GetMaxLocals leyendo solo los argumentos (tipo conocido por la firma) y el resto como no legible.
void planLocals(jvmtiEnv* ti, jmethodID m, jlocation loc, std::vector<LocalPlan>& out) {
  jint n = 0;
  jvmtiLocalVariableEntry* tab = nullptr;
  if (ti->GetLocalVariableTable(m, &n, &tab) == JVMTI_ERROR_NONE && tab) {
    for (jint i = 0; i < n; i++) {  // recorre TODAS: cada entrada trae strings JVMTI que hay que soltar
      if (out.size() < kMaxLocals && tab[i].start_location <= loc && loc < tab[i].start_location + tab[i].length)
        out.push_back({tab[i].name ? tab[i].name : "?", tab[i].signature ? tab[i].signature : "", static_cast<uint16_t>(tab[i].slot), tab[i].signature != nullptr});
      dealloc(ti, tab[i].name);
      dealloc(ti, tab[i].signature);
      dealloc(ti, tab[i].generic_signature);
    }
    dealloc(ti, tab);
    if (!out.empty()) return;
  }
  char *name = nullptr, *sig = nullptr;
  jint mods = 0, argsSize = 0, maxLocals = 0;
  ti->GetMethodModifiers(m, &mods);
  ti->GetMethodName(m, &name, &sig, nullptr);
  ParsedSig ps;
  std::vector<std::string> params;
  std::string ret;
  std::vector<int> slots;
  if (sig && parseSignature(sig, ps) && splitSignature(sig, params, ret) &&
      ti->GetArgumentsSize(m, &argsSize) == JVMTI_ERROR_NONE && ti->GetMaxLocals(m, &maxLocals) == JVMTI_ERROR_NONE)
    slots = argSlots(ps, (mods & 0x0008) != 0, maxLocals, argsSize);
  dealloc(ti, name);
  dealloc(ti, sig);
  for (int s = 0; s < maxLocals && out.size() < kMaxLocals; s++) {
    int argIdx = -1;
    for (size_t a = 0; a < slots.size(); a++)
      if (slots[a] == s) argIdx = static_cast<int>(a);
    std::string nm = "v" + std::to_string(s);
    if (argIdx >= 0 && static_cast<size_t>(argIdx) < params.size()) out.push_back({nm, params[argIdx], static_cast<uint16_t>(s), true});
    else out.push_back({nm, "", static_cast<uint16_t>(s), false});
  }
}

void writePrimLocal(WireWriter& w, jvmtiEnv* ti, jthread th, jint depth, const LocalPlan& p) {
  if (!p.readable || p.sig.empty()) { w.valueUnreadable(); return; }
  switch (p.sig[0]) {
    case 'J': { jlong v = 0; if (ti->GetLocalLong(th, depth, p.slot, &v) != JVMTI_ERROR_NONE) w.valueUnreadable(); else w.valueLong(v); return; }
    case 'D': { jdouble v = 0; if (ti->GetLocalDouble(th, depth, p.slot, &v) != JVMTI_ERROR_NONE) w.valueUnreadable(); else w.valueDouble(v); return; }
    case 'F': { jfloat v = 0; if (ti->GetLocalFloat(th, depth, p.slot, &v) != JVMTI_ERROR_NONE) w.valueUnreadable(); else w.valueFloat(v); return; }
    default: {
      jint v = 0;
      if (ti->GetLocalInt(th, depth, p.slot, &v) != JVMTI_ERROR_NONE) { w.valueUnreadable(); return; }
      if (p.sig[0] == 'Z') w.valueBool(v != 0);
      else if (p.sig[0] == 'C') w.valueChar(static_cast<uint16_t>(v));
      else w.valueInt(v);
      return;
    }
  }
}

// Escribe cada local (cabecera + valor) del `plan` del marco `depth` (sin el u16 nLocals: lo pone el llamador en la
// cabecera del mensaje). Objetos etiquetados como handles.
void writeLocalBodies(WireWriter& w, jvmtiEnv* ti, JNIEnv* jni, jthread th, jint depth, const std::vector<LocalPlan>& plan, uint64_t gen) {
  size_t maxStr = currentMaxStr();
  for (const LocalPlan& p : plan) {
    if (p.readable && !p.sig.empty() && (p.sig[0] == 'L' || p.sig[0] == '[')) {
      jobject o = nullptr;
      jvmtiError e = ti->GetLocalObject(th, depth, p.slot, &o);
      uint64_t handle = 0;
      if (e == JVMTI_ERROR_NONE && o) handle = static_cast<uint64_t>(handleFor(ti, jni, o, gen));
      writeLocalHead(w, LocalOut{p.name, p.sig, p.slot, handle});
      if (e == JVMTI_ERROR_NONE) writeObject(ti, jni, o, w, maxStr);
      else { w.valueUnreadable(); if (jni->ExceptionCheck()) jni->ExceptionClear(); }
      if (o) jni->DeleteLocalRef(o);
    } else {
      writeLocalHead(w, LocalOut{p.name, p.sig, p.slot, 0});
      writePrimLocal(w, ti, th, depth, p);
    }
  }
}

// IV_PARKED: cabecera + 32 marcos (con linea) + locales del marco 0 (el actual).
void emitParked(jvmtiEnv* ti, JNIEnv* jni, jthread th, uint32_t parkId, uint16_t bpId, uint8_t reason, uint32_t timeoutMs, uint64_t gen) {
  jvmtiFrameInfo frames[kMaxFrames];
  jint count = 0;
  ti->GetStackTrace(th, 0, kMaxFrames, frames, &count);
  if (count < 0) count = 0;
  uint64_t thisHandle = 0;
  if (count > 0) {
    jint mods = 0;
    if (ti->GetMethodModifiers(frames[0].method, &mods) == JVMTI_ERROR_NONE && !(mods & 0x0008)) {
      jobject self = nullptr;
      if (ti->GetLocalInstance(th, 0, &self) == JVMTI_ERROR_NONE && self) {
        thisHandle = static_cast<uint64_t>(handleFor(ti, jni, self, gen));
        jni->DeleteLocalRef(self);
      }
    }
  }
  std::vector<uint8_t> f;
  WireWriter w(f);
  beginIvParked(w, parkId, bpId, reason, monoNs(), static_cast<uint32_t>(gettid()), timeoutMs, thisHandle, static_cast<uint16_t>(count));
  for (jint i = 0; i < count; i++) {
    std::string cls, method, sig;
    jclass dc = nullptr;
    char* cs = nullptr;
    if (ti->GetMethodDeclaringClass(frames[i].method, &dc) == JVMTI_ERROR_NONE && dc &&
        ti->GetClassSignature(dc, &cs, nullptr) == JVMTI_ERROR_NONE && cs)
      cls = cs;
    dealloc(ti, cs);
    if (dc) jni->DeleteLocalRef(dc);
    char *nm = nullptr, *ms = nullptr;
    if (ti->GetMethodName(frames[i].method, &nm, &ms, nullptr) == JVMTI_ERROR_NONE) {
      if (nm) method = nm;
      if (ms) sig = ms;
    }
    dealloc(ti, nm);
    dealloc(ti, ms);
    writeIvFrameInfo(w, cls, method, sig, frames[i].location, lineOfLocation(ti, frames[i].method, frames[i].location));
  }
  std::vector<LocalPlan> plan;
  if (count > 0) planLocals(ti, frames[0].method, frames[0].location, plan);
  w.u16(static_cast<uint16_t>(plan.size()));
  if (count > 0) writeLocalBodies(w, ti, jni, th, 0, plan, gen);
  w.end();
  if (jni->ExceptionCheck()) jni->ExceptionClear();
  emitterReply(gen, f.data(), f.size());
}

void emitResumed(uint64_t gen, uint32_t parkId, uint8_t reason, uint64_t pauseNs) {
  std::vector<uint8_t> f;
  WireWriter w(f);
  writeIvResumed(w, parkId, reason, pauseNs);
  emitterReply(gen, f.data(), f.size());
}

// IV_FRAME: locales del marco `depth` pedido por IV_INSPECT (fuera de rango -> 0 locales).
void emitFrame(jvmtiEnv* ti, JNIEnv* jni, jthread th, uint32_t reqId, uint32_t parkId, uint16_t depth, uint64_t gen) {
  jvmtiFrameInfo frames[kMaxFrames];
  jint count = 0;
  ti->GetStackTrace(th, 0, kMaxFrames, frames, &count);
  std::vector<LocalPlan> plan;
  if (depth < count) planLocals(ti, frames[depth].method, frames[depth].location, plan);
  std::vector<uint8_t> f;
  WireWriter w(f);
  beginIvFrame(w, reqId, parkId, depth, static_cast<uint16_t>(plan.size()));
  if (depth < count) writeLocalBodies(w, ti, jni, th, depth, plan, gen);
  w.end();
  if (jni->ExceptionCheck()) jni->ExceptionClear();
  emitterReply(gen, f.data(), f.size());
}

// SetLocal* en el marco `depth`: valida registro/tipo via JVMTI (no ejecuta codigo de la app). status 0/6/4.
bool setLocalAt(jvmtiEnv* ti, JNIEnv* jni, jthread th, uint16_t depth, uint16_t slot, const IValue& v, uint8_t& st, std::string& msg) {
  jvmtiError e;
  switch (v.kind) {
    case IV_NULL: e = ti->SetLocalObject(th, depth, slot, nullptr); break;
    case IV_LONG: e = ti->SetLocalLong(th, depth, slot, static_cast<jlong>(v.i)); break;
    case IV_FLOAT: e = ti->SetLocalFloat(th, depth, slot, static_cast<jfloat>(v.d)); break;
    case IV_DOUBLE: e = ti->SetLocalDouble(th, depth, slot, static_cast<jdouble>(v.d)); break;
    case IV_INT: case IV_BOOL: case IV_CHAR: case IV_BYTE: case IV_SHORT:
      e = ti->SetLocalInt(th, depth, slot, static_cast<jint>(v.i)); break;
    case IV_STRING: case IV_BOXED: case IV_HANDLE: {
      jobject o = nullptr;
      if (uint8_t ms = ivMakeObject(ti, jni, v, &o)) { st = ms; msg = ms == 3 ? "el handle ya no existe" : "no se pudo crear el valor"; return false; }
      e = ti->SetLocalObject(th, depth, slot, o);
      if (o) jni->DeleteGlobalRef(o);
      break;
    }
    default: st = 6; msg = "valor invalido"; return false;
  }
  if (jni->ExceptionCheck()) jni->ExceptionClear();
  if (e == JVMTI_ERROR_NONE) { st = 0; msg = "cambiado"; return true; }
  if (e == JVMTI_ERROR_INVALID_SLOT || e == JVMTI_ERROR_TYPE_MISMATCH || e == JVMTI_ERROR_OPAQUE_FRAME) { st = 6; msg = "registro o tipo invalido"; return false; }
  st = 4; msg = "error JVMTI " + std::to_string(e); return false;
}

// ForceEarlyReturn del marco 0 (el metodo donde pauso el hilo): tipa por el descriptor de retorno de su firma. Corre en el
// hilo en pausa (como setLocalAt). status 0 ok / 2 sin capacidad / 8 tipo incompatible / 6 marco opaco / 4 error JVMTI.
bool forceReturnAt(jvmtiEnv* ti, JNIEnv* jni, jthread th, const IValue& v, uint8_t& st, std::string& msg) {
  if (!ivCanEarlyReturn()) { st = 2; msg = "no soportado: sin can_force_early_return"; return false; }
  jmethodID m = nullptr;
  jlocation loc = 0;
  if (ti->GetFrameLocation(th, 0, &m, &loc) != JVMTI_ERROR_NONE || !m) { st = 4; msg = "no se pudo leer el marco 0"; return false; }
  char *nm = nullptr, *sg = nullptr;
  std::vector<std::string> params;
  std::string ret;
  if (ti->GetMethodName(m, &nm, &sg, nullptr) == JVMTI_ERROR_NONE && sg) splitSignature(sg, params, ret);
  dealloc(ti, nm);
  dealloc(ti, sg);
  if (ret.empty()) { st = 4; msg = "no se pudo leer la firma del marco 0"; return false; }
  if (!ivFitsType(ret, v)) { st = 8; msg = "tipo incompatible con el retorno " + ret; return false; }
  jobject o = nullptr;
  if (uint8_t ms = ivMakeObject(ti, jni, v, &o)) { st = ms; msg = ms == 3 ? "el handle ya no existe" : "no se pudo crear el valor"; return false; }
  if (o && v.kind == IV_HANDLE && !ivAssignable(ti, jni, o, ret)) { jni->DeleteGlobalRef(o); st = 8; msg = "el objeto no es un " + ret; return false; }
  jvmtiError e = forceReturnValue(ti, th, ret.c_str(), v, o);
  if (o) jni->DeleteGlobalRef(o);
  if (jni->ExceptionCheck()) jni->ExceptionClear();
  if (e == JVMTI_ERROR_NONE) { st = 0; msg = "retorno forzado"; return true; }
  if (e == JVMTI_ERROR_OPAQUE_FRAME || e == JVMTI_ERROR_TYPE_MISMATCH || e == JVMTI_ERROR_NO_MORE_FRAMES) { st = 6; msg = "el marco no admite forzar el retorno (opaco o tipo)"; return false; }
  st = 4; msg = "error JVMTI " + std::to_string(e); return false;
}

// Vigia del principal (desde un hilo NO principal en pausa, una vez por segundo): >=2 s bloqueado en un monitor -> aviso.
void watchdogMain(jvmtiEnv* ti, uint16_t bpId, int& blockedSecs, bool& warned) {
  if (warned || !gMainThread) return;
  jint state = 0;
  if (ti->GetThreadState(gMainThread, &state) != JVMTI_ERROR_NONE) return;
  if (state & JVMTI_THREAD_STATE_BLOCKED_ON_MONITOR_ENTER) {
    if (++blockedSecs >= 2) { ivEmitEvent(kEvMainBlocked, bpId, 0, "el hilo principal lleva >=2 s bloqueado en un monitor"); warned = true; }
  } else {
    blockedSecs = 0;
  }
}

ParkOrder modeToOrder(uint8_t mode) {
  switch (mode) {
    case 1: return ParkOrder::StepInto;
    case 2: return ParkOrder::StepOver;
    case 3: return ParkOrder::StepOut;
    case 4: return ParkOrder::Hold;
    default: return ParkOrder::Continue;
  }
}

void setupStep(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation loc, uint16_t bpId, ParkOrder mode) {
  StepState st;
  st.mode = mode == ParkOrder::StepInto ? kStepInto : mode == ParkOrder::StepOut ? kStepOut : kStepOver;
  jint depth = 0;
  ti->GetFrameCount(th, &depth);
  st.startDepth = depth;
  st.startMethod = reinterpret_cast<const void*>(m);
  st.startLine = lineOfLocation(ti, m, loc);
  tlStep = st;
  tlStepping = true;
  tlStepBpId = bpId;
  registerStepThread(jni, th);
  ti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_SINGLE_STEP, th);
}

// Pausa el hilo actual (ya decidido pausar): instantanea, IV_PARKED, bucle con tiempo maximo, IV_RESUMED, y si venia un
// modo paso, enciende SINGLE_STEP. reason: 0 punto de parada, 1 paso.
void doPark(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation loc, uint16_t bpId, uint32_t reqTimeoutMs, uint8_t reason) {
  if (tlStepping) {  // un breakpoint ajeno al paso: este hilo deja de pasear (si no, seguiria tras Continue o se registraria dos veces)
    ti->SetEventNotificationMode(JVMTI_DISABLE, JVMTI_EVENT_SINGLE_STEP, th);
    tlStepping = false;
    unregisterStepThread(jni);
  }
  uint32_t parkId = 0;
  if (!parkTryAcquire(parkId)) { ivEmitEvent(kEvParkFull, bpId, 0, "tope de 4 hilos en pausa"); return; }
  bool isMain = static_cast<uint32_t>(gettid()) == static_cast<uint32_t>(getpid());
  uint32_t timeoutMs = clampTimeout(reqTimeoutMs, isMain);
  uint64_t gen = emitterClientGen();
  ParkSlot slot(100);
  slot.enter();
  { std::lock_guard<std::mutex> g(gParkMu); try { gParked.push_back({parkId, &slot, bpId}); } catch (...) {} }
  // Saca &slot (puntero a la pila) del registro y suelta el cupo en CUALQUIER salida, incluida una excepción (bad_alloc en
  // emitParked/serve/std::string): si no, el registro quedaría con un puntero colgante a la pila desarmada y el cupo fugado.
  struct ParkGuard {
    ParkSlot* slot;
    ~ParkGuard() {
      {
        std::lock_guard<std::mutex> g(gParkMu);
        for (size_t i = 0; i < gParked.size(); i++)
          if (gParked[i].slot == slot) { gParked.erase(gParked.begin() + i); break; }
      }
      parkRelease();
    }
  } guard{&slot};

  emitParked(ti, jni, th, parkId, bpId, reason, timeoutMs, gen);

  uint64_t t0 = monoNs();
  int blockedSecs = 0;
  bool warned = false;
  auto nowMs = [] { return monoNs() / 1000000; };
  auto every1s = [&] {
    // Pausa sin cliente (p. ej. un pre-armado en el arranque): IV_PARKED se descarto; al conectar uno se le repite, con el plazo que queda.
    if (uint64_t g2 = emitterClientGen(); g2 != gen) {
      gen = g2;
      uint64_t spent = (monoNs() - t0) / 1000000;
      emitParked(ti, jni, th, parkId, bpId, reason, spent < timeoutMs ? static_cast<uint32_t>(timeoutMs - spent) : 0, gen);
    }
    if (!isMain) watchdogMain(ti, bpId, blockedSecs, warned);
  };
  auto serve = [&](const IvCmd& c) {
    if (c.type == CMD_IV_INSPECT) {
      emitFrame(ti, jni, th, c.reqId, parkId, c.depth, gen);
      replyStatus(gen, c.reqId, 0, 0, "marco");
    } else if (c.type == CMD_IV_FORCE_RETURN) {
      uint8_t st = 0;
      std::string msg;
      bool ok = forceReturnAt(ti, jni, th, c.value, st, msg);
      replyStatus(gen, c.reqId, st, ok ? 1 : 0, msg);
      // Sigilo: igual que la accion force-return de G3 (agent.cpp:398), al forzar el retorno hay que olvidar el marco que la
      // traza guardo en la entrada, o el proximo return* a esa profundidad emitiria un EXIT espurio. Solo en exito: si el
      // ForceEarlyReturn se rechazo, el metodo sigue corriendo y su EXIT real es legitimo.
      if (ok) { hooksForgetFrame(ti, jni, th, m); ivEmitEvent(kEvForceReturn, bpId, 0, ivValueText(c.value)); }
    } else {  // CMD_IV_SET_LOCAL
      uint8_t st = 0;
      std::string msg;
      bool ok = setLocalAt(ti, jni, th, c.depth, c.slot, c.value, st, msg);
      replyStatus(gen, c.reqId, st, ok ? 1 : 0, msg);
      if (ok) ivEmitEvent(kEvSetLocal, bpId, 0, "set-local marco " + std::to_string(c.depth) + " reg " + std::to_string(c.slot) + " = " + ivValueText(c.value));
    }
  };
  auto reject = [&](const IvCmd& c) { replyStatus(gen, c.reqId, 7, 0, "no esta en pausa (venció)"); };

  ResumeReason why = slot.run(timeoutMs, serve, nowMs, every1s, reject);  // la limpieza (erase + parkRelease) la hace ~ParkGuard
  emitResumed(gen, parkId, static_cast<uint8_t>(why), monoNs() - t0);

  ParkOrder mode = slot.resumeMode();
  if (why == ResumeReason::Order && (mode == ParkOrder::StepInto || mode == ParkOrder::StepOver || mode == ParkOrder::StepOut)) {
    if (gCanStep) setupStep(ti, jni, th, m, loc, bpId, mode);
  }
}

}  // namespace

void ivBreakInit(JavaVM* vm, jvmtiEnv* ti, bool canStep, jthread mainThread) {
  gVm = vm;
  gTi = ti;
  gCanStep = canStep;
  JNIEnv* jni = nullptr;
  if (mainThread && vm->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6) == JNI_OK && jni) gMainThread = jni->NewGlobalRef(mainThread);
  ivRegisterPart(IvPartKind::Breakpoints, IvPart{ivBreakCount, ivBreakClearAll});
  ivRegisterPart(IvPartKind::Steps, IvPart{ivStepCount, ivStepClearAll});
  ivRegisterPart(IvPartKind::Parked, IvPart{ivParkedCount, ivParkedClearAll});
}

namespace {

// El metodo name+sig declarado en k (nullptr si no esta).
jmethodID methodIn(jvmtiEnv* ti, jclass k, const std::string& name, const std::string& sig) {
  jmethodID m = nullptr;
  jint nm = 0;
  jmethodID* ms = nullptr;
  if (ti->GetClassMethods(k, &nm, &ms) == JVMTI_ERROR_NONE && ms) {
    for (jint j = 0; j < nm && !m; j++) {
      char *mn = nullptr, *mg = nullptr;
      if (ti->GetMethodName(ms[j], &mn, &mg, nullptr) == JVMTI_ERROR_NONE && mn && mg && name == mn && sig == mg) m = ms[j];
      dealloc(ti, mn);
      dealloc(ti, mg);
    }
    dealloc(ti, ms);
  }
  return m;
}

// IV_BP_SET. only: la clase ya resuelta (ClassPrepare de un pre-armado); nullptr = buscarla entre las cargadas y preparadas.
IvReply breakSet(jvmtiEnv* ti, JNIEnv* jni, const IvCmd& c, jclass only) {
  IvReply rep;
  auto fail = [&](uint8_t st, std::string msg) { rep.status = st; rep.msg = std::move(msg); return rep; };
  auto bad = [](const std::string& s) { return !validUtf8(s) || s.find('\0') != std::string::npos; };
  if (bad(c.classSig) || bad(c.method) || bad(c.sig) || !validUtf8(c.cond)) return fail(6, "texto que no es UTF-8");
  if (c.classSig.size() < 3 || c.classSig.front() != 'L' || c.classSig.back() != ';' || c.method.empty())
    return fail(6, "clase o método inválido (clase como Lcom/x/Y;)");
  std::vector<std::string> params;
  std::string ret;
  ParsedSig ps;
  if (!parseSignature(c.sig, ps) || !splitSignature(c.sig.c_str(), params, ret)) return fail(6, "firma inválida");
  Cond cond;
  std::string err;
  if (!parseCond(c.cond, cond, err)) return fail(6, "condición: " + err);
  if (!cond.empty && !cond.origin.isThis && static_cast<size_t>(cond.origin.argIndex) >= params.size())
    return fail(6, "condición: el método no tiene el argumento " + std::to_string(cond.origin.argIndex));

  // La clase ya cargada y preparada (un SET en vivo no espera a ClassPrepare; los pre-armados si, ver ivBreakOnClassPrepare).
  jmethodID m = only ? methodIn(ti, only, c.method, c.sig) : nullptr;
  jint mods = 0;
  jint nc = 0;
  jclass* ks = nullptr;
  if (!only && ti->GetLoadedClasses(&nc, &ks) == JVMTI_ERROR_NONE && ks) {
    for (jint i = 0; i < nc; i++) {
      jint cs = 0;
      char* sig = nullptr;
      if (!m && ti->GetClassStatus(ks[i], &cs) == JVMTI_ERROR_NONE && (cs & JVMTI_CLASS_STATUS_PREPARED) &&
          ti->GetClassSignature(ks[i], &sig, nullptr) == JVMTI_ERROR_NONE && sig && c.classSig == sig)
        m = methodIn(ti, ks[i], c.method, c.sig);
      dealloc(ti, sig);
      jni->DeleteLocalRef(ks[i]);
    }
    dealloc(ti, ks);
  }
  if (!m) return fail(3, "la clase o el método todavía no están cargados");
  if (ti->GetMethodModifiers(m, &mods) != JVMTI_ERROR_NONE || (mods & (0x0100 | 0x0400))) return fail(6, "método nativo o abstracto");

  // location: -1 = entrada (0); si no, la primera location de esa línea.
  jlocation loc = 0;
  if (c.line >= 0) {
    jint n = 0;
    jvmtiLineNumberEntry* tab = nullptr;
    bool found = false;
    if (ti->GetLineNumberTable(m, &n, &tab) == JVMTI_ERROR_NONE && tab) {
      jlocation best = 0;
      for (jint i = 0; i < n; i++)
        if (tab[i].line_number == c.line && (!found || tab[i].start_location < best)) { best = tab[i].start_location; found = true; }
      if (found) loc = best;
      dealloc(ti, tab);
    }
    if (!found) return fail(6, "línea sin código");
  }

  jint argsSize = 0, maxLocals = 0;
  std::vector<int> slots;
  if (ti->GetArgumentsSize(m, &argsSize) == JVMTI_ERROR_NONE && ti->GetMaxLocals(m, &maxLocals) == JVMTI_ERROR_NONE)
    slots = argSlots(ps, (mods & 0x0008) != 0, maxLocals, argsSize);

  std::lock_guard<std::mutex> g(gBpMu);
  int old = bpSlotOf(c.id);
  if (old >= 0) dropBp(static_cast<size_t>(old));
  size_t slot = kMaxBreaks;
  for (size_t i = 0; i < kMaxBreaks && slot == kMaxBreaks; i++)
    if (!gBpSlots[i].load(std::memory_order_relaxed)) slot = i;
  if (slot == kMaxBreaks) return fail(5, "tope de puntos de parada (256)");
  Breakpoint* b;
  if (!gBpFree.empty()) { b = gBpFree.back(); gBpFree.pop_back(); }
  else if (!(b = new (std::nothrow) Breakpoint)) return fail(4, "sin memoria");
  b->id = c.id; b->m = m; b->loc = loc; b->once = (c.flags & 1) != 0; b->mainOnly = (c.flags & 2) != 0;
  b->timeoutMs = c.timeoutMs; b->cond = std::move(cond); b->isStatic = (mods & 0x0008) != 0;
  b->params = std::move(params); b->slots = std::move(slots);
  b->classSig = c.classSig; b->method = c.method; b->sig = c.sig;
  b->hasAction = c.hasAction; b->actionType = c.actionType; b->actDepth = c.depth; b->actSlot = c.slot; b->actValue = c.value;
  b->on.store(true);  // users NO se toca: un hilo con un puntero viejo pudo fijar el cascaron reusado (el store(0) desbordaria su unpin)
  gBpIds[slot].store(c.id, std::memory_order_release);
  gBpSlots[slot].store(b, std::memory_order_seq_cst);
  if (!bpmux().add(m, loc, BpListener{BpKind::Break, c.id})) {
    gBpSlots[slot].store(nullptr, std::memory_order_seq_cst);
    for (int k = 0; k < 1000 && b->users.load(std::memory_order_seq_cst) != 0; k++) usleep(1000);  // como dropBp
    if (b->users.load(std::memory_order_seq_cst) == 0) { try { gBpFree.push_back(b); } catch (...) {} }
    return fail(4, "no se pudo poner el breakpoint");
  }
  BLOG("intervenir: punto %u en %s.%s%s loc=%lld", c.id, c.classSig.c_str(), c.method.c_str(), c.sig.c_str(), static_cast<long long>(loc));
  rep.count = 1;
  rep.msg = "instalado";
  return rep;
}

// Pre-armados del cfg (`bp`, Ronda 5) cuya clase aun no se preparo. Nunca se toma con gBpMu tomado (breakSet toma gBpMu).
std::mutex gPendBpMu;
std::vector<IvCmd> gPendBp;
std::atomic<int> gPendBpN{0};

void dropPendingBp(uint16_t id, bool all) {
  std::lock_guard<std::mutex> g(gPendBpMu);
  for (size_t i = 0; i < gPendBp.size();)
    if (all || gPendBp[i].id == id) gPendBp.erase(gPendBp.begin() + static_cast<std::ptrdiff_t>(i));
    else i++;
  gPendBpN.store(static_cast<int>(gPendBp.size()), std::memory_order_release);
}

}  // namespace

IvReply ivBreakSet(jvmtiEnv* ti, JNIEnv* jni, const IvCmd& c) { return breakSet(ti, jni, c, nullptr); }

void ivBreakPrearm(jvmtiEnv* ti, JNIEnv* jni, const std::vector<std::string>& lines) {
  for (size_t i = 0; i < lines.size(); i++) {
    BpLine b;
    if (!parseBpLine(lines[i], b)) { BLOG("bp pre-armado #%zu: linea invalida", i); continue; }
    IvCmd c;
    c.type = CMD_IV_BP_SET;
    c.id = prearmBpId(i);  // el Inspector calcula el mismo id con el indice de la linea
    c.classSig = std::move(b.classSig); c.method = std::move(b.method); c.sig = std::move(b.sig); c.cond = std::move(b.cond);
    c.line = b.line; c.flags = b.flags; c.timeoutMs = b.timeoutMs;
    IvReply r = breakSet(ti, jni, c, nullptr);
    if (jni->ExceptionCheck()) jni->ExceptionClear();
    BLOG("bp pre-armado %u %s.%s%s: %s", c.id, c.classSig.c_str(), c.method.c_str(), c.sig.c_str(),
         r.status == 0 ? "instalado" : r.status == 3 ? "espera a que se prepare la clase" : r.msg.c_str());
    if (r.status != 3) continue;
    std::lock_guard<std::mutex> g(gPendBpMu);
    gPendBp.push_back(std::move(c));
    gPendBpN.store(static_cast<int>(gPendBp.size()), std::memory_order_release);
  }
}

void ivBreakOnClassPrepare(jvmtiEnv* ti, JNIEnv* jni, jclass k) {
  if (gPendBpN.load(std::memory_order_acquire) <= 0) return;
  char* sig = nullptr;
  if (ti->GetClassSignature(k, &sig, nullptr) != JVMTI_ERROR_NONE || !sig) { dealloc(ti, sig); return; }
  std::vector<IvCmd> now;
  {
    std::lock_guard<std::mutex> g(gPendBpMu);
    for (size_t i = 0; i < gPendBp.size();)
      if (gPendBp[i].classSig == sig) { now.push_back(std::move(gPendBp[i])); gPendBp.erase(gPendBp.begin() + static_cast<std::ptrdiff_t>(i)); }
      else i++;
    gPendBpN.store(static_cast<int>(gPendBp.size()), std::memory_order_release);
  }
  dealloc(ti, sig);
  for (const IvCmd& c : now) {
    IvReply r = breakSet(ti, jni, c, k);
    if (jni->ExceptionCheck()) jni->ExceptionClear();
    BLOG("bp pre-armado %u %s.%s%s al preparar la clase: %s", c.id, c.classSig.c_str(), c.method.c_str(), c.sig.c_str(),
         r.status == 0 ? "instalado" : r.msg.c_str());
  }
}

IvReply ivBreakClear(jvmtiEnv*, uint16_t id) {
  IvReply rep;
  dropPendingBp(id, false);  // un pre-armado que aun espera su clase tambien se quita
  std::lock_guard<std::mutex> g(gBpMu);
  int i = bpSlotOf(id);
  if (i >= 0) dropBp(static_cast<size_t>(i));
  rep.count = i >= 0 ? 1 : 0;
  rep.msg = i >= 0 ? "quitado" : "no había punto con ese id";
  return rep;
}

IvReply ivBreakResume(jvmtiEnv*, const IvCmd& c) {
  IvReply rep;
  bool step = c.mode >= 1 && c.mode <= 3;   // mode 4 = hold (renueva el plazo sin reanudar)
  if (step && !gCanStep) { rep.status = 2; rep.msg = "no soportado: sin can_generate_single_step_events"; return rep; }
  ParkOrder order = modeToOrder(c.mode);
  uint32_t n = 0;
  std::lock_guard<std::mutex> g(gParkMu);
  for (const ParkEntry& e : gParked)
    if ((c.parkId == kParkAll || e.parkId == c.parkId) && e.slot->post(order)) n++;
  rep.count = n;
  if (n == 0) { rep.status = 7; rep.msg = "no está en pausa"; }
  else rep.msg = c.mode == 4 ? "retenido" : "reanudado";
  return rep;
}

bool ivBreakInspect(const IvCmd& c) {
  std::lock_guard<std::mutex> g(gParkMu);
  for (const ParkEntry& e : gParked)
    if (e.parkId == c.parkId) return e.slot->post(ParkOrder::Inspect, &c);
  return false;
}

bool ivBreakSetLocal(const IvCmd& c) {
  std::lock_guard<std::mutex> g(gParkMu);
  for (const ParkEntry& e : gParked)
    if (e.parkId == c.parkId) return e.slot->post(ParkOrder::SetLocal, &c);
  return false;
}

bool ivBreakForceReturn(const IvCmd& c) {
  std::lock_guard<std::mutex> g(gParkMu);
  for (const ParkEntry& e : gParked)
    if (e.parkId == c.parkId) return e.slot->post(ParkOrder::ForceReturn, &c);
  return false;
}

// true si sirvio un force-return (el metodo ya no corre: el llamador debe olvidar el marco falso, como con las reglas).
bool ivBreakOnEntry(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation loc, const BpListener* ls, size_t n) {
  if (jni->ExceptionCheck()) return false;  // excepción ajena pendiente: no se toca nada
  // Los hilos del agente (emisor/servidor/mem) son nativos: nunca ejecutan el bytecode de la app, asi que no llegan aqui.
  uint32_t me = static_cast<uint32_t>(gettid());
  for (size_t k = 0; k < n; k++) {
    if (ls[k].kind != BpKind::Break) continue;
    Breakpoint* b = pinBp(ls[k].id);
    if (!b) continue;
    bool go = b->m == m && b->loc == loc && b->on.load(std::memory_order_acquire);
    if (go && b->mainOnly && me != static_cast<uint32_t>(getpid())) go = false;
    if (go && !b->cond.empty) {
      ReadValue v = ivReadOrigin(ti, jni, th, b->cond.origin, b->isStatic, b->params, b->slots);
      if (evalCond(b->cond, v) != Tri::True) go = false;
    }
    if (go && b->once && !b->on.exchange(false)) go = false;  // otro hilo ya lo uso
    uint16_t bpId = b->id;
    uint32_t timeoutMs = b->timeoutMs;
    // Accion automatica (G3): corre en este hilo (sin pausa), mientras el pin sostiene b. force-return corta el disparo.
    int served = -1;  // -1 sin accion; 0 continua (set-local); 1 sirvio (force-return)
    if (go && b->hasAction) {
      uint8_t st = 0;
      std::string msg;
      if (b->actionType == kBpActForceReturn) {
        served = forceReturnAt(ti, jni, th, b->actValue, st, msg) ? 1 : 0;
        if (served == 1) ivEmitEvent(kEvForceReturn, bpId, 0, ivValueText(b->actValue));
      } else {
        served = 0;
        if (setLocalAt(ti, jni, th, b->actDepth, b->actSlot, b->actValue, st, msg))
          ivEmitEvent(kEvSetLocal, bpId, 0, "set-local marco " + std::to_string(b->actDepth) + " reg " + std::to_string(b->actSlot) + " = " + ivValueText(b->actValue));
      }
    }
    unpinBp(b);  // el pin NUNCA se sostiene durante la pausa
    if (jni->ExceptionCheck()) jni->ExceptionClear();
    if (go && served >= 0) return served == 1;  // accion: nunca se pausa; true solo si sirvio el force-return
    if (go) { doPark(ti, jni, th, m, loc, bpId, timeoutMs, 0); return false; }  // un solo punto pausa por disparo
  }
  return false;
}

void ivBreakOnSingleStep(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation loc) {
  if (!tlStepping) return;
  jint depth = 0;
  ti->GetFrameCount(th, &depth);
  if (stepDecide(tlStep, depth, reinterpret_cast<const void*>(m), lineOfLocation(ti, m, loc)) == StepAction::Continue) return;
  ti->SetEventNotificationMode(JVMTI_DISABLE, JVMTI_EVENT_SINGLE_STEP, th);
  tlStepping = false;
  unregisterStepThread(jni);
  doPark(ti, jni, th, m, loc, tlStepBpId, 0, 1);  // vuelve a pausar: nuevo parkId, mismo bpId, motivo paso
}

void ivBreakOnThreadEnd(jvmtiEnv* ti) {
  if (!tlStepping) {
    // Puede no haber thread_local vivo (ART corre Java al desadjuntar): limpiamos el registro global por tid igual.
  } else {
    tlStepping = false;
  }
  uint32_t t = static_cast<uint32_t>(gettid());
  std::lock_guard<std::mutex> lk(gStepMu);
  for (size_t i = 0; i < gStepThreads.size(); i++)
    if (gStepThreads[i].tid == t) {
      ti->SetEventNotificationMode(JVMTI_DISABLE, JVMTI_EVENT_SINGLE_STEP, gStepThreads[i].th);
      if (gVm) {
        JNIEnv* jni = nullptr;
        if (gVm->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6) == JNI_OK && jni) jni->DeleteGlobalRef(gStepThreads[i].th);
      }
      gStepThreads.erase(gStepThreads.begin() + i);
      return;
    }
}

size_t ivBreakCount() {
  size_t n = 0;
  for (auto& s : gBpSlots) n += s.load(std::memory_order_acquire) != nullptr;
  return n;
}
size_t ivStepCount() {
  std::lock_guard<std::mutex> lk(gStepMu);
  return gStepThreads.size();
}
size_t ivParkedCount() { return static_cast<size_t>(parkActive()); }

void ivBreakClearAll(jvmtiEnv*, uint8_t) {
  dropPendingBp(0, true);
  std::lock_guard<std::mutex> g(gBpMu);
  for (size_t i = 0; i < kMaxBreaks; i++) dropBp(i);
}
void ivStepClearAll(jvmtiEnv* ti, uint8_t) {
  JNIEnv* jni = nullptr;
  if (gVm) gVm->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6);
  std::lock_guard<std::mutex> lk(gStepMu);
  for (StepThread& s : gStepThreads) {
    ti->SetEventNotificationMode(JVMTI_DISABLE, JVMTI_EVENT_SINGLE_STEP, s.th);
    if (jni) jni->DeleteGlobalRef(s.th);
  }
  gStepThreads.clear();
}
void ivParkedClearAll(jvmtiEnv*, uint8_t reason) {
  std::lock_guard<std::mutex> g(gParkMu);
  for (const ParkEntry& e : gParked) e.slot->postResumeAll(static_cast<ResumeReason>(reason));
}

}  // namespace insp
