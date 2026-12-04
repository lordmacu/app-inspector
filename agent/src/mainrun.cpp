#include "mainrun.h"

#include <android/log.h>

#include <atomic>
#include <mutex>

#include "bpmux.h"

namespace insp {

namespace {

// Oyente unico (una llamada --on-main a la vez): dispatchMessage@0 tambien lo usan async.msg.run y las reglas, asi que
// el breakpoint real solo se quita por bpmux cuando no queda nadie mas.
constexpr BpListener kMainListener{BpKind::Main, 0};
constexpr BpListener kOnceListener{BpKind::Main, 1};  // one-shot propio (B0b): no toca gPending/gOnMain de CALL --on-main

jobject gHandler = nullptr;      // Handler(Looper.getMainLooper()), global ref
jobject gMainThread = nullptr;   // el hilo principal, global ref
jmethodID gDispatch = nullptr;   // Handler.dispatchMessage(Landroid/os/Message;)V
jmethodID gSendEmpty = nullptr;  // Handler.sendEmptyMessage(I)Z
jmethodID gRemove = nullptr;     // Handler.removeMessages(I)V
std::atomic<uint32_t> gPending{0};
std::atomic<bool> gReady{false};
std::atomic<void (*)(JNIEnv*)> gOnce{nullptr};
void (*gOnMain)(jvmtiEnv*, JNIEnv*, uint32_t) = nullptr;

}  // namespace

void mainRunSetHandler(void (*fn)(jvmtiEnv*, JNIEnv*, uint32_t)) { gOnMain = fn; }

bool mainRunInit(jvmtiEnv* ti, JNIEnv* jni) {
  if (gReady.load()) return true;
  static std::mutex initMu;  // ClassPrepare (webviewdbg) e inspector-call pueden llegar a la vez: sin esto se duplican las global refs
  std::lock_guard<std::mutex> lk(initMu);
  if (gReady.load()) return true;
  jclass looperCls = jni->FindClass("android/os/Looper");
  jclass handlerCls = jni->FindClass("android/os/Handler");
  if (!looperCls || !handlerCls) { jni->ExceptionClear(); return false; }
  jmethodID getMain = jni->GetStaticMethodID(looperCls, "getMainLooper", "()Landroid/os/Looper;");
  jmethodID getThread = jni->GetMethodID(looperCls, "getThread", "()Ljava/lang/Thread;");
  jmethodID ctor = jni->GetMethodID(handlerCls, "<init>", "(Landroid/os/Looper;)V");
  gSendEmpty = jni->GetMethodID(handlerCls, "sendEmptyMessage", "(I)Z");
  gRemove = jni->GetMethodID(handlerCls, "removeMessages", "(I)V");
  gDispatch = jni->GetMethodID(handlerCls, "dispatchMessage", "(Landroid/os/Message;)V");
  if (!getMain || !getThread || !ctor || !gSendEmpty || !gRemove || !gDispatch) { jni->ExceptionClear(); return false; }
  jobject looper = jni->CallStaticObjectMethod(looperCls, getMain);
  jobject th = looper ? jni->CallObjectMethod(looper, getThread) : nullptr;
  jobject handler = looper ? jni->NewObject(handlerCls, ctor, looper) : nullptr;
  bool ok = !jni->ExceptionCheck() && looper && th && handler;
  if (ok) {
    gHandler = jni->NewGlobalRef(handler);
    gMainThread = jni->NewGlobalRef(th);
    // El evento de breakpoint es global (lo comparten los ganchos); habilitarlo es idempotente y NUNCA se desactiva aqui.
    ti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_BREAKPOINT, nullptr);
    ok = gHandler && gMainThread;
  }
  if (jni->ExceptionCheck()) jni->ExceptionClear();
  if (handler) jni->DeleteLocalRef(handler);
  if (th) jni->DeleteLocalRef(th);
  if (looper) jni->DeleteLocalRef(looper);
  jni->DeleteLocalRef(looperCls);
  jni->DeleteLocalRef(handlerCls);
  gReady.store(ok);
  if (!ok) __android_log_print(ANDROID_LOG_INFO, "inspector", "CALL --on-main: no disponible (Handler/Looper)");
  return ok;
}

bool mainRunPost(jvmtiEnv* ti, JNIEnv* jni, uint32_t callId) {
  if (!gReady.load()) return false;
  gPending.store(callId);
  bpmux().remove(gDispatch, 0, kMainListener);  // por si quedo uno de una llamada anterior (add no deduplica)
  if (!bpmux().add(gDispatch, 0, kMainListener)) { gPending.store(0); return false; }
  jni->CallBooleanMethod(gHandler, gSendEmpty, static_cast<jint>(callId));
  if (jni->ExceptionCheck()) jni->ExceptionClear();
  return true;
}

void mainRunCancel(jvmtiEnv* ti, JNIEnv* jni, uint32_t callId) {
  uint32_t mine = callId;
  bool own = gPending.compare_exchange_strong(mine, 0);  // solo la pendiente propia: no pisa la de una llamada posterior
  if (gReady.load()) {
    if (own) bpmux().remove(gDispatch, 0, kMainListener);  // si no era la propia, el oyente es de otra llamada (o ya se quito)
    jni->CallVoidMethod(gHandler, gRemove, static_cast<jint>(callId));
    if (jni->ExceptionCheck()) jni->ExceptionClear();
  }
}

bool mainRunOnce(jvmtiEnv* ti, JNIEnv* jni, void (*fn)(JNIEnv*)) {
  if (!mainRunInit(ti, jni)) return false;
  gOnce.store(fn);
  bpmux().remove(gDispatch, 0, kOnceListener);
  if (!bpmux().add(gDispatch, 0, kOnceListener)) { gOnce.store(nullptr); return false; }
  jni->CallBooleanMethod(gHandler, gSendEmpty, static_cast<jint>(0));
  if (jni->ExceptionCheck()) jni->ExceptionClear();
  return true;
}

bool mainRunOnBreakpoint(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation) {
  if (m != gDispatch) return false;
  if (gOnce.load() && jni->IsSameObject(th, gMainThread)) {
    if (auto fn = gOnce.exchange(nullptr)) {
      bpmux().remove(gDispatch, 0, kOnceListener);
      fn(jni);  // no se devuelve true: este dispatchMessage puede ser de otro mensaje y debe seguir por los demas oyentes
    }
  }
  if (!jni->IsSameObject(th, gMainThread)) return false;  // otra cola / otro hilo
  uint32_t id = gPending.load();
  // CAS y no store(0): si mainRunCancel (vencimiento) o un nuevo post ganaron la carrera, esta llamada ya no es nuestra.
  if (id == 0 || !gPending.compare_exchange_strong(id, 0)) return false;
  bpmux().remove(gDispatch, 0, kMainListener);  // una sola corrida; solo SU oyente, antes de ejecutar
  if (gOnMain) gOnMain(ti, jni, id);
  return true;
}

}  // namespace insp
