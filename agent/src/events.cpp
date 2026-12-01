#include "events.h"

#include <android/log.h>
#include <time.h>
#include <unistd.h>

#include <atomic>
#include <cstring>
#include <string>
#include <vector>

#include "emitter.h"
#include "hooks.h"
#include "hooktable.h"
#include "values.h"
#include "wire.h"

namespace insp {

namespace {

int gThrowId = -1, gCatchId = -1;
jfieldID gDetailMessage;

std::atomic<uint64_t> gWindowStart{0};
std::atomic<int> gWindowCount{0};

uint64_t nowNs() {
  timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return static_cast<uint64_t>(t.tv_sec) * 1000000000ull + static_cast<uint64_t>(t.tv_nsec);
}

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
  if (id < 0 || !exception || !exceptionBudgetTake(nowNs())) {
    if (id >= 0 && exception) countDropped(Channel::Hooks);
    return;
  }
  bool own = !jni->ExceptionCheck();  // nunca limpiar una excepcion que no sea nuestra
  LocalFrame lf(jni);
  if (!lf.ok) { countDropped(Channel::Hooks); return; }
  std::string cls = "?";
  if (jclass k = jni->GetObjectClass(exception)) {
    char* sig = nullptr;
    if (ti->GetClassSignature(k, &sig, nullptr) == JVMTI_ERROR_NONE && sig) cls = dotted(sig);
    dealloc(ti, sig);
  }
  jint hash = 0;
  ti->GetObjectHashCode(exception, &hash);
  size_t maxStr = currentMaxStr();
  std::vector<uint8_t>& f = hookFrameBuf();
  WireWriter w(f);
  w.begin(MSG_HOOK); w.u64(nowNs()); w.u32(static_cast<uint32_t>(gettid())); w.u16(static_cast<uint16_t>(id)); w.u8(0);
  w.u64(static_cast<uint32_t>(hash)); w.u8(4);
  w.valueString(cls, maxStr);
  jobject msg = gDetailMessage ? jni->GetObjectField(exception, gDetailMessage) : nullptr;
  if (own && jni->ExceptionCheck()) { jni->ExceptionClear(); msg = nullptr; }
  writeObject(ti, jni, msg, w, maxStr);
  w.valueString(methodText(ti, jni, method), maxStr);
  w.valueInt(lineOf(ti, method, location));
  w.end();
  emit(f.data(), f.size(), Channel::Hooks);
  hookFrameDone();
}

}  // namespace

bool exceptionBudgetTake(uint64_t now) {
  uint64_t start = gWindowStart.load(std::memory_order_relaxed);
  if (now - start >= 1000000000ull) {
    if (gWindowStart.compare_exchange_strong(start, now)) gWindowCount.store(0, std::memory_order_relaxed);
  }
  return gWindowCount.fetch_add(1, std::memory_order_relaxed) < kExceptionsPerSecond;
}

void eventsInit(jvmtiEnv* ti, JNIEnv* jni) {
  size_t n = 0;
  const HookSpec* t = hookTable(&n);
  for (size_t i = 0; i < n; i++) {
    if (!t[i].virt) continue;
    if (std::strcmp(t[i].name, "exception.throw") == 0) gThrowId = static_cast<int>(i);
    if (std::strcmp(t[i].name, "exception.catch") == 0) gCatchId = static_cast<int>(i);
  }
  jclass th = jni->FindClass("java/lang/Throwable");
  if (th) {
    gDetailMessage = jni->GetFieldID(th, "detailMessage", "Ljava/lang/String;");
    jni->DeleteLocalRef(th);
  }
  if (jni->ExceptionCheck()) jni->ExceptionClear();
  jvmtiCapabilities caps{};
  ti->GetCapabilities(&caps);
  if (!caps.can_generate_exception_events || gThrowId < 0 || gCatchId < 0) {
    __android_log_print(ANDROID_LOG_INFO, "inspector", "eventos de excepciones: no disponibles");
    return;
  }
  ti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_EXCEPTION, nullptr);
  ti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_EXCEPTION_CATCH, nullptr);
  __android_log_print(ANDROID_LOG_INFO, "inspector", "eventos de excepciones: activos (throw=%d catch=%d)", gThrowId, gCatchId);
}

void eventsOnException(jvmtiEnv* ti, JNIEnv* jni, jmethodID method, jlocation location, jobject exception) {
  emitException(ti, jni, gThrowId, method, location, exception);
}

void eventsOnExceptionCatch(jvmtiEnv* ti, JNIEnv* jni, jmethodID method, jlocation location, jobject exception) {
  emitException(ti, jni, gCatchId, method, location, exception);
}

}  // namespace insp
