#include "handles.h"

#include <algorithm>
#include <atomic>
#include <mutex>
#include <string>
#include <utility>
#include <vector>

#include "classreg.h"
#include "pintable.h"

namespace insp {

namespace {
std::atomic<jlong> gNext{1};
// gNoted lo tocan inspector-mem (heap, clear) e inspector-call (handle de un objeto devuelto por CALL): el mutex evita
// que un push_back que realoca choque con el recorrido/erase del clear. Las llamadas JVMTI quedan fuera del lock.
std::mutex gNotedMu;
std::vector<std::pair<jlong, uint64_t>> gNoted;  // (handle, generacion)
PinTable gPins;
}  // namespace

jlong handleNext() noexcept { return gNext.fetch_add(1, std::memory_order_relaxed); }

jobject objectForTag(jvmtiEnv* ti, JNIEnv* jni, jlong tag) {
  jint n = 0;
  jobject* objs = nullptr;
  if (tag == 0 || ti->GetObjectsWithTags(1, &tag, &n, &objs, nullptr) != JVMTI_ERROR_NONE) return nullptr;
  jobject o = n > 0 ? objs[0] : nullptr;
  for (jint i = 1; i < n; i++) jni->DeleteLocalRef(objs[i]);
  if (objs) ti->Deallocate(reinterpret_cast<unsigned char*>(objs));
  return o;
}

size_t handlesRoom() { std::lock_guard<std::mutex> g(gNotedMu); return gNoted.size() >= kMaxHandles ? 0 : kMaxHandles - gNoted.size(); }

void handlesNote(jlong handle, uint64_t gen) { std::lock_guard<std::mutex> g(gNotedMu); gNoted.emplace_back(handle, gen); }

jlong handleFor(jvmtiEnv* ti, JNIEnv* jni, jobject o, uint64_t gen, const char** why) {
  const char* dummy = nullptr;
  if (!why) why = &dummy;
  *why = "error de JVMTI al etiquetar el objeto";
  jlong t = 0;
  if (!o || ti->GetTag(o, &t) != JVMTI_ERROR_NONE) return 0;
  if (t) return t;
  jclass cc = jni->FindClass("java/lang/Class");
  bool isClass = cc && jni->IsInstanceOf(o, cc);
  if (jni->ExceptionCheck()) jni->ExceptionClear();
  if (cc) jni->DeleteLocalRef(cc);
  if (isClass) {  // una clase lleva su tag de clase (bit 62): asi su handle abre la vista de estaticos
    char* sig = nullptr;
    if (ti->GetClassSignature(static_cast<jclass>(o), &sig, nullptr) != JVMTI_ERROR_NONE || !sig) return 0;
    std::string s(sig);
    ti->Deallocate(reinterpret_cast<unsigned char*>(sig));
    uint32_t id = classRegistry().add(std::move(s));
    if (!id) { *why = "registro de clases lleno (64 Ki clases): esta clase no se puede etiquetar"; return 0; }
    t = classRegistry().tagFor(id);
    return ti->SetTag(o, t) == JVMTI_ERROR_NONE ? t : 0;
  }
  if (!handlesRoom()) { *why = kHandlesFull; return 0; }
  t = handleNext();
  if (ti->SetTag(o, t) != JVMTI_ERROR_NONE) return 0;
  handlesNote(t, gen);
  return t;
}

int handlePin(jvmtiEnv* ti, JNIEnv* jni, jlong handle, uint64_t gen) {
  if (handle <= 0 || classRegistry().idForTag(handle)) return 6;
  jobject o = objectForTag(ti, jni, handle);
  if (!o) return 3;
  jobject g = jni->NewGlobalRef(o);
  jni->DeleteLocalRef(o);
  if (!g) return 5;
  PinTable::Add r = gPins.add(handle, g, gen);
  if (r != PinTable::ADDED) jni->DeleteGlobalRef(g);
  return r == PinTable::FULL ? 5 : 0;
}

size_t handleUnpin(JNIEnv* jni, jlong handle) {
  std::vector<void*> refs;
  if (handle) { if (void* r = gPins.remove(handle)) refs.push_back(r); }
  else refs = gPins.removeIf(true, 0);
  for (void* r : refs) jni->DeleteGlobalRef(static_cast<jobject>(r));
  return refs.size();
}

void handlesClearOld(jvmtiEnv* ti, JNIEnv* jni, uint64_t curGen) {
  for (void* r : gPins.removeIf(false, curGen)) jni->DeleteGlobalRef(static_cast<jobject>(r));
  std::vector<jlong> old;
  {
    std::lock_guard<std::mutex> g(gNotedMu);
    for (const auto& e : gNoted)
      if (e.second != curGen) old.push_back(e.first);
  }
  if (old.empty()) return;
  constexpr size_t kChunk = 1024;  // acota las referencias locales vivas
  for (size_t i = 0; i < old.size(); i += kChunk) {
    jint n = static_cast<jint>(std::min(kChunk, old.size() - i)), found = 0;
    jobject* objs = nullptr;
    jlong* tags = nullptr;
    if (ti->GetObjectsWithTags(n, old.data() + i, &found, &objs, &tags) != JVMTI_ERROR_NONE) continue;
    for (jint k = 0; k < found; k++) {
      ti->SetTag(objs[k], 0);
      jni->DeleteLocalRef(objs[k]);
    }
    ti->Deallocate(reinterpret_cast<unsigned char*>(objs));
    ti->Deallocate(reinterpret_cast<unsigned char*>(tags));
  }
  std::lock_guard<std::mutex> g(gNotedMu);
  gNoted.erase(std::remove_if(gNoted.begin(), gNoted.end(), [&](const auto& e) { return e.second != curGen; }),
               gNoted.end());
}

}  // namespace insp
