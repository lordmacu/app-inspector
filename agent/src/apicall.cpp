#include "apicall.h"

#include <time.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <functional>
#include <mutex>
#include <string>
#include <vector>

#include "alloc.h"
#include "apimethods.h"
#include "argcheck.h"
#include "callslot.h"
#include "emitter.h"
#include "handles.h"
#include "ivwire.h"
#include "mainrun.h"
#include "sig.h"
#include "wire.h"
#include "util.h"

namespace insp {

// Guardia de reentrada del hilo actual (definida en agent.cpp): apaga traza y ganchos mientras corre la llamada.
void apiBusyBegin();
void apiBusyEnd();
// Mientras corre el metodo pedido: las escrituras de estado (campos vigilados, ganchos `state`) si se emiten.
void apiInCallBegin(bool observe, uint32_t reqId);
void apiInCallEnd();

namespace {

constexpr uint64_t kDefaultTimeoutMs = 20000;  // timeoutMs 0 = el del agente
constexpr size_t kStrCap = 16384;              // tope de un String devuelto / mensaje (CALL_RESULT <= 64 KiB)



std::string classSigOf(jvmtiEnv* ti, jclass k) {
  char* s = nullptr;
  if (!k || ti->GetClassSignature(k, &s, nullptr) != JVMTI_ERROR_NONE || !s) return {};
  std::string r(s);
  dealloc(ti, s);
  return r;
}

std::string cut(std::string s, size_t max) { if (s.size() > max) s.resize(max); return s; }

std::string readJString(JNIEnv* jni, jstring s) {
  if (!s) return {};
  const char* c = jni->GetStringUTFChars(s, nullptr);
  if (!c) { jni->ExceptionClear(); return {}; }
  std::string r(c);
  jni->ReleaseStringUTFChars(s, c);
  return r;
}

// UTF-8 (nuestros bytes) -> UTF-16 y NewString (NUNCA NewStringUTF: un emoji o un NUL abortaria con CheckJNI).
jstring newString(JNIEnv* jni, const std::string& s) {
  std::vector<jchar> u;
  u.reserve(s.size());
  for (size_t i = 0; i < s.size();) {
    uint8_t c = (uint8_t)s[i];
    uint32_t cp;
    size_t k = c < 0x80 ? 0 : c < 0xE0 ? 1 : c < 0xF0 ? 2 : 3;
    if (i + k >= s.size() && k) { cp = 0xFFFD; i = s.size(); }  // truncado: no deberia pasar (validado)
    else {
      cp = k == 0 ? c : k == 1 ? c & 0x1F : k == 2 ? c & 0x0F : c & 0x07;
      for (size_t j = 1; j <= k; j++) cp = (cp << 6) | ((uint8_t)s[i + j] & 0x3F);
      i += k + 1;
    }
    if (cp <= 0xFFFF) u.push_back((jchar)cp);
    else { cp -= 0x10000; u.push_back((jchar)(0xD800 | (cp >> 10))); u.push_back((jchar)(0xDC00 | (cp & 0x3FF))); }
  }
  return jni->NewString(u.data(), (jsize)u.size());
}

// Descriptores de cada parametro de una firma "(...)R".
std::vector<std::string> paramDescriptors(const std::string& sig) {
  std::vector<std::string> out;
  size_t i = sig.find('(');
  if (i == std::string::npos) return out;
  i++;
  while (i < sig.size() && sig[i] != ')') {
    size_t s = i;
    while (i < sig.size() && sig[i] == '[') i++;
    if (i < sig.size() && sig[i] == 'L') { while (i < sig.size() && sig[i] != ';') i++; if (i < sig.size()) i++; }
    else if (i < sig.size()) i++;
    out.push_back(sig.substr(s, i - s));
  }
  return out;
}

// valueOf de la clase boxed con el primitivo adentro. nullptr si falla.
jobject boxValue(JNIEnv* jni, const IValue& v) {
  if (!v.boxed || v.boxSig.size() < 3) return nullptr;
  jclass bc = jni->FindClass(v.boxSig.substr(1, v.boxSig.size() - 2).c_str());
  if (!bc) { jni->ExceptionClear(); return nullptr; }
  const IValue& in = *v.boxed;
  jobject r = nullptr;
  auto vo = [&](const char* d, auto arg) {
    jmethodID m = jni->GetStaticMethodID(bc, "valueOf", d);
    return m ? jni->CallStaticObjectMethod(bc, m, arg) : nullptr;
  };
  switch (in.kind) {
    case IV_INT: r = vo("(I)Ljava/lang/Integer;", (jint)in.i); break;
    case IV_LONG: r = vo("(J)Ljava/lang/Long;", (jlong)in.i); break;
    case IV_FLOAT: r = vo("(F)Ljava/lang/Float;", (jfloat)in.d); break;
    case IV_DOUBLE: r = vo("(D)Ljava/lang/Double;", (jdouble)in.d); break;
    case IV_BOOL: r = vo("(Z)Ljava/lang/Boolean;", (jboolean)(in.i ? 1 : 0)); break;
    case IV_CHAR: r = vo("(C)Ljava/lang/Character;", (jchar)in.i); break;
    case IV_BYTE: r = vo("(B)Ljava/lang/Byte;", (jbyte)in.i); break;
    case IV_SHORT: r = vo("(S)Ljava/lang/Short;", (jshort)in.i); break;
    default: break;
  }
  jni->DeleteLocalRef(bc);
  if (jni->ExceptionCheck()) { jni->ExceptionClear(); return nullptr; }
  return r;
}

// Metodo por nombre+firma en k y sus superclases, con la estaticidad pedida. wrongStatic = existe pero del otro tipo.
jmethodID findMethod(jvmtiEnv* ti, JNIEnv* jni, jclass k, const std::string& name, const std::string& sig,
                     bool wantStatic, bool& wrongStatic) {
  wrongStatic = false;
  for (jclass c = k; c;) {
    jint n = 0;
    jmethodID* ms = nullptr;
    jmethodID hit = nullptr;
    bool wrong = false;
    if (ti->GetClassMethods(c, &n, &ms) == JVMTI_ERROR_NONE && ms) {
      for (jint i = 0; i < n && !hit && !wrong; i++) {
        char *nm = nullptr, *sg = nullptr;
        jint mods = 0;
        if (ti->GetMethodName(ms[i], &nm, &sg, nullptr) == JVMTI_ERROR_NONE && nm && sg && name == nm && sig == sg &&
            ti->GetMethodModifiers(ms[i], &mods) == JVMTI_ERROR_NONE) {
          if (((mods & 0x0008) != 0) == wantStatic) hit = ms[i];
          else wrong = true;
        }
        dealloc(ti, nm);
        dealloc(ti, sg);
      }
      dealloc(ti, ms);
    }
    jclass sup = jni->GetSuperclass(c);
    if (c != k) jni->DeleteLocalRef(c);
    if (hit) { if (sup) jni->DeleteLocalRef(sup); return hit; }
    if (wrong) { wrongStatic = true; if (sup) jni->DeleteLocalRef(sup); return nullptr; }
    c = sup;
  }
  return nullptr;
}

bool buildArg(jvmtiEnv* ti, JNIEnv* jni, const std::string& desc, JType t, const IValue& v, jvalue& out,
              uint8_t& es, std::string& em) {
  switch (t) {
    case JType::Int: out.i = (jint)v.i; return true;
    case JType::Long: out.j = (jlong)v.i; return true;
    case JType::Short: out.s = (jshort)v.i; return true;
    case JType::Byte: out.b = (jbyte)v.i; return true;
    case JType::Char: out.c = (jchar)v.i; return true;
    case JType::Bool: out.z = v.i ? JNI_TRUE : JNI_FALSE; return true;
    case JType::Float: out.f = (jfloat)v.d; return true;
    case JType::Double: out.d = (jdouble)v.d; return true;
    default: break;  // Object / Array
  }
  jobject obj = nullptr;
  if (v.kind >= IV_BYTES && v.kind <= IV_STRINGS) {  // arreglo literal: el parámetro tiene que ser exactamente ese tipo de arreglo
    static const char* kWant[] = {"[B", "[I", "[J", "[Ljava/lang/String;"};
    static const char* kName[] = {"byte[]", "int[]", "long[]", "String[]"};
    const int ix = v.kind - IV_BYTES;
    if (desc != kWant[ix]) { es = 6; em = std::string("un argumento es ") + kName[ix] + " y el parámetro es " + (desc.empty() ? "?" : desc); return false; }
    if (v.kind == IV_BYTES) {
      jbyteArray a = jni->NewByteArray((jsize)v.bytes.size());
      if (a && !v.bytes.empty()) jni->SetByteArrayRegion(a, 0, (jsize)v.bytes.size(), reinterpret_cast<const jbyte*>(v.bytes.data()));
      obj = a;
    } else if (v.kind == IV_INTS) {
      std::vector<jint> t(v.nums.begin(), v.nums.end());
      jintArray a = jni->NewIntArray((jsize)t.size());
      if (a && !t.empty()) jni->SetIntArrayRegion(a, 0, (jsize)t.size(), t.data());
      obj = a;
    } else if (v.kind == IV_LONGS) {
      std::vector<jlong> t(v.nums.begin(), v.nums.end());
      jlongArray a = jni->NewLongArray((jsize)t.size());
      if (a && !t.empty()) jni->SetLongArrayRegion(a, 0, (jsize)t.size(), t.data());
      obj = a;
    } else {
      jclass sc = jni->FindClass("java/lang/String");
      jobjectArray a = sc ? jni->NewObjectArray((jsize)v.strs.size(), sc, nullptr) : nullptr;
      for (size_t i = 0; a && i < v.strs.size(); i++) {
        jstring js = newString(jni, v.strs[i]);
        if (!js) { a = nullptr; break; }
        jni->SetObjectArrayElement(a, (jsize)i, js);
        jni->DeleteLocalRef(js);
      }
      if (sc) jni->DeleteLocalRef(sc);
      obj = a;
    }
    if (jni->ExceptionCheck()) { jni->ExceptionClear(); obj = nullptr; }
    if (!obj) { es = 6; em = "no se pudo construir el arreglo del argumento"; return false; }
    out.l = obj;
    return true;
  }
  if (v.kind == IV_STRING) obj = newString(jni, v.s);
  else if (v.kind == IV_HANDLE) {
    if (!v.handle) { es = 8; em = "un argumento (handle) es 0"; return false; }  // 0 no es un objeto válido
    obj = objectForTag(ti, jni, (jlong)v.handle);
    if (!obj) { es = 8; em = "un argumento (handle) ya no existe"; return false; }
  } else if (v.kind == IV_BOXED) {
    obj = boxValue(jni, v); if (!obj) { es = 6; em = "no se pudo construir el argumento boxed"; return false; }
  }  // IV_NULL -> obj = nullptr
  if (obj) {  // el tipo real contra el parámetro (si no se verifica, un argumento del tipo equivocado abortaría CheckJNI)
    // pickLoadedClass ve los classloaders hijos (plugins, dex dinámico), a diferencia de FindClass; si no resuelve, fallar cerrado.
    PickKind pk;
    jclass pc = pickLoadedClass(ti, jni, desc, pk);
    if (!pc) { es = 8; em = "no se pudo resolver el tipo del parámetro " + desc; return false; }
    bool ok = jni->IsInstanceOf(obj, pc);
    jni->DeleteLocalRef(pc);
    if (!ok) { es = 8; em = "un argumento no es del tipo del parámetro"; return false; }
  }
  out.l = obj;
  return true;
}

bool readException(jvmtiEnv* ti, JNIEnv* jni, std::string& cls, std::string& msg) {
  if (!jni->ExceptionCheck()) return false;
  jthrowable e = jni->ExceptionOccurred();
  jni->ExceptionClear();
  if (!e) return false;
  if (jclass k = jni->GetObjectClass(e)) {
    char* sig = nullptr;
    if (ti->GetClassSignature(k, &sig, nullptr) == JVMTI_ERROR_NONE && sig) cls = sig;
    dealloc(ti, sig);
    jni->DeleteLocalRef(k);
  }
  jclass th = jni->FindClass("java/lang/Throwable");
  jfieldID f = th ? jni->GetFieldID(th, "detailMessage", "Ljava/lang/String;") : nullptr;
  jobject jm = f ? jni->GetObjectField(e, f) : nullptr;
  if (jni->ExceptionCheck()) jni->ExceptionClear();
  if (jm) { msg = readJString(jni, (jstring)jm); jni->DeleteLocalRef(jm); }
  if (th) jni->DeleteLocalRef(th);
  jni->DeleteLocalRef(e);
  return true;
}

struct CallOut {
  uint8_t status = 0;
  std::vector<uint8_t> frame;  // CALL_RESULT completo si hay que responder
  std::string detail;          // para IV_EVENT 7
  uint64_t durNs = 0;
};

std::string argsRepr(const ApiCmd& c) {
  std::string s = "[";
  for (size_t i = 0; i < c.args.size(); i++) {
    if (i) s += ", ";
    const IValue& v = c.args[i];
    switch (v.kind) {
      case IV_STRING: s += "\"" + v.s + "\""; break;
      case IV_NULL: s += "null"; break;
      case IV_HANDLE: s += "@" + std::to_string(v.handle); break;
      case IV_FLOAT: case IV_DOUBLE: s += std::to_string(v.d); break;
      case IV_BOXED: s += v.boxSig; break;
      case IV_BYTES: s += "byte[" + std::to_string(v.bytes.size()) + "]"; break;
      case IV_INTS: s += "int[" + std::to_string(v.nums.size()) + "]"; break;
      case IV_LONGS: s += "long[" + std::to_string(v.nums.size()) + "]"; break;
      case IV_STRINGS: s += "String[" + std::to_string(v.strs.size()) + "]"; break;
      default: s += std::to_string(v.i); break;
    }
  }
  return s + "]";
}

std::string callBase(const ApiCmd& c) { return c.classSig + "." + c.method + c.sig + " " + argsRepr(c); }

// Ejecuta la llamada (en el hilo que sea) y arma el CALL_RESULT completo en out.frame.
void invoke(jvmtiEnv* ti, JNIEnv* jni, const ApiCmd& c, CallOut& out) {
  uint64_t t0 = monoNs();
  std::string base = callBase(c);
  auto voidVal = [](WireWriter& w) { w.valueVoid(); };
  auto done = [&](uint8_t status, uint64_t handle, const std::function<void(WireWriter&)>& val, const std::string& ec,
                  const std::string& em) {
    out.status = status;
    out.durNs = monoNs() - t0;
    out.frame.clear();
    WireWriter w(out.frame);
    writeCallResultHead(w, c.reqId, status, out.durNs, handle);
    val(w);
    w.str(cut(ec, kStrCap));
    w.str(cut(em, kStrCap));
    w.end();
  };
  auto err = [&](uint8_t s, const std::string& ec, const std::string& em) {
    done(s, 0, voidVal, ec, em);
    out.detail = base + (ec.empty() ? " → status " + std::to_string(s) : " → excepción " + ec);
  };

  if (jni->PushLocalFrame(64) != JNI_OK) { jni->ExceptionClear(); err(6, "", "sin memoria para referencias locales"); return; }
  struct Pop { JNIEnv* j; ~Pop() { j->PopLocalFrame(nullptr); } } pop{jni};

  PickKind kind;
  jclass k = pickLoadedClass(ti, jni, c.classSig, kind);
  if (!k) { err(kind == PickKind::Ambiguous ? ST_AMBIGUOUS : 3, "", ""); return; }

  // Handle de un objeto recien construido (construct / onNew con retorno no-objeto) + pin opcional; responde done().
  auto doneObj = [&](jobject o, const std::string& what) {
    jclass rc = jni->GetObjectClass(o);
    std::string sig = classSigOf(ti, rc);
    jint hash = 0;
    ti->GetObjectHashCode(o, &hash);
    if (rc) jni->DeleteLocalRef(rc);
    jlong h = handleFor(ti, jni, o, c.gen, nullptr);
    std::string pinNote;
    if (h && (c.flags & API_PIN) && c.gen == emitterClientGen()) {
      int pr = handlePin(ti, jni, h, c.gen);
      if (pr == 5) pinNote = kPinFull;
      else if (pr) pinNote = "no se pudo fijar el resultado";
    }
    done(0, (uint64_t)h, [&](WireWriter& w) { w.valueObject(sig, (uint32_t)hash); }, "", pinNote);
    out.detail = base + " → " + what + sig;
  };

  if (c.flags & API_CONSTRUCT) {
    // construct: c.classSig = clase, c.sig = descriptor del ctor (p. ej. (I)V), c.args = args del ctor; devuelve el handle de la instancia.
    jint mods = 0;
    ti->GetClassModifiers(k, &mods);
    if (mods & (0x0400 | 0x0200)) { err(6, "", "la clase es abstracta o una interfaz: no se puede instanciar"); return; }
    ParsedSig cps;
    if (!parseSignature(c.sig, cps) || cps.ret != JType::Void) { err(6, "", "firma de constructor inválida (debe terminar en V)"); return; }
    std::string cae;
    if (!argsMatch(cps, c.args, cae)) { err(6, "", cae); return; }
    jmethodID ctor = jni->GetMethodID(k, "<init>", c.sig.c_str());
    if (jni->ExceptionCheck() || !ctor) { jni->ExceptionClear(); err(6, "", "no existe un constructor con esa firma"); return; }
    std::vector<std::string> cpds = paramDescriptors(c.sig);
    std::vector<jvalue> cav(c.args.size());
    for (size_t i = 0; i < c.args.size(); i++) {
      uint8_t es = 6;
      std::string em;
      if (!buildArg(ti, jni, i < cpds.size() ? cpds[i] : std::string(), cps.params[i], c.args[i], cav[i], es, em)) { err(es, "", em); return; }
    }
    jobject o;
    {
      struct InCall { InCall(bool observe, uint32_t reqId) { apiInCallBegin(observe, reqId); } ~InCall() { apiInCallEnd(); } } inCall((c.flags & API_OBSERVE) != 0, c.reqId);
      o = jni->NewObjectA(k, ctor, cav.empty() ? nullptr : cav.data());
    }
    std::string ec, em;
    if (readException(ti, jni, ec, em)) { err(ST_EXCEPTION, ec, em); return; }
    if (!o) { err(6, "", "el constructor falló al crear la instancia"); return; }
    doneObj(o, "new ");
    return;
  }

  bool wantStatic = (c.flags & API_STATIC) != 0;
  bool wrongStatic = false;
  jmethodID m = findMethod(ti, jni, k, c.method, c.sig, wantStatic, wrongStatic);
  if (!m) { err(6, "", wrongStatic ? (std::string("el método no es ") + (wantStatic ? "estático" : "de instancia")) : "no existe un método con ese nombre y firma"); return; }

  jobject recv = nullptr;
  if (!wantStatic) {
    if (c.flags & API_NEW_INST) {
      jint mods = 0;
      ti->GetClassModifiers(k, &mods);
      if (mods & (0x0400 | 0x0200)) { err(6, "", "la clase es abstracta o una interfaz: no se puede instanciar"); return; }
      jmethodID ctor = jni->GetMethodID(k, "<init>", "()V");
      if (jni->ExceptionCheck()) { jni->ExceptionClear(); err(6, "", "la clase no tiene constructor sin argumentos"); return; }
      recv = jni->NewObject(k, ctor);
      if (jni->ExceptionCheck() || !recv) { jni->ExceptionClear(); err(6, "", "el constructor falló al crear la instancia"); return; }
    } else if (c.handle == 0) {
      err(6, "", "falta el receptor (handle) de un método de instancia"); return;
    } else {
      recv = objectForTag(ti, jni, (jlong)c.handle);
      if (!recv) { err(3, "", "el objeto receptor ya no existe"); return; }
      if (!jni->IsInstanceOf(recv, k)) { err(8, "", "el receptor no es una instancia de la clase"); return; }
    }
  }

  ParsedSig ps;
  if (!parseSignature(c.sig, ps)) { err(6, "", "firma inválida"); return; }
  std::string ae;
  if (!argsMatch(ps, c.args, ae)) { err(6, "", ae); return; }

  std::vector<std::string> pds = paramDescriptors(c.sig);
  std::vector<jvalue> av(c.args.size());
  for (size_t i = 0; i < c.args.size(); i++) {
    uint8_t es = 6;
    std::string em;
    if (!buildArg(ti, jni, i < pds.size() ? pds[i] : std::string(), ps.params[i], c.args[i], av[i], es, em)) { err(es, "", em); return; }
  }
  jvalue* a = av.empty() ? nullptr : av.data();

  jvalue r{};
  jobject robj = nullptr;
  {
  struct InCall { InCall(bool observe, uint32_t reqId) { apiInCallBegin(observe, reqId); } ~InCall() { apiInCallEnd(); } } inCall((c.flags & API_OBSERVE) != 0, c.reqId);
  switch (ps.ret) {
    case JType::Void: if (wantStatic) jni->CallStaticVoidMethodA(k, m, a); else jni->CallVoidMethodA(recv, m, a); break;
    case JType::Bool: r.z = wantStatic ? jni->CallStaticBooleanMethodA(k, m, a) : jni->CallBooleanMethodA(recv, m, a); break;
    case JType::Byte: r.b = wantStatic ? jni->CallStaticByteMethodA(k, m, a) : jni->CallByteMethodA(recv, m, a); break;
    case JType::Char: r.c = wantStatic ? jni->CallStaticCharMethodA(k, m, a) : jni->CallCharMethodA(recv, m, a); break;
    case JType::Short: r.s = wantStatic ? jni->CallStaticShortMethodA(k, m, a) : jni->CallShortMethodA(recv, m, a); break;
    case JType::Int: r.i = wantStatic ? jni->CallStaticIntMethodA(k, m, a) : jni->CallIntMethodA(recv, m, a); break;
    case JType::Long: r.j = wantStatic ? jni->CallStaticLongMethodA(k, m, a) : jni->CallLongMethodA(recv, m, a); break;
    case JType::Float: r.f = wantStatic ? jni->CallStaticFloatMethodA(k, m, a) : jni->CallFloatMethodA(recv, m, a); break;
    case JType::Double: r.d = wantStatic ? jni->CallStaticDoubleMethodA(k, m, a) : jni->CallDoubleMethodA(recv, m, a); break;
    default: robj = wantStatic ? jni->CallStaticObjectMethodA(k, m, a) : jni->CallObjectMethodA(recv, m, a); break;
  }
  }
  std::string ec, em;
  if (readException(ti, jni, ec, em)) { err(ST_EXCEPTION, ec, em); return; }

  // onNew: si el método no devolvió un objeto (void/primitivo/null) el handle de la respuesta es el del RECEPTOR recién
  // construido (pineado con API_PIN); si devolvió objeto, se mantiene el handle del retorno.
  if ((c.flags & API_NEW_INST) && recv && !robj) {
    switch (ps.ret) {
      case JType::Void: case JType::Bool: case JType::Byte: case JType::Char: case JType::Short:
      case JType::Int: case JType::Long: case JType::Float: case JType::Double: doneObj(recv, "new "); return;
      default: break;
    }
  }
  switch (ps.ret) {
    case JType::Void: done(0, 0, voidVal, "", ""); out.detail = base + " → void"; break;
    case JType::Bool: { bool b = r.z; done(0, 0, [&](WireWriter& w) { w.valueBool(b); }, "", ""); out.detail = base + (b ? " → true" : " → false"); break; }
    case JType::Byte: { int v = r.b; done(0, 0, [&](WireWriter& w) { w.valueInt(v); }, "", ""); out.detail = base + " → " + std::to_string(v); break; }
    case JType::Char: { uint16_t v = r.c; done(0, 0, [&](WireWriter& w) { w.valueChar(v); }, "", ""); out.detail = base + " → char"; break; }
    case JType::Short: { int v = r.s; done(0, 0, [&](WireWriter& w) { w.valueInt(v); }, "", ""); out.detail = base + " → " + std::to_string(v); break; }
    case JType::Int: { int v = r.i; done(0, 0, [&](WireWriter& w) { w.valueInt(v); }, "", ""); out.detail = base + " → " + std::to_string(v); break; }
    case JType::Long: { long long v = r.j; done(0, 0, [&](WireWriter& w) { w.valueLong(v); }, "", ""); out.detail = base + " → " + std::to_string(v); break; }
    case JType::Float: { float v = r.f; done(0, 0, [&](WireWriter& w) { w.valueFloat(v); }, "", ""); out.detail = base + " → float"; break; }
    case JType::Double: { double v = r.d; done(0, 0, [&](WireWriter& w) { w.valueDouble(v); }, "", ""); out.detail = base + " → double"; break; }
    default: {
      if (!robj) { done(0, 0, [](WireWriter& w) { w.valueNull(); }, "", ""); out.detail = base + " → null"; break; }
      jclass sc = jni->FindClass("java/lang/String");
      bool isStr = sc && jni->IsInstanceOf(robj, sc);
      if (sc) jni->DeleteLocalRef(sc);
      if (jni->ExceptionCheck()) jni->ExceptionClear();
      if (isStr) {
        std::string s = readJString(jni, (jstring)robj);
        done(0, 0, [&](WireWriter& w) { w.valueString(s, kStrCap); }, "", "");
        out.detail = base + " → \"" + s + "\"";
      } else {
        jclass rc = jni->GetObjectClass(robj);
        std::string sig = classSigOf(ti, rc);
        jint hash = 0;
        ti->GetObjectHashCode(robj, &hash);
        if (rc) jni->DeleteLocalRef(rc);
        jlong h = handleFor(ti, jni, robj, c.gen, nullptr);
        std::string pinNote;  // la llamada ya corrio: un pin fallido no la tira, se avisa en el mensaje (status 0)
        if (h && (c.flags & API_PIN) && c.gen == emitterClientGen()) {  // no fijar para un cliente que ya se fue
          int pr = handlePin(ti, jni, h, c.gen);
          if (pr == 5) pinNote = kPinFull;
          else if (pr) pinNote = "no se pudo fijar el resultado";
        }
        done(0, (uint64_t)h, [&](WireWriter& w) { w.valueObject(sig, (uint32_t)hash); }, "", pinNote);
        out.detail = base + " → " + sig;
      }
      break;
    }
  }
}

// --- coordinacion de los hilos ---

// Casillero servidor -> inspector-call (como MemSlot): una llamada a la vez.
class ApiSlot {
 public:
  bool tryPost(const ApiCmd& c) {
    std::lock_guard<std::mutex> g(mu_);
    if (has_ || busy_) return false;
    cmd_ = c;
    has_ = true;
    cv_.notify_one();
    return true;
  }
  bool take(ApiCmd& out, int timeoutMs) {
    std::unique_lock<std::mutex> g(mu_);
    if (!cv_.wait_for(g, std::chrono::milliseconds(timeoutMs), [&] { return has_; })) return false;
    out = std::move(cmd_);
    has_ = false;
    busy_ = true;
    return true;
  }
  void done() { std::lock_guard<std::mutex> g(mu_); busy_ = false; }

 private:
  std::mutex mu_;
  std::condition_variable cv_;
  ApiCmd cmd_;
  bool has_ = false, busy_ = false;
};

ApiSlot gPost;
CallSlot gExpire;
std::atomic<bool> gIsMain{false};
std::atomic<uint64_t> gCurGen{0};
std::atomic<jthread> gCallThread{nullptr};  // ref global; la fija inspector-call al arrancar, la lee el vigía

struct MainWork {
  std::mutex mu;
  std::condition_variable cv;
  ApiCmd cmd;
  uint64_t doneId = ~0ull;    // reqId de la llamada que ya termino en el hilo principal
  uint64_t runningId = ~0ull; // reqId de la que esta corriendo (o corrio) en el hilo principal
} gMain;

void sendRaw(uint64_t gen, const std::vector<uint8_t>& f) {
  for (int i = 0; i < 100 && !emitterReply(gen, f.data(), f.size()) && emitterClientGen() == gen; i++) usleep(10 * 1000);
}

void sendStatus(uint64_t gen, uint32_t reqId, uint8_t status, uint64_t durNs = 0) {
  std::vector<uint8_t> f;
  WireWriter w(f);
  writeCallResultHead(w, reqId, status, durNs, 0);
  w.valueVoid();
  w.str("");
  w.str("");
  w.end();
  sendRaw(gen, f);
}

void emitEvent(const std::string& detail) {
  std::vector<uint8_t> f;
  WireWriter w(f);
  writeIvEvent(w, monoNs(), (uint32_t)gettid(), 7, 0, 0, detail);
  emit(f.data(), f.size(), Channel::Hooks);
}

// Cierra una llamada ya ejecutada: responde el resultado si llego a tiempo, o solo avisa si vencio.
void complete(const ApiCmd& c, CallOut& out) {
  CallSlot::Finish f = gExpire.finish(c.reqId);
  if (f == CallSlot::Finish::Reply) {
    gPost.done();  // libera el casillero ANTES de responder: el cliente puede mandar la siguiente sin recibir "ocupado"
    sendRaw(c.gen, out.frame);
    emitEvent(out.detail);
  } else {
    emitEvent(callBase(c) + " terminó tras " + std::to_string(out.durNs / 1000000ull) + " ms");
  }
}

// En el hilo principal (mainrun lo llama desde onBreakpoint; la guardia de reentrada ya esta puesta).
void onMain(jvmtiEnv* ti, JNIEnv* jni, uint32_t id) {
  ApiCmd c;
  {
    std::lock_guard<std::mutex> g(gMain.mu);
    if (gMain.cmd.reqId != id) return;  // otra llamada reemplazo a la vencida: no se corre dos veces
    c = gMain.cmd;
    gMain.runningId = c.reqId;
  }
  CallOut out;
  invoke(ti, jni, c, out);
  complete(c, out);
  { std::lock_guard<std::mutex> g(gMain.mu); gMain.doneId = c.reqId; }
  gMain.cv.notify_all();
}

// Limpia la marca de interrupcion Java del propio hilo (quedo de una llamada anterior interrumpida por el vigia).
void clearInterrupt(JNIEnv* jni) {
  if (jclass t = jni->FindClass("java/lang/Thread")) {
    if (jmethodID m = jni->GetStaticMethodID(t, "interrupted", "()Z")) jni->CallStaticBooleanMethod(t, m);
    jni->DeleteLocalRef(t);
  }
  if (jni->ExceptionCheck()) jni->ExceptionClear();
}

void runOne(jvmtiEnv* ti, JNIEnv* jni, const ApiCmd& c) {
  // Todo el comando bajo la guardia: clearInterrupt, sendEmptyMessage y removeMessages tambien corren Java en este hilo
  // y un punto de parada del usuario en enqueueMessage aparcaria a inspector-call (y bloquearia todos los CALL).
  struct Busy { Busy() { apiBusyBegin(); } ~Busy() { apiBusyEnd(); } } busy;
  bool main = (c.flags & API_ON_MAIN) != 0;
  uint64_t timeout = c.timeoutMs ? c.timeoutMs : kDefaultTimeoutMs;
  // Ocupado tambien si una on-main vencida sigue corriendo en el hilo principal (su casillero sigue Expired).
  if (!gExpire.tryBegin(c.reqId, monoMs() + timeout)) { sendStatus(c.gen, c.reqId, 1); return; }
  gCurGen.store(c.gen);
  gIsMain.store(main);
  clearInterrupt(jni);

  if (main) {
    if (!mainRunInit(ti, jni)) {
      if (gExpire.finish(c.reqId) == CallSlot::Finish::Reply) sendStatus(c.gen, c.reqId, 6);
      gIsMain.store(false);
      return;
    }
    { std::lock_guard<std::mutex> g(gMain.mu); gMain.cmd = c; gMain.runningId = ~0ull; }
    mainRunPost(ti, jni, c.reqId);
    bool done, running;
    {
      std::unique_lock<std::mutex> lk(gMain.mu);
      gMain.cv.wait_for(lk, std::chrono::milliseconds(timeout + 2000), [&] { return gMain.doneId == c.reqId; });
      done = gMain.doneId == c.reqId;
      running = gMain.runningId == c.reqId;
    }
    if (!done) {  // el hilo principal no la corrio a tiempo (el vigia no toca el main): se vence aqui
      uint32_t id;
      if (gExpire.expireIfDue(monoMs(), id)) sendStatus(c.gen, c.reqId, ST_TIMEOUT);
      mainRunCancel(ti, jni, c.reqId);  // que no corra tarde: nada que escribir a un casillero reusado
      // Si ya corre en el main, el casillero sigue ocupado hasta que onMain->complete() lo cierre (no se acepta otra).
      if (!running) gExpire.finish(c.reqId);
    }
  } else {
    CallOut out;
    invoke(ti, jni, c, out);
    complete(c, out);
  }
  gIsMain.store(false);
}

}  // namespace

void apiCallPost(const ApiCmd& c) {
  if (!gPost.tryPost(c)) sendStatus(c.gen, c.reqId, 1);
}

void JNICALL apiCallThreadMain(jvmtiEnv* ti, JNIEnv* jni, void*) {
  allocIgnoreThisThread();
  jthread self = nullptr;
  if (ti->GetCurrentThread(&self) == JVMTI_ERROR_NONE && self) gCallThread.store(jni->NewGlobalRef(self));
  mainRunSetHandler(onMain);
  mainRunInit(ti, jni);  // de una vez (best-effort); --on-main depende de esto
  for (;;) {
    ApiCmd c;
    if (!gPost.take(c, 500)) continue;
    try { runOne(ti, jni, c); } catch (...) { sendStatus(c.gen, c.reqId, 6, 0); }
    if (jni->ExceptionCheck()) jni->ExceptionClear();
    gPost.done();
  }
}

void JNICALL apiCallWatchdogMain(jvmtiEnv* ti, JNIEnv*, void*) {
  allocIgnoreThisThread();
  for (;;) {
    usleep(50 * 1000);
    if (gIsMain.load()) continue;  // una llamada al hilo principal se gestiona sola (no se interrumpe el main)
    uint32_t id;
    if (gExpire.expireIfDue(monoMs(), id)) {
      sendStatus(gCurGen.load(), id, ST_TIMEOUT);
      if (jthread ct = gCallThread.load()) ti->InterruptThread(ct);  // despierta un Thread.sleep en inspector-call
    }
  }
}

bool apiCallOnBreakpoint(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation loc) {
  return mainRunOnBreakpoint(ti, jni, th, m, loc);
}

}  // namespace insp
