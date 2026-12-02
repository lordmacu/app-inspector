#include "events.h"

#include <android/log.h>
#include <time.h>
#include <unistd.h>

#include <atomic>
#include <cstring>
#include <string>
#include <vector>

#include "budget.h"
#include "emitter.h"
#include "hooks.h"
#include "hooktable.h"
#include "values.h"
#include "wire.h"

namespace insp {

namespace {

int gThrowId = -1, gCatchId = -1;
jfieldID gDetailMessage;


void dealloc(jvmtiEnv* ti, void* p) { if (p) ti->Deallocate(static_cast<unsigned char*>(p)); }

struct LocalFrame {
  JNIEnv* jni;
  bool ok;
  explicit LocalFrame(JNIEnv* j) : jni(j), ok(j->PushLocalFrame(16) == JNI_OK) {}
  ~LocalFrame() { if (ok) jni->PopLocalFrame(nullptr); }
};

// "Lcom/x/Y$Z;" -> "com.x.Y$Z"
std::string dotted(const char* sig) {
  std::string s(sig);
  if (s.size() >= 2 && s[0] == 'L' && s.back() == ';') s = s.substr(1, s.size() - 2);
  for (char& ch : s) if (ch == '/') ch = '.';
  return s;
}

std::string methodText(jvmtiEnv* ti, JNIEnv* jni, jmethodID m) {
  std::string out;
  jclass k = nullptr;
  char *name = nullptr, *msig = nullptr, *csig = nullptr;
  if (ti->GetMethodDeclaringClass(m, &k) == JVMTI_ERROR_NONE && k && ti->GetClassSignature(k, &csig, nullptr) == JVMTI_ERROR_NONE && csig)
    out = dotted(csig);
  if (ti->GetMethodName(m, &name, &msig, nullptr) == JVMTI_ERROR_NONE && name) out += std::string(out.empty() ? "" : ".") + name;
  dealloc(ti, name);
  dealloc(ti, msig);
  dealloc(ti, csig);
  if (k) jni->DeleteLocalRef(k);
  return out;
}

// Linea de `location` (la entrada con el mayor start_location <= location); -1 si no hay tabla.
int lineOf(jvmtiEnv* ti, jmethodID m, jlocation location) {
  jint n = 0;
  jvmtiLineNumberEntry* tab = nullptr;
  if (ti->GetLineNumberTable(m, &n, &tab) != JVMTI_ERROR_NONE || !tab) return -1;
  int line = -1;
  jlocation best = -1;
  for (jint i = 0; i < n; i++)
    if (tab[i].start_location <= location && tab[i].start_location >= best) { best = tab[i].start_location; line = tab[i].line_number; }
  dealloc(ti, tab);
  return line;
}

void emitException(jvmtiEnv* ti, JNIEnv* jni, int id, jmethodID method, jlocation location, jobject exception) {
  if (id < 0 || !exception) return;  // el tope ya lo cobro el callback
  bool own = !jni->ExceptionCheck();  // nunca limpiar una excepcion que no sea nuestra
  LocalFrame lf(jni);
  if (!lf.ok) { countDropped(Channel::Hooks, DropWhy::NoFrame); return; }
  std::string cls = "?";
  if (jclass k = jni->GetObjectClass(exception)) {
    char* sig = nullptr;
    if (ti->GetClassSignature(k, &sig, nullptr) == JVMTI_ERROR_NONE && sig) cls = dotted(sig);
    dealloc(ti, sig);
  }
  jint hash = 0;
  ti->GetObjectHashCode(exception, &hash);
  size_t maxStr = hookValueCap(currentMaxStr(), 3, kHookRingBytes);  // 3 STRING variables en la trama
  std::vector<uint8_t>& f = hookFrameBuf();
  WireWriter w(f);
  w.begin(MSG_HOOK); w.u64(hookNowNanos()); w.u32(static_cast<uint32_t>(gettid())); w.u16(static_cast<uint16_t>(id)); w.u8(0);
  w.u64(static_cast<uint32_t>(hash)); w.u8(5);
  w.valueString(cls, maxStr);
  jobject msg = gDetailMessage ? jni->GetObjectField(exception, gDetailMessage) : nullptr;
  if (own && jni->ExceptionCheck()) { jni->ExceptionClear(); msg = nullptr; }
  writeObject(ti, jni, msg, w, maxStr);
  w.valueString(methodText(ti, jni, method), maxStr);
  w.valueInt(lineOf(ti, method, location));
  // R8 sin LineNumberTable (release) mapea por posicion de codigo: el mapping.txt trae "lineas" que son el dex pc, asi que
  // se manda tambien `location` (el pc) para que el retrace de la app lo use cuando la linea es -1.
  w.valueInt(static_cast<jint>(location));
  w.end();
  if (!emit(f.data(), f.size(), Channel::Hooks)) hooksNoteDrop(static_cast<uint16_t>(id));
  hookFrameDone();
}

}  // namespace

void eventsInit(jvmtiEnv* ti, JNIEnv* jni, int mode) {
  size_t n = 0;
  const HookSpec* t = hookTable(&n);
  for (size_t i = 0; i < n; i++) {
    if (!(t[i].flags & kHookVirtual)) continue;
    if (std::strcmp(t[i].name, "exception.throw") == 0) gThrowId = static_cast<int>(i);
    if (std::strcmp(t[i].name, "exception.catch") == 0) gCatchId = static_cast<int>(i);
  }
  jclass th = jni->FindClass("java/lang/Throwable");
  if (th) {
    gDetailMessage = jni->GetFieldID(th, "detailMessage", "Ljava/lang/String;");  // campo de la plataforma: existe
    jni->DeleteLocalRef(th);
  }
  if (jni->ExceptionCheck()) jni->ExceptionClear();
  jvmtiCapabilities caps{};
  ti->GetCapabilities(&caps);
  const char* why = nullptr;
  if (gThrowId < 0 || gCatchId < 0) why = "sin ganchos de excepciones en la tabla";
  else if (hooksUnavailable(static_cast<uint16_t>(gThrowId))) why = "gancho exception.throw no disponible";
  else if (!caps.can_generate_exception_events) why = "sin capacidad can_generate_exception_events";
  else if (!gDetailMessage) why = "Throwable.detailMessage no existe";
  if (why || mode <= 0) {
    auto mark = why ? hooksMarkUnavailable : hooksMarkDisabled;  // sin why: lo apago la opcion exc=0
    if (gThrowId >= 0) mark(static_cast<uint16_t>(gThrowId), why ? why : "exc=0");
    if (gCatchId >= 0) mark(static_cast<uint16_t>(gCatchId), why ? why : "exc=0");
    __android_log_print(ANDROID_LOG_INFO, "inspector", "eventos de excepciones: no disponibles (%s)", why ? why : "exc=0");
    gThrowId = gCatchId = -1;
    return;
  }
  if (ti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_EXCEPTION, nullptr) != JVMTI_ERROR_NONE) {
    hooksMarkUnavailable(static_cast<uint16_t>(gThrowId), "no se pudo habilitar el evento Exception");
    hooksMarkUnavailable(static_cast<uint16_t>(gCatchId), "no se pudo habilitar el evento Exception");
    __android_log_print(ANDROID_LOG_INFO, "inspector", "eventos de excepciones: no se pudo habilitar Exception");
    gThrowId = gCatchId = -1;
    return;
  }
  if (mode < 2) {
    hooksMarkDisabled(static_cast<uint16_t>(gCatchId), "exc=1");
    gCatchId = -1;
  } else if (hooksUnavailable(static_cast<uint16_t>(gCatchId))) {  // su gancho ya quedo no disponible: no se habilita
    gCatchId = -1;
  } else if (ti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_EXCEPTION_CATCH, nullptr) != JVMTI_ERROR_NONE) {
    hooksMarkUnavailable(static_cast<uint16_t>(gCatchId), "no se pudo habilitar el evento ExceptionCatch");
    gCatchId = -1;
  }
  __android_log_print(ANDROID_LOG_INFO, "inspector", "eventos de excepciones: activos exc=%d (throw=%d catch=%d)", mode, gThrowId, gCatchId);
}

void eventsOnException(jvmtiEnv* ti, JNIEnv* jni, jmethodID method, jlocation location, jobject exception) {
  emitException(ti, jni, gThrowId, method, location, exception);
}

void eventsOnExceptionCatch(jvmtiEnv* ti, JNIEnv* jni, jmethodID method, jlocation location, jobject exception) {
  emitException(ti, jni, gCatchId, method, location, exception);
}

}  // namespace insp
