#include "classdump.h"

#include <atomic>
#include <mutex>
#include <string>
#include <vector>

#include "apimethods.h"
#include "handles.h"
#include "memthread.h"
#include "wire.h"

namespace insp {

namespace {
std::mutex gMu;
jclass gTarget = nullptr;  // global ref mientras dura la operacion
std::vector<uint8_t> gBytes;
std::atomic<bool> gArmed{false};
constexpr jint kMaxClassBytes = 64 << 20;  // tope defensivo del byte[]
}  // namespace

void JNICALL classDumpFileLoadHook(jvmtiEnv*, JNIEnv* jni, jclass redefined, jobject, const char*, jobject, jint len,
                                   const unsigned char* data, jint*, unsigned char**) {
  if (!gArmed.load() || !redefined || !data || len <= 0 || len > kMaxClassBytes) return;
  try {
    std::lock_guard<std::mutex> g(gMu);
    if (gTarget && gBytes.empty() && jni->IsSameObject(redefined, gTarget)) gBytes.assign(data, data + len);
  } catch (...) {}
}

void classDump(jvmtiEnv* ti, JNIEnv* jni, const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  PickKind kind;
  jclass k = pickLoadedClass(ti, jni, c.classSig, kind);
  if (!k) { kind == PickKind::Ambiguous ? rep.status(ST_AMBIGUOUS, 0, 0, "firma de clase ambigua: varios classloaders") : rep.status(3, 0, 0, "la clase no está cargada"); return; }

  jboolean mod = JNI_FALSE;
  if (ti->IsModifiableClass(k, &mod) != JVMTI_ERROR_NONE || !mod) {
    jni->DeleteLocalRef(k);
    rep.status(6, 0, 0, "clase no modificable (JVMTI no puede retransformarla): no se puede volcar");
    return;
  }
  {
    std::lock_guard<std::mutex> g(gMu);
    gBytes.clear();
    gTarget = static_cast<jclass>(jni->NewGlobalRef(k));
  }
  jthread th = nullptr;
  ti->GetCurrentThread(&th);
  jvmtiError en = ti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_CLASS_FILE_LOAD_HOOK, th);
  if (en != JVMTI_ERROR_NONE) en = ti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_CLASS_FILE_LOAD_HOOK, nullptr);
  jvmtiError rt = JVMTI_ERROR_INTERNAL;
  if (en == JVMTI_ERROR_NONE) {
    gArmed.store(true);
    rt = ti->RetransformClasses(1, &k);
    gArmed.store(false);
    ti->SetEventNotificationMode(JVMTI_DISABLE, JVMTI_EVENT_CLASS_FILE_LOAD_HOOK, th);
    ti->SetEventNotificationMode(JVMTI_DISABLE, JVMTI_EVENT_CLASS_FILE_LOAD_HOOK, nullptr);
  }
  if (th) jni->DeleteLocalRef(th);
  std::vector<uint8_t> bytes;
  {
    std::lock_guard<std::mutex> g(gMu);
    bytes.swap(gBytes);
    if (gTarget) { jni->DeleteGlobalRef(gTarget); gTarget = nullptr; }
  }
  jni->DeleteLocalRef(k);

  if (en != JVMTI_ERROR_NONE) { rep.status(2, 0, 0, "no disponible: JVMTI no concede ClassFileLoadHook en esta app"); return; }
  if (rt == JVMTI_ERROR_UNMODIFIABLE_CLASS || rt == JVMTI_ERROR_MUST_POSSESS_CAPABILITY) {
    rep.status(6, 0, 0, "RetransformClasses no soportado para esta clase (no modificable / sin capacidad): no se puede volcar");
    return;
  }
  if (rt != JVMTI_ERROR_NONE || bytes.empty()) { rep.status(4, 0, 0, "no se capturaron bytes de la clase (RetransformClasses sin evento)"); return; }

  jbyteArray arr = jni->NewByteArray(static_cast<jsize>(bytes.size()));
  if (!arr) { jni->ExceptionClear(); rep.status(4, 0, 0, "sin memoria para el byte[]"); return; }
  jni->SetByteArrayRegion(arr, 0, static_cast<jsize>(bytes.size()), reinterpret_cast<const jbyte*>(bytes.data()));
  const char* why = nullptr;
  jlong h = handleFor(ti, jni, arr, c.gen, &why);
  if (!h) { rep.status(5, 0, 0, why ? why : "no se pudo etiquetar el byte[]"); return; }
  int p = handlePin(ti, jni, h, c.gen);  // sin pin el GC se lo llevaria antes de que el PC lo lea
  if (p != 0) { rep.status(5, 0, 0, p == 5 ? kPinFull : "no se pudo fijar el byte[]"); return; }
  rep.status(0, static_cast<uint32_t>(bytes.size()), 0, std::to_string(static_cast<long long>(h)));
}

}  // namespace insp
