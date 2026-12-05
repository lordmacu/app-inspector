#include "apiclasses.h"

#include <algorithm>

#include "apimethods.h"
#include "memthread.h"
#include "memwire.h"
#include "wire.h"

namespace insp {

// Estima el JSON de classesJson (~50 B por clase, 3 por interfaz, ~22 por método, más los textos) y los dos contadores u16.
size_t hitBytes(const ClassHit& h) {
  size_t b = h.sig.size() + h.super.size() + 50 + 4;
  for (const auto& i : h.interfaces) b += i.size() + 3;
  for (const auto& m : h.methods) b += m.first.size() + m.second.size() + 22;
  return b;
}

bool armable(int modifiers) { return !(modifiers & ACC_UNARMABLE); }

bool returnMatches(const std::string& jniSig, const std::string& want) {
  auto p = jniSig.rfind(')');
  return p != std::string::npos && jniSig.compare(p + 1, std::string::npos, want) == 0;
}

namespace {

// Presupuesto en bytes de JSON estimados (hitBytes): el último hit puede pasarse, así una página queda bajo ~20 KB tras classesJson.
constexpr size_t kClassesByteBudget = 16 * 1024;

std::string sigOf(jvmtiEnv* ti, jclass k) {
  char* s = nullptr;
  std::string r;
  if (ti->GetClassSignature(k, &s, nullptr) == JVMTI_ERROR_NONE && s) r = s;
  if (s) ti->Deallocate(reinterpret_cast<unsigned char*>(s));
  return r;
}

std::vector<std::string> ifacesOf(jvmtiEnv* ti, JNIEnv* jni, jclass k) {
  std::vector<std::string> out;
  jint n = 0;
  jclass* is = nullptr;
  if (ti->GetImplementedInterfaces(k, &n, &is) != JVMTI_ERROR_NONE || !is) return out;
  for (jint i = 0; i < n; i++) {
    out.push_back(sigOf(ti, is[i]));
    jni->DeleteLocalRef(is[i]);
  }
  ti->Deallocate(reinterpret_cast<unsigned char*>(is));
  return out;
}

// Métodos armables de k cuyo retorno casa con `ret`, con su descriptor JNI completo.
void methodsReturning(jvmtiEnv* ti, jclass k, const std::string& ret, std::vector<std::pair<std::string, std::string>>& out) {
  jint mn = 0;
  jmethodID* ms = nullptr;
  if (ti->GetClassMethods(k, &mn, &ms) != JVMTI_ERROR_NONE || !ms) return;
  for (jint i = 0; i < mn; i++) {
    jint mods = 0;
    if (ti->GetMethodModifiers(ms[i], &mods) != JVMTI_ERROR_NONE || !armable(mods)) continue;
    char* nm = nullptr;
    char* sg = nullptr;
    if (ti->GetMethodName(ms[i], &nm, &sg, nullptr) == JVMTI_ERROR_NONE && nm && sg && returnMatches(sg, ret))
      out.emplace_back(nm, sg);
    if (nm) ti->Deallocate(reinterpret_cast<unsigned char*>(nm));
    if (sg) ti->Deallocate(reinterpret_cast<unsigned char*>(sg));
  }
  ti->Deallocate(reinterpret_cast<unsigned char*>(ms));
}

// La interfaz por nombre con puntos: exacta por firma (Lokhttp3/Interceptor;) o, si el shading la reubicó, por sufijo
// del nombre simple (/Interceptor;), solo si es interfaz (onlyIface; --assignable-to acepta cualquier clase) y preferiendo la del loader de la app. Devuelve una de las clases de ks.
jclass resolveInterface(jvmtiEnv* ti, JNIEnv* jni, jobject app, jclass* ks, jint n, const std::string& dotted, bool onlyIface = true) {
  std::string want = "L";
  for (char ch : dotted) want += (ch == '.' ? '/' : ch);
  want += ';';
  std::string suffix = "/" + dotted.substr(dotted.find_last_of('.') + 1) + ";";
  jclass suff = nullptr;
  bool suffApp = false;
  for (jint i = 0; i < n; i++) {
    std::string s = sigOf(ti, ks[i]);
    if (s == want) return ks[i];
    if (suffApp || s.size() < suffix.size() || s.compare(s.size() - suffix.size(), suffix.size(), suffix) != 0) continue;
    jint mods = 0;
    if (ti->GetClassModifiers(ks[i], &mods) != JVMTI_ERROR_NONE || (onlyIface && !(mods & 0x0200))) continue;  // ACC_INTERFACE
    bool inApp = false;
    if (app) {
      jobject ld = nullptr;
      ti->GetClassLoader(ks[i], &ld);
      inApp = ld && jni->IsSameObject(ld, app);
      if (ld) jni->DeleteLocalRef(ld);
    }
    if (!suff || inApp) {
      suff = ks[i];
      suffApp = inApp;
    }
  }
  return suff;
}

}  // namespace

void enumClasses(jvmtiEnv* ti, JNIEnv* jni, const ClassSpec& spec, std::vector<ClassHit>& out, int& total, int& scannedTo,
                 bool& truncated) {
  total = 0;
  scannedTo = spec.from;
  truncated = false;
  jint n = 0;
  jclass* ks = nullptr;
  if (ti->GetLoadedClasses(&n, &ks) != JVMTI_ERROR_NONE || !ks) return;

  jobject app = spec.inApp || spec.mode != MODE_RETURNS ? appLoader(ti, jni) : nullptr;
  jobject ifaceG = nullptr;
  if (spec.mode != MODE_RETURNS) {
    jclass local = resolveInterface(ti, jni, app, ks, n, spec.name, spec.mode == MODE_IMPLEMENTS);
    if (local) ifaceG = jni->NewGlobalRef(local);
  }
  auto iface = reinterpret_cast<jclass>(ifaceG);

  size_t bytes = 0;
  for (jint i = spec.from; i < n; i++) {
    jclass k = ks[i];

    bool skip = false;
    if (spec.inApp) {
      jobject ld = nullptr;
      ti->GetClassLoader(k, &ld);
      skip = !(ld && app && jni->IsSameObject(ld, app));
      if (ld) jni->DeleteLocalRef(ld);
    }

    std::vector<std::pair<std::string, std::string>> methods;
    bool keep = false;
    if (!skip) {
      if (spec.mode != MODE_RETURNS)
        keep = iface && !jni->IsSameObject(k, iface) && jni->IsAssignableFrom(k, iface);
      else {
        methodsReturning(ti, k, spec.retSig, methods);
        keep = !methods.empty();
      }
    }
    if (keep) {
      total++;
      if (static_cast<int>(out.size()) < spec.limit && bytes < kClassesByteBudget) {
        ClassHit h;
        h.sig = sigOf(ti, k);
        jclass sup = jni->GetSuperclass(k);
        if (sup) {
          h.super = sigOf(ti, sup);
          jni->DeleteLocalRef(sup);
        }
        h.interfaces = ifacesOf(ti, jni, k);
        h.methods = std::move(methods);
        bytes += hitBytes(h);
        out.push_back(std::move(h));
      } else {
        if (!truncated) scannedTo = i;  // reanudar aquí: la primera coincidencia que no cupo (--from scannedTo)
        truncated = true;
      }
    }
    jni->DeleteLocalRef(k);
  }
  if (!truncated) scannedTo = n;  // se escaneó todo: no hay más páginas

  if (ifaceG) jni->DeleteGlobalRef(ifaceG);
  if (app) jni->DeleteLocalRef(app);
  ti->Deallocate(reinterpret_cast<unsigned char*>(ks));
}

void classesEnum(jvmtiEnv* ti, JNIEnv* jni, const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  if (c.classSig.empty()) {
    rep.status(6, 0, 0, "falta la interfaz (modo 0) o el tipo de retorno JNI (modo 1)");
    return;
  }
  ClassSpec spec;
  spec.mode = c.mode;
  spec.inApp = c.all != 0;
  spec.from = static_cast<int>(std::min<uint32_t>(c.from, 0x7fffffff));
  spec.limit = std::clamp<int>(c.max ? static_cast<int>(c.max) : 200, 1, 500);
  if (spec.mode != MODE_RETURNS)
    spec.name = c.classSig;
  else
    spec.retSig = c.classSig;

  std::vector<ClassHit> hits;
  int total = 0, scannedTo = 0;
  bool truncated = false;
  enumClasses(ti, jni, spec, hits, total, scannedTo, truncated);

  std::vector<uint8_t> f;
  WireWriter w(f);
  w.begin(MSG_CLASSES);
  w.u32(c.reqId);
  w.u8(truncated ? 1 : 0);
  w.u32(static_cast<uint32_t>(total));
  w.u32(static_cast<uint32_t>(scannedTo));
  w.u16(static_cast<uint16_t>(hits.size()));
  for (const ClassHit& h : hits) {
    w.str(h.sig);
    w.str(h.super);
    w.u16(static_cast<uint16_t>(h.interfaces.size()));
    for (const std::string& i : h.interfaces) w.str(i);
    w.u16(static_cast<uint16_t>(h.methods.size()));
    for (const auto& m : h.methods) {
      w.str(m.first);
      w.str(m.second);
    }
  }
  w.end();
  rep.final(f);
}

}  // namespace insp
