#include "apimethods.h"

#include <unistd.h>

#include <algorithm>
#include <set>
#include <string>
#include <utility>

#include "classfind.h"
#include "emitter.h"
#include "wire.h"
#include "util.h"

namespace insp {

namespace {


std::string classSigOf(jvmtiEnv* ti, jclass k) {
  char* s = nullptr;
  if (!k || ti->GetClassSignature(k, &s, nullptr) != JVMTI_ERROR_NONE || !s) return {};
  std::string r(s);
  dealloc(ti, s);
  return r;
}

// Metodos declarados en k (no los heredados), con cls = su firma.
void declaredMethods(jvmtiEnv* ti, const std::string& cls, jclass k, std::vector<MethodOut>& out) {
  jint n = 0;
  jmethodID* ms = nullptr;
  if (ti->GetClassMethods(k, &n, &ms) != JVMTI_ERROR_NONE || !ms) return;
  for (jint i = 0; i < n; i++) {
    char *name = nullptr, *sig = nullptr;
    jint mods = 0;
    if (ti->GetMethodName(ms[i], &name, &sig, nullptr) == JVMTI_ERROR_NONE && name && sig &&
        ti->GetMethodModifiers(ms[i], &mods) == JVMTI_ERROR_NONE)
      out.push_back(MethodOut{cls, name, sig, static_cast<uint32_t>(mods)});
    dealloc(ti, name);
    dealloc(ti, sig);
  }
  dealloc(ti, ms);
}

// Envia una trama (METHODS) por la cola de respuestas del cliente que pidio; reintenta con esperas cortas si esta llena.
void sendFrame(uint64_t gen, const std::vector<uint8_t>& f) {
  for (int i = 0; i < 50 && !emitterReply(gen, f.data(), f.size()) && emitterClientGen() == gen; i++) usleep(10 * 1000);
}

void replyStatus(const ApiCmd& c, uint8_t status) {
  std::vector<uint8_t> f;
  WireWriter w(f);
  writeMethods(w, c.reqId, status, {});
  sendFrame(c.gen, f);
}

}  // namespace

// Classloader con mas clases cargadas que no son del BootClassLoader (null). Devuelve una ref local (o nullptr); se
// usa para desempatar firmas cargadas en varios classloaders y como ámbito "de la app" de inspector_classes.
jobject appLoader(jvmtiEnv* ti, JNIEnv* jni, bool skipWebView) {
  jint n = 0;
  jclass* ks = nullptr;
  if (ti->GetLoadedClasses(&n, &ks) != JVMTI_ERROR_NONE || !ks) return nullptr;
  std::vector<std::pair<jobject, int>> counts;  // (ref local al loader, cuantas clases)
  std::vector<char> webview;                    // paralelo a counts: el loader tiene clases del proveedor de WebView
  for (jint i = 0; i < n; i++) {
    jobject ld = nullptr;
    if (ti->GetClassLoader(ks[i], &ld) == JVMTI_ERROR_NONE && ld) {
      bool wv = false;
      if (skipWebView) {  // org.chromium.net (Cronet) lo embeben apps normales: solo los paquetes propios del proveedor
        std::string s = classSigOf(ti, ks[i]);
        wv = s.rfind("Lcom/android/webview/", 0) == 0 || s.rfind("Lorg/chromium/android_webview/", 0) == 0;
      }
      bool found = false;
      for (size_t j = 0; j < counts.size(); j++)
        if (jni->IsSameObject(counts[j].first, ld)) { counts[j].second++; webview[j] = webview[j] || wv; found = true; break; }
      if (found) jni->DeleteLocalRef(ld);
      else { counts.emplace_back(ld, 1); webview.push_back(wv); }
    } else if (ld) {
      jni->DeleteLocalRef(ld);
    }
    jni->DeleteLocalRef(ks[i]);
  }
  dealloc(ti, ks);
  jobject best = nullptr;
  int bestN = 0;
  for (size_t j = 0; j < counts.size(); j++) {
    auto& p = counts[j];
    if (webview[j]) jni->DeleteLocalRef(p.first);
    else if (p.second > bestN) { if (best) jni->DeleteLocalRef(best); best = p.first; bestN = p.second; }
    else jni->DeleteLocalRef(p.first);
  }
  return best;
}

jclass pickLoadedClass(jvmtiEnv* ti, JNIEnv* jni, const std::string& classSig, PickKind& kind) {
  kind = PickKind::NotFound;
  jint n = 0;
  jclass* ks = nullptr;
  if (ti->GetLoadedClasses(&n, &ks) != JVMTI_ERROR_NONE || !ks) return nullptr;
  std::vector<jclass> cands;
  std::vector<jobject> loaders;
  for (jint i = 0; i < n; i++) {
    if (classSigOf(ti, ks[i]) == classSig) {
      jobject ld = nullptr;
      ti->GetClassLoader(ks[i], &ld);  // null = BootClassLoader
      cands.push_back(ks[i]);
      loaders.push_back(ld);
    } else {
      jni->DeleteLocalRef(ks[i]);
    }
  }
  dealloc(ti, ks);

  Pick pick{PickKind::NotFound, 0};
  if (cands.size() <= 1) {
    pick = cands.empty() ? Pick{PickKind::NotFound, 0} : Pick{PickKind::Found, 0};
  } else {
    std::vector<jobject> uniq;  // distintos classloaders (no-null); id = indice+1, 0 = boot/null
    auto idOf = [&](jobject ld) -> uint64_t {
      if (!ld) return 0;
      for (size_t i = 0; i < uniq.size(); i++) if (jni->IsSameObject(uniq[i], ld)) return i + 1;
      uniq.push_back(ld);
      return uniq.size();
    };
    std::vector<uint64_t> ids;
    for (jobject ld : loaders) ids.push_back(idOf(ld));
    jobject app = appLoader(ti, jni);
    uint64_t appId = 0xFFFFFFFFFFFFFFFFull;  // no coincide con ninguno si app no esta entre los candidatos
    if (app) for (size_t i = 0; i < uniq.size(); i++) if (jni->IsSameObject(uniq[i], app)) { appId = i + 1; break; }
    pick = pickClass(ids, appId);
    if (app) jni->DeleteLocalRef(app);
  }

  jclass chosen = nullptr;
  for (size_t i = 0; i < cands.size(); i++) {
    if (pick.kind == PickKind::Found && i == pick.index) chosen = cands[i];
    else jni->DeleteLocalRef(cands[i]);
  }
  for (jobject ld : loaders) if (ld) jni->DeleteLocalRef(ld);
  kind = pick.kind;
  return chosen;
}

std::vector<MethodOut> mergeInherited(std::vector<MethodOut> declared, const std::vector<MethodOut>& inherited) {
  std::set<std::pair<std::string, std::string>> seen;
  for (const auto& m : declared) seen.insert({m.name, m.sig});
  std::vector<MethodOut> out = std::move(declared);
  for (const auto& m : inherited)
    if (seen.insert({m.name, m.sig}).second) out.push_back(m);  // el primero (superclase mas cercana) gana
  std::sort(out.begin(), out.end(), [](const MethodOut& a, const MethodOut& b) {
    if (a.cls != b.cls) return a.cls < b.cls;
    if (a.name != b.name) return a.name < b.name;
    return a.sig < b.sig;
  });
  return out;
}

void apiMethods(jvmtiEnv* ti, JNIEnv* jni, const ApiCmd& c) {
  PickKind kind;
  jclass chosen = pickLoadedClass(ti, jni, c.classSig, kind);
  if (!chosen) { replyStatus(c, kind == PickKind::Ambiguous ? ST_AMBIGUOUS : 3); return; }

  std::vector<MethodOut> declared, inherited;
  declaredMethods(ti, c.classSig, chosen, declared);
  if (c.flags & API_INHERITED) {
    for (jclass sup = jni->GetSuperclass(chosen); sup;) {
      std::string sig = classSigOf(ti, sup);
      declaredMethods(ti, sig, sup, inherited);
      jclass next = jni->GetSuperclass(sup);
      jni->DeleteLocalRef(sup);
      sup = next;
    }
  }
  jni->DeleteLocalRef(chosen);
  std::vector<MethodOut> all = mergeInherited(std::move(declared), inherited);

  std::vector<uint8_t> f;
  WireWriter w(f);
  writeMethods(w, c.reqId, 0, all);
  sendFrame(c.gen, f);
}

}  // namespace insp
