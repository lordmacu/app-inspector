#include "apiclasses.h"

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <chrono>

#include "apimethods.h"
#include "memthread.h"
#include "memwire.h"
#include "wire.h"

namespace insp {

// Estima el JSON de classesJson (~50 B por clase, 3 por interfaz, ~22 por método, más los textos) y los dos contadores u16.
size_t hitBytes(const ClassHit& h) {
  size_t b = jsonLen(h.sig) + jsonLen(h.super) + 50 + 4;
  for (const auto& i : h.interfaces) b += jsonLen(i) + 3;
  for (const auto& m : h.methods) b += jsonLen(m.first) + jsonLen(m.second) + 22;
  for (const auto& a : h.anns) b += annBytes(a);
  return b;
}

// Largo del JSON escapado de s (peor caso: comilla/barra 2, control 6, no ASCII 3 por byte, por \uXXXX): el presupuesto va sobre lo serializado.
size_t jsonLen(const std::string& s) {
  size_t n = 0;
  for (unsigned char ch : s) n += (ch == '"' || ch == '\\') ? 2 : ch < 0x20 ? 6 : ch >= 0x80 ? 3 : 1;
  return n;
}

// JSON de una anotación {"member":"..","kind":"..","text":".."} con su coma: 40 B de claves + el nombre del kind (<= 9).
size_t annBytes(const AnnHit& a) { return jsonLen(a.member) + jsonLen(a.text) + 50; }

// Recorta h (primero anotaciones, luego métodos, luego interfaces, de atrás hacia delante) hasta que hitBytes(h) <= max; lo quitado
// se declara en una entrada kind 4 ("omitted") para que nada desaparezca en silencio. Devuelve true si recortó.
bool clipHit(ClassHit& h, size_t max) {
  size_t total = hitBytes(h);  // una sola vez: cada entrada quitada resta su contribucion (O(n), no O(n^2))
  if (total <= max) return false;
  // Los marcadores (kind >= 4: omitted/incomplete) se apartan mientras se recortan las anotaciones ordinarias y se restauran despues.
  std::vector<AnnHit> markers;
  std::vector<AnnHit> ordinary;
  for (AnnHit& a : h.anns) (a.kind >= 4 ? markers : ordinary).push_back(std::move(a));
  h.anns = std::move(ordinary);
  size_t markerBytes = 0;
  for (const AnnHit& m : markers) markerBytes += annBytes(m);
  total -= markerBytes;
  const size_t reserve = 260 + markerBytes;  // la entrada nueva + los marcadores restaurados
  const size_t fixed = jsonLen(h.sig) + jsonLen(h.super) + 54;
  size_t dropA = 0, dropM = 0, dropI = 0;
  if (fixed + reserve > max) {  // los campos fijos solos no caben: diagnostico acotado que aun asi avanza el cursor
    dropA = h.anns.size(); dropM = h.methods.size(); dropI = h.interfaces.size();
    h.anns.clear(); h.methods.clear(); h.interfaces.clear();
    h.sig = clipText(h.sig, 512);
    h.super = clipText(h.super, 512);
    markers.erase(std::remove_if(markers.begin(), markers.end(), [](const AnnHit& m) { return m.kind != 5 && m.kind != 6; }), markers.end());  // incomplete (5) y error (6) se conservan: son el unico diagnostico de que no se pudo inspeccionar la clase
  } else {
    while (total + reserve > max && !h.anns.empty()) { total -= annBytes(h.anns.back()); h.anns.pop_back(); dropA++; }
    while (total + reserve > max && !h.methods.empty()) { total -= jsonLen(h.methods.back().first) + jsonLen(h.methods.back().second) + 22; h.methods.pop_back(); dropM++; }
    while (total + reserve > max && !h.interfaces.empty()) { total -= jsonLen(h.interfaces.back()) + 3; h.interfaces.pop_back(); dropI++; }
  }
  for (AnnHit& m : markers) h.anns.push_back(std::move(m));
  h.anns.push_back({4, "", "entrada recortada por tamano de respuesta: " + std::to_string(dropA) + " anotaciones, " + std::to_string(dropM) +
                               " metodos y " + std::to_string(dropI) + " interfaces omitidos"});
  return true;
}

// Admisión en modo anotado: la página es un prefijo contiguo de coincidencias. La primera siempre entra (ya recortada a kAnnHitMax);
// después, solo si cabe entera; si no, la página termina ahí y el cursor queda en esa clase (sin saltar a otra más pequeña).
bool admitAnnotated(size_t bytes, size_t hitBytesFull, bool pageEmpty, size_t budget) { return pageEmpty || bytes + hitBytesFull <= budget; }

// Aviso de que la reflexion de una clase fallo n veces (excepcion de JNI, p. ej. NoClassDefFoundError por una dependencia ausente, o
// sin marco local; la causa no se conoce, solo el conteo): kind 6. La clase se devuelve como diagnostico para que "no se pudo inspeccionar" no parezca "no casa".
AnnHit reflectErrorMarker(int n) {
  return {6, "", "error de reflexion: " + std::to_string(n) + " llamada(s) de reflexion fallaron al inspeccionar esta clase (causa no determinada; p. ej. una dependencia ausente o falta de memoria); sus anotaciones pueden estar incompletas o faltar"};
}

// ¿Se devuelve la clase? Confirmada (coincidencia real), escaneo incompleto por plazo o fallos de reflexion (esos dos como diagnostico).
bool annKeep(bool confirmed, bool partial, int reflectErrors) { return confirmed || partial || reflectErrors > 0; }

// Cursor de reanudación al vencer el plazo: si ya se omitió una coincidencia por tamaño (truncated), se conserva; si no, el índice actual.
int timeoutCursor(bool alreadyTruncated, int scannedTo, int i) { return alreadyTruncated ? scannedTo : i; }

std::string annType(const std::string& text) {
  if (text.empty() || text[0] != '@') return "";
  size_t p = text.find('(');
  return text.substr(1, p == std::string::npos ? std::string::npos : p - 1);
}

bool annMatches(const std::string& text, const std::string& filter) {
  std::string t = annType(text);
  return !t.empty() && (filter == "*" || t.find(filter) != std::string::npos);
}

// Nombre con puntos de una clase L...; ("Lcom/x/Y;" -> "com.x.Y"); "" si no es una clase (array, primitivo).
static std::string classDotted(const std::string& sig) {
  if (sig.size() < 2 || sig.front() != 'L' || sig.back() != ';') return "";
  std::string d = sig.substr(1, sig.size() - 2);
  for (char& c : d)
    if (c == '/') c = '.';
  return d;
}

bool nameMatches(const std::string& sig, const std::string& q) {
  std::string d = classDotted(sig);
  return !d.empty() && d.find(q) != std::string::npos;
}

bool libPrefixed(const std::string& d) {
  // Prefijos de framework y librerías grandes que nunca son endpoints de la app: recortan el ruido del barrido por nombre (MODE_NAME).
  static const char* kLibs[] = {"android.", "androidx.", "com.android.", "java.", "javax.", "kotlin.", "kotlinx.", "dalvik.", "sun.", "libcore.",
                                "com.google.", "org.", "j$.", "anet.", "com.alibaba.", "com.taobao.", "com.ut.", "com.umeng.",
                                "miui.", "com.miui.", "com.qualcomm.", "vendor.", "com.xiaomi."};  // vendor/ROM (se colaban en el Redmi)
  for (const char* p : kLibs)
    if (d.rfind(p, 0) == 0) return true;  // empieza por el prefijo
  return false;
}

bool libExcluded(const std::string& sig, const std::string& ownPkg) {
  std::string d = classDotted(sig);
  if (d.empty()) return false;
  // La propia app nunca es ruido aunque su paquete caiga bajo un prefijo (org.telegram…, org.videolan…, com.xiaomi.…, com.taobao.…).
  if (!ownPkg.empty() && d.rfind(ownPkg + ".", 0) == 0) return false;
  return libPrefixed(d);
}

// Paquete de este proceso (cmdline hasta ':' — los procesos hijos son "pkg:nombre"). Local: este .cpp tambien entra en el
// binario de tests, que no enlaza agent.cpp (selfCmdline).
static std::string ownPackage() {
  char b[256] = {0};
  FILE* f = fopen("/proc/self/cmdline", "re");
  if (!f) return "";
  size_t n = fread(b, 1, sizeof b - 1, f);
  fclose(f);
  std::string s(b, strnlen(b, n));
  return s.substr(0, s.find(':'));
}

std::string clipText(const std::string& s, size_t max) {
  if (s.size() <= max) return s;
  size_t n = max;
  while (n > 0 && (static_cast<uint8_t>(s[n]) & 0xC0) == 0x80) n--;  // s[n] seria continuacion: retroceder al inicio del caracter
  // UTF-8 modificado: un par sustituto son dos grupos de 3 bytes (ED A0..AF xx + ED B0..BF xx); no cortar entre ambos
  auto u = [&](size_t k) { return static_cast<uint8_t>(s[k]); };
  if (n >= 3 && u(n) == 0xED && (u(n + 1) & 0xF0) == 0xB0 && u(n - 3) == 0xED && (u(n - 2) & 0xF0) == 0xA0) n -= 3;
  return s.substr(0, n);
}

std::string annMember(int kind, const std::string& name, const std::string& sig, int idx) {
  switch (kind) {
    case 1: return name + sig;
    case 2: return name + ":" + sig;
    case 3: return name + sig + "#" + std::to_string(idx);
    default: return "";
  }
}

bool armable(int modifiers) { return !(modifiers & ACC_UNARMABLE); }

bool returnMatches(const std::string& jniSig, const std::string& want) {
  auto p = jniSig.rfind(')');
  return p != std::string::npos && jniSig.compare(p + 1, std::string::npos, want) == 0;
}

bool methodMatches(int mode, const std::string& name, const std::string& sig, const std::string& q) {
  return mode == MODE_RETURNS ? returnMatches(sig, q) : mode == MODE_ALL ? true : mode == MODE_DECLARES && name == q;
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

// Métodos armables de k que casan con `query` según el modo (methodMatches), con su descriptor JNI completo. Los nativos que casan
// no se arman (hooks.cpp): se cuentan en *nativeSkipped.
void methodsMatching(jvmtiEnv* ti, jclass k, int mode, const std::string& query, std::vector<std::pair<std::string, std::string>>& out,
                     int* nativeSkipped) {
  jint mn = 0;
  jmethodID* ms = nullptr;
  if (ti->GetClassMethods(k, &mn, &ms) != JVMTI_ERROR_NONE || !ms) return;
  for (jint i = 0; i < mn; i++) {
    jint mods = 0;
    if (ti->GetMethodModifiers(ms[i], &mods) != JVMTI_ERROR_NONE) continue;
    bool arm = armable(mods);
    if (!arm && !(nativeSkipped && (mods & ACC_NATIVE))) continue;
    char* nm = nullptr;
    char* sg = nullptr;
    if (ti->GetMethodName(ms[i], &nm, &sg, nullptr) == JVMTI_ERROR_NONE && nm && sg && methodMatches(mode, nm, sg, query)) {
      if (arm) out.emplace_back(nm, sg);
      else (*nativeSkipped)++;
    }
    if (nm) ti->Deallocate(reinterpret_cast<unsigned char*>(nm));
    if (sg) ti->Deallocate(reinterpret_cast<unsigned char*>(sg));
  }
  ti->Deallocate(reinterpret_cast<unsigned char*>(ms));
}

// La clase/interfaz por nombre con puntos sobre las cargadas: ver pickClassByName. Devuelve una de las clases de ks.
jclass resolveByName(jvmtiEnv* ti, JNIEnv* jni, jobject app, jclass* ks, jint n, const std::string& dotted, bool onlyIface, bool& ambiguous) {
  std::string want = "L";
  for (char ch : dotted) want += (ch == '.' ? '/' : ch);
  want += ';';
  std::string suffix = "/" + dotted.substr(dotted.find_last_of('.') + 1) + ";";
  std::vector<ClassCand> cs;
  std::vector<jint> idx;  // posición en ks de cada candidata: loader y modificadores solo se piden para las que casan por firma
  for (jint i = 0; i < n; i++) {
    std::string sig = sigOf(ti, ks[i]);
    if (sig != want && (sig.size() < suffix.size() || sig.compare(sig.size() - suffix.size(), suffix.size(), suffix) != 0)) continue;
    jint mods = 0;
    if (onlyIface) ti->GetClassModifiers(ks[i], &mods);
    bool inApp = false;
    if (app) {
      jobject ld = nullptr;
      ti->GetClassLoader(ks[i], &ld);
      inApp = ld && jni->IsSameObject(ld, app);
      if (ld) jni->DeleteLocalRef(ld);
    }
    cs.push_back({std::move(sig), mods, inApp});
    idx.push_back(i);
  }
  int k = pickClassByName(cs, dotted, onlyIface, ambiguous);
  return k < 0 ? nullptr : ks[idx[static_cast<size_t>(k)]];
}

// ---- Anotaciones por reflexión JNI (MODE_ANNOTATED) ----
constexpr size_t kAnnPerClass = 200;         // tope por clase (el exceso se marca con una entrada kind 4, no se descarta en silencio)
constexpr size_t kAnnHitMax = 12 * 1024;     // un hit entero (clase + metodos + anotaciones) nunca pasa de aqui; la pagina de 16 KB + metadatos y note < 24 KB
constexpr size_t kAnnClassBytes = 6 * 1024;  // JSON máximo de las anotaciones de UNA clase: con el resto cabe en la página de 24 KB
constexpr auto kAnnPageBudget = std::chrono::seconds(15);

struct AnnJni {
  jvmtiEnv* ti = nullptr;
  JNIEnv* jni = nullptr;
  jmethodID objToString = nullptr, clsGetAnns = nullptr, clsGetMethods = nullptr, clsGetFields = nullptr, mGetAnns = nullptr,
            mGetParamAnns = nullptr, fGetAnns = nullptr;
  int errors = 0;
  bool ok = false;
  std::chrono::steady_clock::time_point deadline;  // plazo de la página: se mira entre clases y dentro de cada una
  bool timedOut = false;
  size_t annBytes = 0, omitted = 0;  // de la clase en curso
  bool expired() {
    if (!timedOut && std::chrono::steady_clock::now() > deadline) timedOut = true;
    return timedOut;
  }
};

bool jniFail(AnnJni& c) {  // true (y limpia) si la última llamada JNI dejó una excepción
  if (!c.jni->ExceptionCheck()) return false;
  c.jni->ExceptionClear();
  c.errors++;
  return true;
}

AnnJni annJniInit(jvmtiEnv* ti, JNIEnv* jni) {
  AnnJni c;
  c.ti = ti;
  c.jni = jni;
  jclass obj = jni->FindClass("java/lang/Object"), cls = jni->FindClass("java/lang/Class"), mth = jni->FindClass("java/lang/reflect/Method"),
         fld = jni->FindClass("java/lang/reflect/Field");
  if (!obj || !cls || !mth || !fld) { jniFail(c); return c; }
  const char* A = "()[Ljava/lang/annotation/Annotation;";
  c.objToString = jni->GetMethodID(obj, "toString", "()Ljava/lang/String;");
  c.clsGetAnns = jni->GetMethodID(cls, "getDeclaredAnnotations", A);
  c.clsGetMethods = jni->GetMethodID(cls, "getDeclaredMethods", "()[Ljava/lang/reflect/Method;");
  c.clsGetFields = jni->GetMethodID(cls, "getDeclaredFields", "()[Ljava/lang/reflect/Field;");
  c.mGetAnns = jni->GetMethodID(mth, "getDeclaredAnnotations", A);
  c.mGetParamAnns = jni->GetMethodID(mth, "getParameterAnnotations", "()[[Ljava/lang/annotation/Annotation;");
  c.fGetAnns = jni->GetMethodID(fld, "getDeclaredAnnotations", A);
  c.ok = c.objToString && c.clsGetAnns && c.clsGetMethods && c.clsGetFields && c.mGetAnns && c.mGetParamAnns && c.fGetAnns && !jniFail(c);
  jni->DeleteLocalRef(obj); jni->DeleteLocalRef(cls); jni->DeleteLocalRef(mth); jni->DeleteLocalRef(fld);
  return c;
}

// Recorre un Annotation[]: toString de cada una; las que casan con filter se añaden a out. Devuelve true si alguna casó.
bool annScan(AnnJni& c, jobjectArray arr, int kind, const std::string& member, const std::string& filter, std::vector<AnnHit>& out) {
  bool any = false;
  jsize n = arr ? c.jni->GetArrayLength(arr) : 0;
  for (jsize i = 0; i < n && !c.expired(); i++) {
    jobject a = c.jni->GetObjectArrayElement(arr, i);
    if (!a) continue;
    auto js = static_cast<jstring>(c.jni->CallObjectMethod(a, c.objToString));
    if (!jniFail(c) && js) {
      const char* u = c.jni->GetStringUTFChars(js, nullptr);
      if (u) {
        std::string t = u;
        c.jni->ReleaseStringUTFChars(js, u);
        if (annMatches(t, filter)) {
          any = true;
          AnnHit h{static_cast<uint8_t>(kind), member, clipText(t)};
          if (out.size() < kAnnPerClass && c.annBytes + insp::annBytes(h) <= kAnnClassBytes) {
            c.annBytes += insp::annBytes(h);
            out.push_back(std::move(h));
          } else {
            c.omitted++;
          }
        }
      }
    }
    if (js) c.jni->DeleteLocalRef(js);
    c.jni->DeleteLocalRef(a);
  }
  return any;
}

// Anotaciones de k (clase, métodos, campos, parámetros) que casan con filter; `methods` recibe los métodos con anotación propia
// o de parámetro que casó (name, descriptor), sin filtrar por armable (los de interfaz Retrofit son abstractos: se listan igual).
void annotatedOf(AnnJni& c, jclass k, const std::string& filter, std::vector<AnnHit>& anns, std::vector<std::pair<std::string, std::string>>& methods) {
  JNIEnv* jni = c.jni;
  c.annBytes = 0;
  c.omitted = 0;
  auto get = [&](jobject o, jmethodID m) { auto r = static_cast<jobjectArray>(jni->CallObjectMethod(o, m)); return jniFail(c) ? nullptr : r; };
  if (jobjectArray a = get(k, c.clsGetAnns)) { annScan(c, a, 0, "", filter, anns); jni->DeleteLocalRef(a); }
  if (jobjectArray ms = get(k, c.clsGetMethods)) {
    jsize n = jni->GetArrayLength(ms);
    for (jsize i = 0; i < n && !c.expired(); i++) {
      jobject m = jni->GetObjectArrayElement(ms, i);
      jmethodID id = m ? jni->FromReflectedMethod(m) : nullptr;
      char* nm = nullptr;
      char* sg = nullptr;
      if (id && c.ti->GetMethodName(id, &nm, &sg, nullptr) == JVMTI_ERROR_NONE && nm && sg) {
        bool hit = false;
        if (jobjectArray a = get(m, c.mGetAnns)) { hit = annScan(c, a, 1, annMember(1, nm, sg, 0), filter, anns); jni->DeleteLocalRef(a); }
        if (jobjectArray pp = get(m, c.mGetParamAnns)) {
          jsize pn = jni->GetArrayLength(pp);
          for (jsize p = 0; p < pn && !c.expired(); p++) {
            auto pa = static_cast<jobjectArray>(jni->GetObjectArrayElement(pp, p));
            if (pa) { hit = annScan(c, pa, 3, annMember(3, nm, sg, p), filter, anns) || hit; jni->DeleteLocalRef(pa); }
          }
          jni->DeleteLocalRef(pp);
        }
        if (hit) methods.emplace_back(nm, sg);
      }
      if (nm) c.ti->Deallocate(reinterpret_cast<unsigned char*>(nm));
      if (sg) c.ti->Deallocate(reinterpret_cast<unsigned char*>(sg));
      if (m) jni->DeleteLocalRef(m);
    }
    jni->DeleteLocalRef(ms);
  }
  if (jobjectArray fs = get(k, c.clsGetFields)) {
    jsize n = jni->GetArrayLength(fs);
    for (jsize i = 0; i < n && !c.expired(); i++) {
      jobject f = jni->GetObjectArrayElement(fs, i);
      jfieldID id = f ? jni->FromReflectedField(f) : nullptr;
      char* nm = nullptr;
      char* sg = nullptr;
      if (id && c.ti->GetFieldName(k, id, &nm, &sg, nullptr) == JVMTI_ERROR_NONE && nm && sg)
        if (jobjectArray a = get(f, c.fGetAnns)) { annScan(c, a, 2, annMember(2, nm, sg, 0), filter, anns); jni->DeleteLocalRef(a); }
      if (nm) c.ti->Deallocate(reinterpret_cast<unsigned char*>(nm));
      if (sg) c.ti->Deallocate(reinterpret_cast<unsigned char*>(sg));
      if (f) jni->DeleteLocalRef(f);
    }
    jni->DeleteLocalRef(fs);
  }
  if (c.omitted)  // el tope de la clase se nota: kind 4 "omitted" con el conteo
    anns.push_back({4, "", std::to_string(c.omitted) + " anotaciones mas omitidas (tope por clase de " + std::to_string(kAnnPerClass) + " entradas o " + std::to_string(kAnnClassBytes) + " B)"});
}

}  // namespace

int pickClassByName(const std::vector<ClassCand>& cs, const std::string& dotted, bool onlyIface, bool& ambiguous) {
  ambiguous = false;
  std::string want = "L";
  for (char ch : dotted) want += (ch == '.' ? '/' : ch);
  want += ';';
  int exact = -1;
  for (size_t i = 0; i < cs.size(); i++)
    if (cs[i].sig == want && !(onlyIface && !(cs[i].mods & 0x0200)) && (exact < 0 || (cs[i].inApp && !cs[static_cast<size_t>(exact)].inApp))) exact = static_cast<int>(i);
  if (exact >= 0) return exact;
  std::string suffix = "/" + dotted.substr(dotted.find_last_of('.') + 1) + ";";
  std::vector<size_t> cand;
  bool anyApp = false;
  for (size_t i = 0; i < cs.size(); i++) {
    const std::string& s = cs[i].sig;
    if (s.size() < suffix.size() || s.compare(s.size() - suffix.size(), suffix.size(), suffix) != 0) continue;
    if (onlyIface && !(cs[i].mods & 0x0200)) continue;  // ACC_INTERFACE
    cand.push_back(i);
    anyApp = anyApp || cs[i].inApp;
  }
  int pick = -1;
  for (size_t i : cand) {
    if (anyApp && !cs[i].inApp) continue;
    if (pick < 0) pick = static_cast<int>(i);
    else if (!onlyIface && cs[i].sig != cs[static_cast<size_t>(pick)].sig) { ambiguous = true; return -1; }
  }
  return pick;
}

void enumClasses(jvmtiEnv* ti, JNIEnv* jni, const ClassSpec& spec, std::vector<ClassHit>& out, int& total, int& scannedTo,
                 bool& truncated, std::string* err, int* nativeSkipped) {
  const bool byMethod = spec.mode == MODE_RETURNS || spec.mode == MODE_DECLARES;
  const bool all = spec.mode == MODE_ALL;  // modo 5: toda clase inApp, con sus métodos; sin nombre que resolver
  const bool byName = spec.mode == MODE_NAME;  // modo 6: subcadena del nombre, VM-wide; sin nombre que resolver ni inApp
  const std::string own = byName ? ownPackage() : std::string();
  const bool explicitLib = byName && libPrefixed(spec.name);
  total = 0;
  scannedTo = spec.from;
  truncated = false;
  jint n = 0;
  jclass* ks = nullptr;
  if (ti->GetLoadedClasses(&n, &ks) != JVMTI_ERROR_NONE || !ks) return;

  const bool annotated = spec.mode == MODE_ANNOTATED;
  jobject app = spec.inApp || (!byMethod && !byName) ? appLoader(ti, jni, all) : nullptr;  // byName no usa appLoader (que hace OTRO barrido completo de 30k): sin él salvo inApp
  jobject ifaceG = nullptr;
  AnnJni aj;
  if (annotated) aj = annJniInit(ti, jni);
  if (annotated && !aj.ok && err) *err = "no se pudo preparar la reflexion de anotaciones en esta app";
  if (!byMethod && !annotated && !all && !byName) {
    bool ambiguous = false;
    jclass local = resolveByName(ti, jni, app, ks, n, spec.name, spec.mode == MODE_IMPLEMENTS, ambiguous);
    if (ambiguous && err) *err = "ambiguo: varias clases cargadas se llaman " + spec.name.substr(spec.name.find_last_of('.') + 1) + "; usa el nombre completo";
    if (local) ifaceG = jni->NewGlobalRef(local);
  }
  auto iface = reinterpret_cast<jclass>(ifaceG);

  size_t bytes = 0;
  int worked = 0;  // clases con reflexion completada en esta pagina: la primera clase que agota el plazo no puede reintentarse sin fin
  aj.deadline = std::chrono::steady_clock::now() + kAnnPageBudget;
  jint i = spec.from;
  for (; i < n && !(annotated && !aj.ok); i++) {
    jclass k = ks[i];
    if (annotated && aj.expired()) {  // tope por pagina: se reanuda en i
      scannedTo = timeoutCursor(truncated, scannedTo, i);
      truncated = true;
      break;
    }
    bool partialClass = false;
    bool confirmed = !annotated;  // solo en modo anotado puede haber un hit que no sea coincidencia (escaneo incompleto)

    bool skip = false;
    if (spec.inApp) {
      jobject ld = nullptr;
      ti->GetClassLoader(k, &ld);
      skip = !(ld && app && jni->IsSameObject(ld, app));
      if (ld) jni->DeleteLocalRef(ld);
    }

    std::vector<std::pair<std::string, std::string>> methods;
    std::vector<AnnHit> anns;
    bool keep = false;
    if (!skip) {
      if (annotated) {
        const int errBefore = aj.errors;
        if (jni->PushLocalFrame(512) != 0) {  // sin marco no se hace reflexion (CheckJNI aborta); la excepcion pendiente se limpia
          jni->ExceptionClear();
          aj.errors++;
        } else {
          annotatedOf(aj, k, spec.name, anns, methods);
          jni->PopLocalFrame(nullptr);
        }
        if (aj.timedOut) {
          if (worked > 0) {  // ya hubo avance en la pagina: esta clase se reintenta entera en la siguiente (cursor en ella)
            scannedTo = timeoutCursor(truncated, scannedTo, i);
            truncated = true;
            break;
          }
          // La clase sola agota el plazo: reintentarla no avanzaria nunca. Se entrega incompleta, marcada, y el cursor la pasa de largo.
          confirmed = !anns.empty();  // coincidencias YA confirmadas antes de agotar el plazo (el marcador no cuenta como una)
          anns.push_back({5, "", "plazo de 15 s agotado: escaneo de esta clase incompleto (puede haber mas anotaciones, o ninguna)"});
          partialClass = true;
        } else {
          confirmed = !anns.empty();
        }
        worked++;
        const int reflectErrors = aj.errors - errBefore;
        if (reflectErrors > 0) anns.push_back(reflectErrorMarker(reflectErrors));  // distinto de una coincidencia: no cuenta en total
        keep = annKeep(confirmed, partialClass, reflectErrors);
      } else if (all) {
        methodsMatching(ti, k, MODE_ALL, "", methods, nullptr);  // todos los métodos armables de la clase
        keep = true;  // toda clase inApp entra, con o sin métodos
      } else if (byName) {
        std::string s = sigOf(ti, k);  // barrido por firma (VM-wide, ve loaders hijos); sin métodos: base por la rama no anotada
        // excluye prefijos de librerías grandes (androidx, google, kotlin, alibaba…) para recortar el ruido; nunca la propia app,
        // ni cuando la consulta misma pide uno de esos prefijos (nameContains "org.telegram" = lo quiere explícitamente)
        keep = nameMatches(s, spec.name) && (explicitLib || !libExcluded(s, own));
      } else if (!byMethod)
        keep = iface && !jni->IsSameObject(k, iface) && jni->IsAssignableFrom(k, iface);
      else {
        methodsMatching(ti, k, spec.mode, spec.retSig, methods, spec.mode == MODE_DECLARES ? nativeSkipped : nullptr);
        keep = !methods.empty();
      }
    }
    if (keep) {
      if (confirmed) total++;  // un hit solo de diagnostico (kind 5 sin anotaciones confirmadas) no es una coincidencia
      if (annotated || all) {  // pagina = prefijo contiguo (modo 5 incluido: methods trae todos los de la clase y un hit grande se recorta): en cuanto una coincidencia no cabe, se para (sin contar mas ni coger otra mas chica)
        ClassHit h;
        h.sig = sigOf(ti, k);
        jclass sup = jni->GetSuperclass(k);
        if (sup) {
          h.super = sigOf(ti, sup);
          jni->DeleteLocalRef(sup);
        }
        h.interfaces = ifacesOf(ti, jni, k);
        h.methods = std::move(methods);
        h.anns = std::move(anns);
        clipHit(h, kAnnHitMax);
        if (static_cast<int>(out.size()) >= spec.limit || !admitAnnotated(bytes, hitBytes(h), out.empty(), kClassesByteBudget)) {
          scannedTo = i;
          truncated = true;
          break;
        }
        bytes += hitBytes(h);
        out.push_back(std::move(h));
        if (partialClass) {  // plazo agotado: la pagina termina tras esta clase y el cursor sigue en la siguiente
          scannedTo = i + 1;
          truncated = true;
          jni->DeleteLocalRef(k);
          i++;
          break;
        }
      } else if (static_cast<int>(out.size()) < spec.limit && bytes < kClassesByteBudget) {
        ClassHit h;
        h.sig = sigOf(ti, k);
        jclass sup = jni->GetSuperclass(k);
        if (sup) {
          h.super = sigOf(ti, sup);
          jni->DeleteLocalRef(sup);
        }
        h.interfaces = ifacesOf(ti, jni, k);
        h.methods = std::move(methods);
        h.anns = std::move(anns);
        bytes += hitBytes(h);
        out.push_back(std::move(h));
      } else {
        if (!truncated) scannedTo = i;  // reanudar aquí: la primera coincidencia que no cupo (--from scannedTo)
        truncated = true;
      }
    }
    jni->DeleteLocalRef(k);
  }
  for (jint j = i; j < n; j++) jni->DeleteLocalRef(ks[j]);  // salida temprana (tope de tiempo o reflexion no disponible)
  if (!truncated) scannedTo = n;  // se escaneó todo: no hay más páginas

  if (ifaceG) jni->DeleteGlobalRef(ifaceG);
  if (app) jni->DeleteLocalRef(app);
  ti->Deallocate(reinterpret_cast<unsigned char*>(ks));
}

void classesEnum(jvmtiEnv* ti, JNIEnv* jni, const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  if (c.classSig.empty() && c.mode != MODE_ALL) {  // el modo 5 (todas) no lleva nombre
    rep.status(6, 0, 0, "falta la interfaz (modo 0), el tipo de retorno JNI (modo 1), la clase (modo 2) o el nombre del metodo (modo 3)");
    return;
  }
  ClassSpec spec;
  spec.mode = c.mode;
  spec.inApp = c.all != 0 || c.mode == MODE_ALL;  // el modo 5 fuerza inApp (sin acotar, volcaría todo el framework)
  spec.from = static_cast<int>(std::min<uint32_t>(c.from, 0x7fffffff));
  spec.limit = std::clamp<int>(c.max ? static_cast<int>(c.max) : 200, 1, 500);
  if (spec.mode == MODE_ANNOTATED && !spec.inApp) {
    rep.status(6, 0, 0, "el modo anotado exige inApp: recorre las clases del loader de la app");
    return;
  }
  if (spec.mode != MODE_RETURNS && spec.mode != MODE_DECLARES)
    spec.name = c.classSig;
  else
    spec.retSig = c.classSig;

  std::vector<ClassHit> hits;
  int total = 0, scannedTo = 0;
  bool truncated = false;
  std::string err;
  int nativeSkipped = 0;
  enumClasses(ti, jni, spec, hits, total, scannedTo, truncated, &err, &nativeSkipped);
  if (!err.empty()) {
    rep.status(6, 0, 0, err);
    return;
  }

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
  if (spec.mode == MODE_DECLARES) w.u32(static_cast<uint32_t>(nativeSkipped));  // cola opcional (solo modo 3): nativos no armables
  if (spec.mode == MODE_ANNOTATED || spec.mode == MODE_ALL) {  // cola: u16 nAnn, (u16 hit, u8 kind, str member, str text) x nAnn; un decoder viejo la ignora
    uint32_t nAnn = 0;
    for (const ClassHit& h : hits) nAnn += static_cast<uint32_t>(h.anns.size());
    uint32_t left = std::min<uint32_t>(nAnn, 0xFFFF);
    w.u16(static_cast<uint16_t>(left));
    for (size_t hi = 0; hi < hits.size(); hi++)
      for (const AnnHit& a : hits[hi].anns) {
        if (!left) break;
        left--;
        w.u16(static_cast<uint16_t>(hi));
        w.u8(a.kind);
        w.str(a.member);
        w.str(a.text);
      }
  }
  w.end();
  rep.final(f);
}

}  // namespace insp
