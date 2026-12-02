#include "objcopy_jni.h"

#include <time.h>
#if defined(__x86_64__)
#include <x86intrin.h>
#endif

#include <algorithm>
#include <new>
#include <string>

#include "classreg.h"
#include "layoutcache.h"
#include "objcopy.h"
#include "values.h"

namespace insp {

namespace {

// Memoria del recorrido: una por hilo, la primera vez (trivial: sin destructor thread_local; ThreadEnd la libera).
thread_local CopyScratch<jobject>* tScratch;
thread_local uint64_t tColdNs;  // tiempo de preparar clases nuevas en el disparo actual (no cuenta para `ms`)

uint64_t monoNs() {
  timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return static_cast<uint64_t>(t.tv_sec) * 1000000000ull + static_cast<uint64_t>(t.tv_nsec);
}

// Reloj de los cortes por tiempo (`ms`). En el emulador x86_64 el reloj del sistema es HPET: cada lectura cuesta 10-30 us,
// mas que copiar un nodo chico. Ahi se reutiliza la ultima lectura mientras el TSC diga que pasaron menos de kTscFresh
// ciclos (25-100 us a 1-4 GHz); si el TSC retrocede, se lee. El corte por tiempo llega a lo sumo eso tarde.
thread_local uint64_t tLastNs;
#if defined(__x86_64__)
constexpr uint64_t kTscFresh = 100000;
thread_local uint64_t tLastTsc;
#endif
uint64_t clockNs() {
#if defined(__x86_64__)
  uint64_t tsc = __rdtsc();
  if (tLastNs && tsc - tLastTsc < kTscFresh) return tLastNs;
  tLastTsc = tsc;
#endif
  return tLastNs = monoNs();
}

struct JniAccess {
  using Ref = jobject;
  jvmtiEnv* ti;
  JNIEnv* jni;
  std::vector<uint8_t>& f;
  bool err = false;

  bool ok() {  // excepcion JNI pendiente (p. ej. arreglo que cambio de largo): se limpia y se marca
    if (!jni->ExceptionCheck()) return true;
    jni->ExceptionClear();
    err = true;
    return false;
  }

  bool info(Ref o, CopyObj& out) {
    jclass k = jni->GetObjectClass(o);
    if (!k) { ok(); return false; }
    ClassRegistry& reg = classRegistry();
    jlong tag = 0;
    ti->GetTag(k, &tag);
    uint32_t id = reg.idForTag(tag);
    if (!id && tag == 0) {  // primera vez que se ve la clase: al registro y su tag (como el heap)
      uint64_t t0 = monoNs();
      char* sig = nullptr;
      if (ti->GetClassSignature(k, &sig, nullptr) == JVMTI_ERROR_NONE && sig) {
        try { id = reg.add(sig); } catch (...) { id = 0; }
        if (id) ti->SetTag(k, reg.tagFor(id));
      }
      if (sig) ti->Deallocate(reinterpret_cast<unsigned char*>(sig));
      if (id) tColdNs += monoNs() - t0;  // solo si quedo registrada: una vez por clase (registro lleno: cuenta para ms)
    }
    jni->DeleteLocalRef(k);
    const std::string* s = reg.sig(id);
    if (!s) return false;
    out = CopyObj{*s, id, copyKindOf(*s)};
    return true;
  }
  uint32_t hash(Ref o) {
    jint h = 0;
    ti->GetObjectHashCode(o, &h);
    return static_cast<uint32_t>(h);
  }
  bool same(Ref a, Ref b) { return jni->IsSameObject(a, b) == JNI_TRUE; }
  uint32_t length(Ref a) { return static_cast<uint32_t>(jni->GetArrayLength(static_cast<jarray>(a))); }
  const ClassLayout* layout(Ref o, uint32_t id) {
    if (const ClassLayout* l = layoutCache().get(id)) return l;
    uint64_t t0 = monoNs();
    jclass k = jni->GetObjectClass(o);
    if (!k) { ok(); return nullptr; }
    const ClassLayout* l = layoutFor(ti, jni, k, id);
    if (l) tColdNs += monoNs() - t0;  // solo si se publico (un layout que falla se reintenta: cuenta para ms)
    jni->DeleteLocalRef(k);
    ok();
    return l;
  }
  void writeLeaf(Ref o, std::string_view sig, WireWriter& w, size_t maxStr) {
    if (!writeLeafBySig(jni, o, sig, w, maxStr)) writeObject(ti, jni, o, w, maxStr);
    ok();
  }
  void writeBytes(Ref a, WireWriter& w, size_t maxBytes) {
    auto ba = static_cast<jbyteArray>(a);
    size_t total = static_cast<size_t>(jni->GetArrayLength(ba));
    size_t k = std::min(total, maxBytes);
    size_t mark = f.size();
    w.u8(13); w.u8(k < total ? 1 : 0); w.u32(static_cast<uint32_t>(total)); w.u32(static_cast<uint32_t>(k));
    if (!k) return;
    size_t at = f.size();
    f.resize(at + k);
    jni->GetByteArrayRegion(ba, 0, static_cast<jsize>(k), reinterpret_cast<jbyte*>(&f[at]));
    if (!ok()) { f.resize(mark); w.valueUnreadable(); }
  }
  // char[] -> STRING en UTF-8 modificado (como GetStringUTFRegion), cortado en maxStr bytes sin partir un caracter.
  void writeChars(Ref a, WireWriter& w, size_t maxStr) {
    auto ca = static_cast<jcharArray>(a);
    jsize len = jni->GetArrayLength(ca);
    size_t mark = f.size();
    w.u8(8); w.u8(0); w.u32(0);
    size_t start = f.size();
    bool cut = false;
    jchar buf[256];
    for (jsize i = 0; i < len && !cut; i += 256) {
      jsize n = std::min<jsize>(256, len - i);
      jni->GetCharArrayRegion(ca, i, n, buf);
      if (!ok()) { f.resize(mark); w.valueUnreadable(); return; }
      for (jsize j = 0; j < n; j++) {
        unsigned c = buf[j];
        size_t need = c != 0 && c < 0x80 ? 1 : c < 0x800 ? 2 : 3;  // NUL como C0 80
        if (f.size() - start + need > maxStr) { cut = true; break; }
        if (need == 1) { f.push_back(static_cast<uint8_t>(c)); }
        else if (need == 2) { f.push_back(static_cast<uint8_t>(0xC0 | (c >> 6))); f.push_back(static_cast<uint8_t>(0x80 | (c & 0x3F))); }
        else {
          f.push_back(static_cast<uint8_t>(0xE0 | (c >> 12)));
          f.push_back(static_cast<uint8_t>(0x80 | ((c >> 6) & 0x3F)));
          f.push_back(static_cast<uint8_t>(0x80 | (c & 0x3F)));
        }
      }
    }
    auto n = static_cast<uint32_t>(f.size() - start);
    f[mark + 1] = cut ? 1 : 0;
    for (int i = 0; i < 4; i++) f[mark + 2 + i] = static_cast<uint8_t>(n >> (8 * i));
  }
  void writePrimField(Ref o, const FieldInfo& fi, WireWriter& w) {
    switch (fi.kind) {
      case 'Z': w.valueBool(jni->GetBooleanField(o, fi.id) != 0); break;
      case 'B': w.valueInt(jni->GetByteField(o, fi.id)); break;
      case 'C': w.valueChar(jni->GetCharField(o, fi.id)); break;
      case 'S': w.valueInt(jni->GetShortField(o, fi.id)); break;
      case 'I': w.valueInt(jni->GetIntField(o, fi.id)); break;
      case 'J': w.valueLong(jni->GetLongField(o, fi.id)); break;
      case 'F': w.valueFloat(jni->GetFloatField(o, fi.id)); break;
      case 'D': w.valueDouble(jni->GetDoubleField(o, fi.id)); break;
      default: w.valueUnreadable(); break;
    }
    ok();
  }
  Ref readRefField(Ref o, const FieldInfo& fi) {
    jobject r = jni->GetObjectField(o, fi.id);
    return ok() ? r : nullptr;
  }
  void writePrimElem(Ref a, char kind, uint32_t i, WireWriter& w) {
    auto at = static_cast<jsize>(i);
    switch (kind) {
      case 'Z': { jboolean v = 0; jni->GetBooleanArrayRegion(static_cast<jbooleanArray>(a), at, 1, &v); if (ok()) w.valueBool(v != 0); else w.valueUnreadable(); return; }
      case 'S': { jshort v = 0; jni->GetShortArrayRegion(static_cast<jshortArray>(a), at, 1, &v); if (ok()) w.valueInt(v); else w.valueUnreadable(); return; }
      case 'I': { jint v = 0; jni->GetIntArrayRegion(static_cast<jintArray>(a), at, 1, &v); if (ok()) w.valueInt(v); else w.valueUnreadable(); return; }
      case 'J': { jlong v = 0; jni->GetLongArrayRegion(static_cast<jlongArray>(a), at, 1, &v); if (ok()) w.valueLong(v); else w.valueUnreadable(); return; }
      case 'F': { jfloat v = 0; jni->GetFloatArrayRegion(static_cast<jfloatArray>(a), at, 1, &v); if (ok()) w.valueFloat(v); else w.valueUnreadable(); return; }
      case 'D': { jdouble v = 0; jni->GetDoubleArrayRegion(static_cast<jdoubleArray>(a), at, 1, &v); if (ok()) w.valueDouble(v); else w.valueUnreadable(); return; }
      default: w.valueUnreadable(); return;  // [B y [C no llegan aca (BYTES/STRING)
    }
  }
  Ref readElem(Ref a, uint32_t i) {
    jobject r = jni->GetObjectArrayElement(static_cast<jobjectArray>(a), static_cast<jsize>(i));
    return ok() ? r : nullptr;
  }
  void drop(Ref r) { if (r) jni->DeleteLocalRef(r); }
  uint64_t nowNs() { return clockNs() - tColdNs; }
  bool takeError() { bool e = err; err = false; return e; }
  CopyScratch<jobject>* scratch() {
    if (!tScratch) tScratch = new (std::nothrow) CopyScratch<jobject>;
    return tScratch;
  }
};

}  // namespace

uint8_t copyObjectJni(jvmtiEnv* ti, JNIEnv* jni, jobject root, std::string_view step, uint8_t depth, const CaptureOpts& o,
                      size_t maxStr, size_t maxBytes, std::vector<uint8_t>& f, size_t cap, uint64_t deadlineNs) {
  // Nodos vivos (a lo sumo o.nodes) + los transitorios de un campo (clase, valor, superclases del layout).
  if (jni->PushLocalFrame(static_cast<jint>(std::min<uint32_t>(o.nodes, kMaxCopyNodes)) + 16) != JNI_OK) {
    jni->ExceptionClear();  // OutOfMemoryError de PushLocalFrame
    if (root) jni->DeleteLocalRef(root);
    return kCopyJni;
  }
  JniAccess acc{ti, jni, f};
  CopyWriter cw(f, cap);
  // La raiz vive en el frame de quien llama: el recorrido trabaja (y suelta) una copia local de este frame.
  uint8_t flags = copyGraph(acc, root ? jni->NewLocalRef(root) : nullptr, step, depth, o, maxStr, maxBytes, cw, deadlineNs);
  jni->PopLocalFrame(nullptr);
  if (root) jni->DeleteLocalRef(root);
  return flags;
}

void copyFireStart(uint64_t nowNs, uint64_t tsc) noexcept {
  tColdNs = 0;
  tLastNs = nowNs;
#if defined(__x86_64__)
  tLastTsc = tsc;
#else
  (void)tsc;
#endif
}

uint64_t copyTsc() noexcept {
#if defined(__x86_64__)
  return __rdtsc();
#else
  return 0;
#endif
}

void copyThreadEnd() noexcept {
  delete tScratch;
  tScratch = nullptr;
}

}  // namespace insp
