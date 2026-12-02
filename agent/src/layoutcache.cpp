#include "layoutcache.h"

#include <cstdlib>
#include <cstring>
#include <new>
#include <string>

namespace insp {

ClassLayout* makeLayout(const std::vector<FieldRef>& fs) noexcept {
  size_t n = fs.size() > 0xFFFF ? 0xFFFF : fs.size();
  size_t bytes = sizeof(ClassLayout) + n * sizeof(FieldInfo);
  for (size_t i = 0; i < n; i++) bytes += fs[i].name.size() + 1 + fs[i].sig.size() + 1;
  auto* mem = static_cast<char*>(std::malloc(bytes));
  if (!mem) return nullptr;
  auto* l = reinterpret_cast<ClassLayout*>(mem);
  auto* f = reinterpret_cast<FieldInfo*>(mem + sizeof(ClassLayout));
  char* s = reinterpret_cast<char*>(f + n);
  auto put = [&](const std::string& v) {
    char* at = s;
    std::memcpy(s, v.c_str(), v.size() + 1);
    s += v.size() + 1;
    return at;
  };
  for (size_t i = 0; i < n; i++) {
    const char* name = put(fs[i].name);
    const char* type = put(fs[i].sig);
    f[i] = FieldInfo{name, type, reinterpret_cast<jfieldID>(fs[i].id), type[0]};
  }
  l->n = static_cast<uint16_t>(n);
  l->f = f;
  return l;
}

void freeLayout(ClassLayout* l) noexcept { std::free(l); }

const ClassLayout* LayoutCache::publish(uint32_t id, ClassLayout* fresh) noexcept {
  if (!fresh) return get(id);
  if (id == 0 || id >= kSlots) { freeLayout(fresh); return nullptr; }
  const ClassLayout* cur = nullptr;
  if (slots_[id].compare_exchange_strong(cur, fresh, std::memory_order_acq_rel)) return fresh;
  freeLayout(fresh);  // perdio: otro hilo publico el mismo id
  return cur;
}

LayoutCache& layoutCache() {
  static LayoutCache* c = new LayoutCache;  // nunca se destruye: lo leen callbacks hasta el final del proceso
  return *c;
}

namespace {

void dealloc(jvmtiEnv* ti, void* p) { if (p) ti->Deallocate(static_cast<unsigned char*>(p)); }

bool declared(jvmtiEnv* ti, jclass k, ClassFields& out) {
  jint n = 0;
  jfieldID* fs = nullptr;
  if (ti->GetClassFields(k, &n, &fs) != JVMTI_ERROR_NONE) return false;
  bool ok = true;
  for (jint i = 0; i < n && ok; i++) {
    char *name = nullptr, *sig = nullptr;
    jint mods = 0;
    if (ti->GetFieldName(k, fs[i], &name, &sig, nullptr) == JVMTI_ERROR_NONE && name && sig &&
        ti->GetFieldModifiers(k, fs[i], &mods) == JVMTI_ERROR_NONE)
      out.fields.push_back(FieldDecl{name, sig, (mods & 0x0008) != 0, reinterpret_cast<uintptr_t>(fs[i])});
    else
      ok = false;  // un layout incompleto no se publica (desalinearia los campos)
    dealloc(ti, name);
    dealloc(ti, sig);
  }
  dealloc(ti, fs);
  return ok;
}

}  // namespace

const ClassLayout* layoutFor(jvmtiEnv* ti, JNIEnv* jni, jclass k, uint32_t classId) {
  LayoutCache& cache = layoutCache();
  if (const ClassLayout* l = cache.get(classId)) return l;
  if (!k || classId == 0 || classId >= LayoutCache::kSlots) return nullptr;
  try {
    std::vector<ClassFields> chain;
    bool ok = true;
    for (jclass c = k; c && ok;) {
      chain.emplace_back();
      ok = declared(ti, c, chain.back());
      jclass s = jni->GetSuperclass(c);
      if (c != k) jni->DeleteLocalRef(c);
      c = s;
      if (!ok && c) jni->DeleteLocalRef(c);
    }
    if (!ok) return nullptr;
    return cache.publish(classId, makeLayout(orderFields(chain)));
  } catch (...) {  // sin memoria: sin layout (el nodo sale sin campos)
    return nullptr;
  }
}

}  // namespace insp
