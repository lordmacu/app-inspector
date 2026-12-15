#include "values.h"
#include "ivvalue.h"
#include "valuesfmt.h"

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

namespace insp {

namespace {

struct Boxed { const char* name; const char* sig; char kind; jclass k; jfieldID f; };
Boxed gBoxed[] = {
    {"java/lang/Integer", "Ljava/lang/Integer;", 'I', nullptr, nullptr},
    {"java/lang/Long", "Ljava/lang/Long;", 'J', nullptr, nullptr},
    {"java/lang/Boolean", "Ljava/lang/Boolean;", 'Z', nullptr, nullptr},
    {"java/lang/Double", "Ljava/lang/Double;", 'D', nullptr, nullptr},
    {"java/lang/Float", "Ljava/lang/Float;", 'F', nullptr, nullptr},
    {"java/lang/Character", "Ljava/lang/Character;", 'C', nullptr, nullptr},
    {"java/lang/Short", "Ljava/lang/Short;", 'S', nullptr, nullptr},
    {"java/lang/Byte", "Ljava/lang/Byte;", 'B', nullptr, nullptr},
};
jclass gString;

void writeBoxedValue(JNIEnv* jni, jobject o, const Boxed& b, WireWriter& w) {
  switch (b.kind) {
    case 'I': w.valueInt(jni->GetIntField(o, b.f)); break;
    case 'S': w.valueInt(jni->GetShortField(o, b.f)); break;
    case 'B': w.valueInt(jni->GetByteField(o, b.f)); break;
    case 'J': w.valueLong(jni->GetLongField(o, b.f)); break;
    case 'Z': w.valueBool(jni->GetBooleanField(o, b.f)); break;
    case 'C': w.valueChar(jni->GetCharField(o, b.f)); break;
    case 'F': w.valueFloat(jni->GetFloatField(o, b.f)); break;
    default: w.valueDouble(jni->GetDoubleField(o, b.f)); break;
  }
}

void writeString(JNIEnv* jni, jstring s, WireWriter& w, size_t maxStr) {
  thread_local std::vector<char> buf;
  // maxStr+1 unidades UTF-16 dan al menos maxStr+1 bytes: alcanza para saber si hay que truncar.
  jsize take = static_cast<jsize>(std::min<size_t>(static_cast<size_t>(jni->GetStringLength(s)), maxStr + 1));
  buf.assign(static_cast<size_t>(take) * 3 + 1, 0);  // UTF-8 modificado: hasta 3 bytes por unidad, sin NUL embebidos
  jni->GetStringUTFRegion(s, 0, take, buf.data());
  if (jni->ExceptionCheck()) { jni->ExceptionClear(); w.valueUnreadable(); return; }
  w.valueString(std::string_view(buf.data(), std::strlen(buf.data())), maxStr);
}

}  // namespace

bool initValues(JNIEnv* jni) {
  gString = globalClass(jni, "java/lang/String");
  for (auto& b : gBoxed) {
    b.k = globalClass(jni, b.name);
    if (!b.k) continue;
    const char fs[2] = {b.kind, 0};
    b.f = jni->GetFieldID(b.k, "value", fs);
    if (!b.f) { jni->ExceptionClear(); b.k = nullptr; }
  }
  return gString != nullptr;
}

void writeObject(jvmtiEnv* ti, JNIEnv* jni, jobject o, WireWriter& w, size_t maxStr) {
  if (!o) { w.valueNull(); return; }
  jclass k = jni->GetObjectClass(o);
  if (!k) { w.valueUnreadable(); return; }
  // Se suelta en todas las salidas: inspector-mem (y la copia de la Task 6) la llaman muchas veces en un mismo frame.
  struct Release {
    JNIEnv* j;
    jclass c;
    ~Release() { j->DeleteLocalRef(c); }
  } release{jni, k};
  if (gString && jni->IsSameObject(k, gString)) { writeString(jni, static_cast<jstring>(o), w, maxStr); return; }
  for (const auto& b : gBoxed) {  // las clases boxed son final: basta comparar la clase exacta
    if (b.k && jni->IsSameObject(k, b.k)) { w.valueBoxedHeader(b.sig); writeBoxedValue(jni, o, b, w); return; }
  }
  char* sig = nullptr;
  jint hash = 0;
  if (ti->GetClassSignature(k, &sig, nullptr) != JVMTI_ERROR_NONE || !sig) { w.valueUnreadable(); return; }
  ti->GetObjectHashCode(o, &hash);
  if (sig[0] == '[') w.valueArray(sig, static_cast<uint32_t>(jni->GetArrayLength(static_cast<jarray>(o))), static_cast<uint32_t>(hash));
  else w.valueObject(sig, static_cast<uint32_t>(hash));
  ti->Deallocate(reinterpret_cast<unsigned char*>(sig));
}

bool writeLeafBySig(JNIEnv* jni, jobject o, std::string_view sig, WireWriter& w, size_t maxStr) {
  if (sig == "Ljava/lang/String;") {
    if (!gString) return false;
    writeString(jni, static_cast<jstring>(o), w, maxStr);
    return true;
  }
  for (const auto& b : gBoxed)
    if (b.k && sig == b.sig) { w.valueBoxedHeader(b.sig); writeBoxedValue(jni, o, b, w); return true; }
  return false;
}

std::string stringText(JNIEnv* jni, jstring s, size_t maxStr) {
  if (!s) return "null";
  jsize take = static_cast<jsize>(std::min<size_t>(static_cast<size_t>(jni->GetStringLength(s)), maxStr));
  std::vector<char> buf(static_cast<size_t>(take) * 3 + 1, 0);
  jni->GetStringUTFRegion(s, 0, take, buf.data());
  if (jni->ExceptionCheck()) { jni->ExceptionClear(); return "<?>"; }
  return std::string(buf.data(), std::strlen(buf.data()));
}

std::string objectText(jvmtiEnv* ti, JNIEnv* jni, jobject o, size_t maxStr) {
  if (!o) return "null";
  jclass k = jni->GetObjectClass(o);
  if (!k) return "<?>";
  struct Release {
    JNIEnv* j;
    jclass c;
    ~Release() { j->DeleteLocalRef(c); }
  } release{jni, k};
  if (gString && jni->IsSameObject(k, gString)) return stringText(jni, static_cast<jstring>(o), maxStr);
  char tmp[48];
  for (const auto& b : gBoxed) {
    if (!b.k || !jni->IsSameObject(k, b.k)) continue;
    switch (b.kind) {
      case 'I': snprintf(tmp, sizeof tmp, "%d", jni->GetIntField(o, b.f)); break;
      case 'S': snprintf(tmp, sizeof tmp, "%d", jni->GetShortField(o, b.f)); break;
      case 'B': snprintf(tmp, sizeof tmp, "%d", jni->GetByteField(o, b.f)); break;
      case 'J': snprintf(tmp, sizeof tmp, "%lld", static_cast<long long>(jni->GetLongField(o, b.f))); break;
      case 'Z': snprintf(tmp, sizeof tmp, "%s", jni->GetBooleanField(o, b.f) ? "true" : "false"); break;
      case 'C': {  // UTF-16 -> UTF-8 (unidad suelta: los sustitutos se muestran como estan)
        unsigned ch = jni->GetCharField(o, b.f);
        char u[4] = {0, 0, 0, 0};
        if (ch < 0x80) { u[0] = static_cast<char>(ch); }
        else if (ch < 0x800) { u[0] = static_cast<char>(0xC0 | (ch >> 6)); u[1] = static_cast<char>(0x80 | (ch & 0x3F)); }
        else { u[0] = static_cast<char>(0xE0 | (ch >> 12)); u[1] = static_cast<char>(0x80 | ((ch >> 6) & 0x3F)); u[2] = static_cast<char>(0x80 | (ch & 0x3F)); }
        snprintf(tmp, sizeof tmp, "'%s'", u);
        break;
      }
      case 'F': snprintf(tmp, sizeof tmp, "%g", static_cast<double>(jni->GetFloatField(o, b.f))); break;
      default: snprintf(tmp, sizeof tmp, "%g", jni->GetDoubleField(o, b.f)); break;
    }
    return tmp;
  }
  char* sig = nullptr;
  if (ti->GetClassSignature(k, &sig, nullptr) != JVMTI_ERROR_NONE || !sig) return "<?>";
  std::string r(sig);
  ti->Deallocate(reinterpret_cast<unsigned char*>(sig));
  if (r == "[B") {
    snprintf(tmp, sizeof tmp, "blob[%d]", static_cast<int>(jni->GetArrayLength(static_cast<jarray>(o))));
    return tmp;
  }
  if (r == "Ljava/math/BigInteger;") {
    jfieldID fs = jni->GetFieldID(k, "signum", "I");
    jfieldID fm = fs ? jni->GetFieldID(k, "mag", "[I") : nullptr;
    if (!fs || !fm) { jni->ExceptionClear(); }
    else {
      jintArray mag = static_cast<jintArray>(jni->GetObjectField(o, fm));
      if (mag) {
        std::vector<jint> raw(static_cast<size_t>(jni->GetArrayLength(mag)));
        if (!raw.empty()) jni->GetIntArrayRegion(mag, 0, static_cast<jsize>(raw.size()), raw.data());
        jni->DeleteLocalRef(mag);
        if (!jni->ExceptionCheck()) return bigIntHex(jni->GetIntField(o, fs), std::vector<uint32_t>(raw.begin(), raw.end()));
        jni->ExceptionClear();
      }
    }
  }
  size_t slash = r.rfind('/');
  size_t from = slash == std::string::npos ? (r[0] == 'L' ? 1 : 0) : slash + 1;
  size_t to = !r.empty() && r.back() == ';' ? r.size() - 1 : r.size();
  return r.substr(from, to - from);
}

void writeArg(jvmtiEnv* ti, JNIEnv* jni, jthread th, int slot, JType t, WireWriter& w, size_t maxStr) {
  switch (t) {
    case JType::Object:
    case JType::Array: {
      jobject o = nullptr;
      if (ti->GetLocalObject(th, 0, slot, &o) != JVMTI_ERROR_NONE) { w.valueUnreadable(); return; }
      writeObject(ti, jni, o, w, maxStr);
      return;
    }
    case JType::Long: {
      jlong v;
      if (ti->GetLocalLong(th, 0, slot, &v) != JVMTI_ERROR_NONE) w.valueUnreadable(); else w.valueLong(v);
      return;
    }
    case JType::Double: {
      jdouble v;
      if (ti->GetLocalDouble(th, 0, slot, &v) != JVMTI_ERROR_NONE) w.valueUnreadable(); else w.valueDouble(v);
      return;
    }
    case JType::Float: {
      jfloat v;
      if (ti->GetLocalFloat(th, 0, slot, &v) != JVMTI_ERROR_NONE) w.valueUnreadable(); else w.valueFloat(v);
      return;
    }
    default: {
      jint v;
      if (ti->GetLocalInt(th, 0, slot, &v) != JVMTI_ERROR_NONE) { w.valueUnreadable(); return; }
      if (t == JType::Bool) w.valueBool(v != 0);
      else if (t == JType::Char) w.valueChar(static_cast<uint16_t>(v));
      else w.valueInt(v);
      return;
    }
  }
}

void writeReturn(jvmtiEnv* ti, JNIEnv* jni, JType t, jvalue v, WireWriter& w, size_t maxStr) {
  switch (t) {
    case JType::Void: w.valueVoid(); break;
    case JType::Object:
    case JType::Array: writeObject(ti, jni, v.l, w, maxStr); break;
    case JType::Long: w.valueLong(v.j); break;
    case JType::Double: w.valueDouble(v.d); break;
    case JType::Float: w.valueFloat(v.f); break;
    case JType::Bool: w.valueBool(v.z != 0); break;
    case JType::Char: w.valueChar(v.c); break;
    case JType::Byte: w.valueInt(v.b); break;
    case JType::Short: w.valueInt(v.s); break;
    default: w.valueInt(v.i); break;
  }
}

}  // namespace insp
