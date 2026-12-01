// Agente JVMTI: se carga al arrancar la app via wrap.<pkg> + -agentpath (ver docs/notes/2026-11-30-sigsys-child.md).
#include <android/log.h>
#include <jni.h>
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

#include "emitter.h"
#include "filter.h"
#include "jvmti.h"
#include "options.h"
#include "server.h"
#include "sig.h"
#include "values.h"
#include "wire.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "inspector", __VA_ARGS__)

namespace {

using namespace insp;

constexpr uint32_t kDefaultMaxStr = 4096;
constexpr uint32_t kMaxMaxStr = 64 * 1024;  // una trama tiene que caber en el ring de 512 KiB
constexpr size_t kCacheBits = 19;
constexpr size_t kCacheSize = size_t{1} << kCacheBits;
constexpr int kMaxProbe = 64;

jvmtiEnv* gTi;
Options gOpt;
pid_t gActivePid = -1;
bool gCanLocals;
std::atomic<bool> gCapture{false};
std::atomic<uint32_t> gEpoch{0};  // cambia con START y FILTERS: los hilos reinician su profundidad
std::atomic<uint32_t> gMaxStr{kDefaultMaxStr};
std::atomic<uint32_t> gGen{1};  // generacion del filtro: invalida la cache de decisiones
std::atomic<const Filter*> gFilter;
std::mutex gCtlMu;
std::atomic<bool> gCacheFullLogged{false};

// Cache jmethodID -> decision del filtro (por generacion) + MethodInfo. Sin locks: open addressing con CAS.
struct CacheEntry {
  std::atomic<jmethodID> key;
  std::atomic<uint32_t> state;  // (gen << 1) | match; 0 = sin calcular
  std::atomic<MethodInfo*> info;
};
CacheEntry* gCache;

thread_local bool tBusy;
thread_local int tDepth;
thread_local uint32_t tEpoch;
thread_local uint32_t tTid;
thread_local std::vector<uint8_t> tFrame;

uint64_t nowNanos() {
  timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return static_cast<uint64_t>(t.tv_sec) * 1000000000ull + static_cast<uint64_t>(t.tv_nsec);
}

uint32_t tid() { return tTid ? tTid : (tTid = static_cast<uint32_t>(gettid())); }

bool active() { return getpid() == gActivePid; }  // los hijos por fork heredan el agente: se ignoran

void syncDepth() {
  uint32_t e = gEpoch.load(std::memory_order_relaxed);
  if (e != tEpoch) { tEpoch = e; tDepth = 0; }
}

void dealloc(void* p) { if (p) gTi->Deallocate(static_cast<unsigned char*>(p)); }

bool classSigOf(JNIEnv* jni, jmethodID m, std::string& out) {
  jclass k = nullptr;
  char* sig = nullptr;
  if (gTi->GetMethodDeclaringClass(m, &k) != JVMTI_ERROR_NONE || !k) return false;
  bool ok = gTi->GetClassSignature(k, &sig, nullptr) == JVMTI_ERROR_NONE && sig;
  if (ok) out = sig;
  dealloc(sig);
  jni->DeleteLocalRef(k);
  return ok;
}

MethodInfo* buildInfo(jmethodID m, std::string cls) {
  char *name = nullptr, *sig = nullptr;
  if (gTi->GetMethodName(m, &name, &sig, nullptr) != JVMTI_ERROR_NONE || !name || !sig) {
    dealloc(name);
    dealloc(sig);
    return nullptr;
  }
  auto* mi = new (std::nothrow) MethodInfo;
  if (mi) {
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
  }
  dealloc(name);
  dealloc(sig);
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
    countDropped();
    if (!gCacheFullLogged.exchange(true)) LOGI("cache de metodos saturada: eventos descartados (ver DROPPED)");
  }
  return nullptr;
}

uint16_t depth16() { return static_cast<uint16_t>(std::min(tDepth, 0xFFFF)); }

void JNICALL onMethodEntry(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m) {
  if (tBusy || threadExiting() || !gCapture.load(std::memory_order_relaxed) || !active()) return;
  tBusy = true;
  if (MethodInfo* mi = lookup(jni, m)) {
    syncDepth();
    bool own = !jni->ExceptionCheck();  // nunca tocar una excepcion que no sea nuestra
    if (jni->PushLocalFrame(16) == JNI_OK) {
      size_t maxStr = gMaxStr.load(std::memory_order_relaxed);
      size_t argc = std::min<size_t>(mi->parsed.params.size(), 255);
      tFrame.clear();
      WireWriter w(tFrame);
      w.begin(3); w.u64(nowNanos()); w.u32(tid()); w.u16(depth16()); w.u64(methodKey(mi));
      w.u8(static_cast<uint8_t>(argc));
      for (size_t i = 0; i < argc; i++) {
        if (own && gCanLocals && i < mi->slots.size()) writeArg(ti, jni, th, mi->slots[i], mi->parsed.params[i], w, maxStr);
        else w.valueUnreadable();
      }
      w.end();
      emit(tFrame.data(), tFrame.size());
      jni->PopLocalFrame(nullptr);
    }
    if (own && jni->ExceptionCheck()) jni->ExceptionClear();
    tDepth++;
  }
  tBusy = false;
}

void JNICALL onMethodExit(jvmtiEnv* ti, JNIEnv* jni, jthread, jmethodID m, jboolean threw, jvalue rv) {
  if (tBusy || threadExiting() || !gCapture.load(std::memory_order_relaxed) || !active()) return;
  tBusy = true;
  if (MethodInfo* mi = lookup(jni, m)) {
    syncDepth();
    if (tDepth > 0) tDepth--;
    bool own = !jni->ExceptionCheck();
    if (jni->PushLocalFrame(16) == JNI_OK) {
      JType ret = mi->sigOk ? mi->parsed.ret : JType::Void;
      bool ref = ret == JType::Object || ret == JType::Array;
      tFrame.clear();
      WireWriter w(tFrame);
      w.begin(4); w.u64(nowNanos()); w.u32(tid()); w.u16(depth16()); w.u64(methodKey(mi)); w.u8(threw ? 1 : 0);
      if (threw) w.valueVoid();
      else if (!mi->sigOk || (!own && ref)) w.valueUnreadable();
      else writeReturn(ti, jni, ret, rv, w, gMaxStr.load(std::memory_order_relaxed));
      w.end();
      emit(tFrame.data(), tFrame.size());
      jni->PopLocalFrame(nullptr);
    }
    if (own && jni->ExceptionCheck()) jni->ExceptionClear();
  }
  tBusy = false;
}

void JNICALL onThreadStart(jvmtiEnv* ti, JNIEnv* jni, jthread th) {
  if (tBusy || threadExiting() || !gCapture.load(std::memory_order_relaxed) || !active()) return;
  tBusy = true;
  jvmtiThreadInfo info{};
  if (ti->GetThreadInfo(th, &info) == JVMTI_ERROR_NONE) {
    tFrame.clear();
    WireWriter w(tFrame);
    w.begin(6); w.u32(tid()); w.str(info.name ? info.name : ""); w.end();
    emit(tFrame.data(), tFrame.size());
    dealloc(info.name);
    if (info.thread_group) jni->DeleteLocalRef(info.thread_group);
    if (info.context_class_loader) jni->DeleteLocalRef(info.context_class_loader);
  }
  tBusy = false;
}

// Solo los llaman VMInit y el hilo servidor.
void setCapture(bool on) {
  std::lock_guard<std::mutex> g(gCtlMu);
  if (on) gEpoch.fetch_add(1);
  gCapture.store(on);
  jvmtiEventMode mode = on ? JVMTI_ENABLE : JVMTI_DISABLE;
  jvmtiError a = gTi->SetEventNotificationMode(mode, JVMTI_EVENT_METHOD_ENTRY, nullptr);
  jvmtiError b = gTi->SetEventNotificationMode(mode, JVMTI_EVENT_METHOD_EXIT, nullptr);
  LOGI("captura %s (entry=%d exit=%d)", on ? "encendida" : "apagada", a, b);
}

void setFilter(Filter f) {
  std::lock_guard<std::mutex> g(gCtlMu);
  // shortcut: los filtros viejos no se liberan (un callback puede estar leyendolos); cambian pocas veces por sesion.
  gFilter.store(new Filter(std::move(f)), std::memory_order_release);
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
// Filtro del launch: include pedido (si hay) + exclusiones del preset "app".
Filter launchFilter() {
  if (gOpt.include.empty()) return Filter::appPreset();
  Filter f;
  f.set(gOpt.include, Filter::appExclude());
  return f;
}

void cmdLimits(uint32_t n) { gMaxStr.store(std::min(n, kMaxMaxStr)); }
// La configuracion es por conexion: al irse el cliente se apaga la captura y vuelven los valores por defecto.
void cmdDisconnected() {
  setCapture(false);
  gMaxStr.store(kDefaultMaxStr);
  setFilter(launchFilter());
}

void JNICALL emitterThread(jvmtiEnv*, JNIEnv*, void*) {
  emitterLoop(static_cast<uint32_t>(gActivePid), gOpt.process, &gCapture);
}

void JNICALL serverThread(jvmtiEnv*, JNIEnv*, void* arg) {
  static const ServerHooks hooks{cmdStart, cmdStop, cmdFilters, cmdLimits, cmdDisconnected};
  serverLoop(static_cast<int>(reinterpret_cast<intptr_t>(arg)), gOpt.uid, hooks);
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

void JNICALL onVMInit(jvmtiEnv*, JNIEnv* jni, jthread) {
  if (!active()) return;
  initValues(jni);
  int lfd = serverListen(gActivePid);
  if (lfd < 0) { LOGI("no pude abrir @inspector.%d", gActivePid); return; }
  bool ok = startAgentThread(jni, "inspector-emitter", emitterThread, nullptr) &&
            startAgentThread(jni, "inspector-server", serverThread, reinterpret_cast<void*>(static_cast<intptr_t>(lfd)));
  LOGI("VMInit pid=%d socket=@inspector.%d hilos=%d trace=%d", gActivePid, gActivePid, ok, gOpt.traceFromStart);
  if (ok && gOpt.traceFromStart) setCapture(true);
}

std::string selfCmdline() {
  char b[256] = {0};
  FILE* f = fopen("/proc/self/cmdline", "re");
  if (!f) return "";
  size_t n = fread(b, 1, sizeof b - 1, f);
  fclose(f);
  return std::string(b, strnlen(b, n));  // hasta el primer \0
}

}  // namespace

// Nunca devuelve JNI_ERR: abortaria el arranque de la app. Si algo falla, el agente queda inactivo.
extern "C" JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM* vm, char* options, void*) {
  gOpt = parseOptions(options ? options : "");
  std::string cmd = selfCmdline();
  // shouldActivate(): solo el proceso pedido (ver docs/notes/2026-11-30-sigsys-child.md).
  if (gOpt.uid < 0 || gOpt.process.empty() || cmd != gOpt.process) {
    LOGI("inactivo: cmdline=[%s] proc=[%s] uid=%d", cmd.c_str(), gOpt.process.c_str(), gOpt.uid);
    return JNI_OK;
  }
  if (vm->GetEnv(reinterpret_cast<void**>(&gTi), JVMTI_VERSION_1_2) != JNI_OK || !gTi) { LOGI("sin JVMTI"); return JNI_OK; }
  gCache = static_cast<CacheEntry*>(calloc(kCacheSize, sizeof(CacheEntry)));
  if (!gCache) return JNI_OK;
  gFilter.store(new Filter(launchFilter()));

  jvmtiCapabilities pot{}, want{};
  gTi->GetPotentialCapabilities(&pot);
  want.can_generate_method_entry_events = pot.can_generate_method_entry_events;
  want.can_generate_method_exit_events = pot.can_generate_method_exit_events;
  want.can_access_local_variables = pot.can_access_local_variables;
  want.can_tag_objects = pot.can_tag_objects;
  if (gTi->AddCapabilities(&want) != JVMTI_ERROR_NONE) { LOGI("AddCapabilities fallo"); return JNI_OK; }
  gCanLocals = want.can_access_local_variables;

  jvmtiEventCallbacks cb{};
  cb.VMInit = onVMInit;
  cb.MethodEntry = onMethodEntry;
  cb.MethodExit = onMethodExit;
  cb.ThreadStart = onThreadStart;
  gTi->SetEventCallbacks(&cb, sizeof cb);
  gActivePid = getpid();
  gTi->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_VM_INIT, nullptr);
  gTi->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_THREAD_START, nullptr);
  LOGI("activo pid=%d proc=%s uid=%d trace=%d locals=%d include=%zu", gActivePid, gOpt.process.c_str(), gOpt.uid,
       gOpt.traceFromStart, gCanLocals, gOpt.include.size());
  return JNI_OK;
}
