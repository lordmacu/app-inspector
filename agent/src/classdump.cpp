#include "classdump.h"

#include <atomic>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "apimethods.h"
#include "dalvikdis.h"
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

namespace {

void freeJ(jvmtiEnv* ti, void* p) { if (p) ti->Deallocate(static_cast<unsigned char*>(p)); }

// "Lcom/foo/Bar;" -> "com.foo.Bar"; "[I" -> "int[]"; primitivos por nombre.
std::string readable(const std::string& sig) {
  size_t dims = 0;
  while (dims < sig.size() && sig[dims] == '[') dims++;
  std::string t = sig.substr(dims);
  static const char* const prim = "ZBCSIJFDV";
  static const char* const names[] = {"boolean", "byte", "char", "short", "int", "long", "float", "double", "void"};
  if (t.size() == 1) { const char* q = strchr(prim, t[0]); if (q && *q) t = names[q - prim]; }
  else if (t.size() >= 2 && t[0] == 'L' && t.back() == ';') { t = t.substr(1, t.size() - 2); for (auto& ch : t) if (ch == '/') ch = '.'; }
  for (size_t i = 0; i < dims; i++) t += "[]";
  return t;
}

std::string mods(jint m) {
  static const struct { jint bit; const char* n; } kM[] = {{0x1, "public"}, {0x2, "private"}, {0x4, "protected"}, {0x8, "static"}, {0x10, "final"},
    {0x20, "synchronized"}, {0x40, "volatile"}, {0x80, "transient"}, {0x100, "native"}, {0x200, "interface"}, {0x400, "abstract"}};
  std::string r;
  for (auto& e : kM) if (m & e.bit) { if (!r.empty()) r += ' '; r += e.n; }
  return r;
}

std::string classSigOf(jvmtiEnv* ti, jclass k) {
  char* s = nullptr;
  std::string r;
  if (ti->GetClassSignature(k, &s, nullptr) == JVMTI_ERROR_NONE && s) r = s;
  freeJ(ti, s);
  return r;
}

// Texto legible de la clase con reflexion JVMTI + GetBytecodes (sin RetransformClasses ni constant pool).
std::string buildListing(jvmtiEnv* ti, JNIEnv* jni, jclass k) {
  std::string o = "; nota: sin constant pool; los indices (const-string, invoke, field...) no se resuelven\n";
  jint cm = 0;
  ti->GetClassModifiers(k, &cm);
  o += "class " + readable(classSigOf(ti, k));
  jclass sup = jni->GetSuperclass(k);
  if (sup) { o += " extends " + readable(classSigOf(ti, sup)); jni->DeleteLocalRef(sup); }
  jint ni = 0;
  jclass* is = nullptr;
  if (ti->GetImplementedInterfaces(k, &ni, &is) == JVMTI_ERROR_NONE && is) {
    for (jint i = 0; i < ni; i++) { o += (i ? ", " : " implements ") + readable(classSigOf(ti, is[i])); jni->DeleteLocalRef(is[i]); }
  }
  freeJ(ti, is);
  o += "  [" + mods(cm) + "]\n";

  jint nf = 0;
  jfieldID* fs = nullptr;
  if (ti->GetClassFields(k, &nf, &fs) == JVMTI_ERROR_NONE && fs) {
    for (jint i = 0; i < nf; i++) {
      char *nm = nullptr, *sg = nullptr;
      jint fm = 0;
      ti->GetFieldModifiers(k, fs[i], &fm);
      if (ti->GetFieldName(k, fs[i], &nm, &sg, nullptr) == JVMTI_ERROR_NONE)
        o += std::string("  field ") + readable(sg ? sg : "?") + " " + (nm ? nm : "?") + "  [" + mods(fm) + "]\n";
      freeJ(ti, nm); freeJ(ti, sg);
    }
  }
  freeJ(ti, fs);

  jint nm_ = 0;
  jmethodID* ms = nullptr;
  if (ti->GetClassMethods(k, &nm_, &ms) == JVMTI_ERROR_NONE && ms) {
    for (jint i = 0; i < nm_; i++) {
      char *nm = nullptr, *sg = nullptr;
      jint mm = 0;
      ti->GetMethodModifiers(ms[i], &mm);
      if (ti->GetMethodName(ms[i], &nm, &sg, nullptr) == JVMTI_ERROR_NONE)
        o += std::string("  method ") + (nm ? nm : "?") + (sg ? sg : "?") + "  [" + mods(mm) + "]";
      freeJ(ti, nm); freeJ(ti, sg);
      if (mm & 0x400) { o += " (abstract)\n"; continue; }
      if (mm & 0x100) { o += " (native)\n"; continue; }
      jint len = 0;
      unsigned char* code = nullptr;
      if (ti->GetBytecodes(ms[i], &len, &code) == JVMTI_ERROR_NONE && code) {
        o += "\n" + disasmDalvik(code, static_cast<size_t>(len));
      } else {
        o += " (sin bytecode)\n";
      }
      freeJ(ti, code);
      if (o.size() > (24u << 20)) { o += "; ... listing truncado\n"; break; }
    }
  }
  freeJ(ti, ms);
  return o;
}

}  // namespace

// Entrega por handle/pin: la misma que la rama final de classDump.
void classListing(jvmtiEnv* ti, JNIEnv* jni, const MemCmd& c, MemReply& rep) {
  jvmtiCapabilities caps;
  memset(&caps, 0, sizeof caps);
  ti->GetCapabilities(&caps);
  if (!caps.can_get_bytecodes) { rep.status(2, 0, 0, "no disponible: JVMTI no concede can_get_bytecodes en esta app"); return; }
  PickKind kind;
  jclass k = pickLoadedClass(ti, jni, c.classSig, kind);
  if (!k) { kind == PickKind::Ambiguous ? rep.status(ST_AMBIGUOUS, 0, 0, "firma de clase ambigua: varios classloaders") : rep.status(3, 0, 0, "la clase no está cargada"); return; }
  std::string text;
  try { text = buildListing(ti, jni, k); } catch (...) {}
  jni->DeleteLocalRef(k);
  if (text.empty()) { rep.status(4, 0, 0, "no se pudo armar el listing"); return; }
  jbyteArray arr = jni->NewByteArray(static_cast<jsize>(text.size()));
  if (!arr) { jni->ExceptionClear(); rep.status(4, 0, 0, "sin memoria para el byte[]"); return; }
  jni->SetByteArrayRegion(arr, 0, static_cast<jsize>(text.size()), reinterpret_cast<const jbyte*>(text.data()));
  const char* why = nullptr;
  jlong h = handleFor(ti, jni, arr, c.gen, &why);
  if (!h) { rep.status(5, 0, 0, why ? why : "no se pudo etiquetar el byte[]"); return; }
  int p = handlePin(ti, jni, h, c.gen);
  if (p != 0) { rep.status(5, 0, 0, p == 5 ? kPinFull : "no se pudo fijar el byte[]"); return; }
  rep.status(0, static_cast<uint32_t>(text.size()), 0, std::to_string(static_cast<long long>(h)));
}

void classDump(jvmtiEnv* ti, JNIEnv* jni, const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  if (c.all == 1) { classListing(ti, jni, c, rep); return; }  // formato listing: sin RetransformClasses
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
