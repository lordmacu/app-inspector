#include "ivvalue.h"

#include <cstdio>
#include <cstring>
#include <initializer_list>

namespace insp {

// --- Puro ---

bool validUtf8(std::string_view s) {
  std::u16string tmp;
  return utf8ToUtf16(s, tmp);
}

bool utf8ToUtf16(std::string_view s, std::u16string& out) {
  out.clear();
  out.reserve(s.size());
  for (size_t i = 0; i < s.size();) {
    auto b = static_cast<uint8_t>(s[i]);
    uint32_t cp;
    size_t n;
    if (b < 0x80) { cp = b; n = 1; }
    else if (b >= 0xC2 && b <= 0xDF) { cp = b & 0x1F; n = 2; }
    else if (b >= 0xE0 && b <= 0xEF) { cp = b & 0x0F; n = 3; }
    else if (b >= 0xF0 && b <= 0xF4) { cp = b & 0x07; n = 4; }
    else return false;
    if (i + n > s.size()) return false;
    for (size_t k = 1; k < n; k++) {
      auto c = static_cast<uint8_t>(s[i + k]);
      if ((c & 0xC0) != 0x80) return false;
      cp = cp << 6 | (c & 0x3F);
    }
    if ((n == 3 && cp < 0x800) || (n == 4 && (cp < 0x10000 || cp > 0x10FFFF)) || (cp >= 0xD800 && cp <= 0xDFFF)) return false;
    if (cp >= 0x10000) {
      cp -= 0x10000;
      out.push_back(static_cast<char16_t>(0xD800 + (cp >> 10)));
      out.push_back(static_cast<char16_t>(0xDC00 + (cp & 0x3FF)));
    } else {
      out.push_back(static_cast<char16_t>(cp));
    }
    i += n;
  }
  return true;
}

void utf16ToUtf8(const jchar* p, size_t n, std::string& out) {
  out.clear();
  for (size_t i = 0; i < n; i++) {
    uint32_t cp = p[i];
    if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < n && p[i + 1] >= 0xDC00 && p[i + 1] <= 0xDFFF) {
      cp = 0x10000 + ((cp - 0xD800) << 10) + (p[i + 1] - 0xDC00);
      i++;
    } else if (cp >= 0xD800 && cp <= 0xDFFF) {
      cp = 0xFFFD;
    }
    if (cp < 0x80) out += static_cast<char>(cp);
    else if (cp < 0x800) { out += static_cast<char>(0xC0 | cp >> 6); out += static_cast<char>(0x80 | (cp & 0x3F)); }
    else if (cp < 0x10000) {
      out += static_cast<char>(0xE0 | cp >> 12); out += static_cast<char>(0x80 | (cp >> 6 & 0x3F)); out += static_cast<char>(0x80 | (cp & 0x3F));
    } else {
      out += static_cast<char>(0xF0 | cp >> 18); out += static_cast<char>(0x80 | (cp >> 12 & 0x3F));
      out += static_cast<char>(0x80 | (cp >> 6 & 0x3F)); out += static_cast<char>(0x80 | (cp & 0x3F));
    }
  }
}

namespace {
bool isIntKind(uint8_t k) { return k == IV_INT || k == IV_SHORT || k == IV_BYTE || k == IV_CHAR; }
bool in(int64_t v, int64_t lo, int64_t hi) { return v >= lo && v <= hi; }
bool oneOf(std::string_view d, std::initializer_list<const char*> l) {
  for (const char* x : l) if (d == x) return true;
  return false;
}
}  // namespace

bool ivFitsType(std::string_view d, const IValue& v) {
  if (d.empty()) return false;
  switch (d[0]) {
    case 'V': return v.kind == IV_NULL;
    case 'Z': return v.kind == IV_BOOL;
    case 'B': return v.kind == IV_BYTE || (v.kind == IV_INT && in(v.i, -128, 127));
    case 'S': return v.kind == IV_SHORT || v.kind == IV_BYTE || (v.kind == IV_INT && in(v.i, -32768, 32767));
    case 'C': return v.kind == IV_CHAR || (v.kind == IV_INT && in(v.i, 0, 65535));
    case 'I': return isIntKind(v.kind);
    case 'J': return v.kind == IV_LONG || isIntKind(v.kind);
    case 'F': return v.kind == IV_FLOAT || isIntKind(v.kind);
    case 'D': return v.kind == IV_DOUBLE || v.kind == IV_FLOAT || v.kind == IV_LONG || isIntKind(v.kind);
    case 'L': case '[':
      if (v.kind == IV_NULL || v.kind == IV_HANDLE) return true;
      if (d[0] == '[') return false;
      if (v.kind == IV_STRING)
        return oneOf(d, {"Ljava/lang/String;", "Ljava/lang/Object;", "Ljava/lang/CharSequence;", "Ljava/lang/Comparable;",
                         "Ljava/io/Serializable;"});
      if (v.kind == IV_BOXED) {
        bool numeric = v.boxSig != "Ljava/lang/Boolean;" && v.boxSig != "Ljava/lang/Character;";
        return d == v.boxSig || oneOf(d, {"Ljava/lang/Object;", "Ljava/lang/Comparable;", "Ljava/io/Serializable;"}) ||
               (numeric && d == "Ljava/lang/Number;");
      }
      return false;
    default: return false;
  }
}

std::string ivValueText(const IValue& v) {
  switch (v.kind) {
    case IV_NULL: return "null";
    case IV_BOOL: return v.i ? "true" : "false";
    case IV_INT: case IV_LONG: case IV_SHORT: case IV_BYTE: return std::to_string(v.i);
    case IV_CHAR: { std::string s; jchar c = static_cast<jchar>(v.i); utf16ToUtf8(&c, 1, s); return "'" + s + "'"; }
    case IV_FLOAT: case IV_DOUBLE: { char b[48]; std::snprintf(b, sizeof b, "%g", v.d); return b; }
    case IV_STRING: return "\"" + v.s + "\"";
    case IV_HANDLE: return "#" + std::to_string(v.handle);
    case IV_BOXED: return v.boxSig + "(" + (v.boxed ? ivValueText(*v.boxed) : "?") + ")";
    default: return "?";
  }
}

jvalue ivPrimitive(char d, const IValue& v) {
  jvalue j{};
  bool fp = v.kind == IV_FLOAT || v.kind == IV_DOUBLE;
  switch (d) {
    case 'Z': j.z = v.i ? JNI_TRUE : JNI_FALSE; break;
    case 'B': j.b = static_cast<jbyte>(v.i); break;
    case 'S': j.s = static_cast<jshort>(v.i); break;
    case 'C': j.c = static_cast<jchar>(v.i); break;
    case 'I': j.i = static_cast<jint>(v.i); break;
    case 'J': j.j = static_cast<jlong>(v.i); break;
    case 'F': j.f = fp ? static_cast<jfloat>(v.d) : static_cast<jfloat>(v.i); break;
    case 'D': j.d = fp ? v.d : static_cast<jdouble>(v.i); break;
    default: break;
  }
  return j;
}

// --- JNI/JVMTI ---

namespace {
jclass gStr;
struct Box { const char* sig; const char* name; const char* field; jclass k; jfieldID f; };
Box gBox[] = {
    {"Ljava/lang/Integer;", "java/lang/Integer", "I", nullptr, nullptr},
    {"Ljava/lang/Long;", "java/lang/Long", "J", nullptr, nullptr},
    {"Ljava/lang/Float;", "java/lang/Float", "F", nullptr, nullptr},
    {"Ljava/lang/Double;", "java/lang/Double", "D", nullptr, nullptr},
    {"Ljava/lang/Boolean;", "java/lang/Boolean", "Z", nullptr, nullptr},
    {"Ljava/lang/Character;", "java/lang/Character", "C", nullptr, nullptr},
    {"Ljava/lang/Byte;", "java/lang/Byte", "B", nullptr, nullptr},
    {"Ljava/lang/Short;", "java/lang/Short", "S", nullptr, nullptr},
};

jclass globalClass(JNIEnv* jni, const char* name) {
  jclass l = jni->FindClass(name);
  if (!l) { jni->ExceptionClear(); return nullptr; }
  auto g = static_cast<jclass>(jni->NewGlobalRef(l));
  jni->DeleteLocalRef(l);
  return g;
}

void dealloc(jvmtiEnv* ti, void* p) { if (p) ti->Deallocate(static_cast<unsigned char*>(p)); }

bool sigIs(jvmtiEnv* ti, jclass k, std::string_view desc) {
  char* s = nullptr;
  bool eq = ti->GetClassSignature(k, &s, nullptr) == JVMTI_ERROR_NONE && s && desc == s;
  dealloc(ti, s);
  return eq;
}

bool classAssignable(jvmtiEnv* ti, JNIEnv* jni, jclass k, std::string_view desc, int depth) {
  if (!k || depth > 32) return false;
  if (sigIs(ti, k, desc)) return true;
  jint n = 0;
  jclass* ifs = nullptr;
  bool found = false;
  if (ti->GetImplementedInterfaces(k, &n, &ifs) == JVMTI_ERROR_NONE && ifs) {
    for (jint i = 0; i < n; i++) {
      if (!found) found = classAssignable(ti, jni, ifs[i], desc, depth + 1);
      jni->DeleteLocalRef(ifs[i]);
    }
    dealloc(ti, ifs);
  }
  if (found) return true;
  jclass sup = jni->GetSuperclass(k);
  found = classAssignable(ti, jni, sup, desc, depth + 1);
  if (sup) jni->DeleteLocalRef(sup);
  return found;
}

// Campo de instancia `name`:`sig` de la clase de o o de sus superclases (solo JVMTI para buscarlo).
jfieldID instanceField(jvmtiEnv* ti, JNIEnv* jni, jclass k0, const std::string& name, const std::string& sig) {
  jclass k = static_cast<jclass>(jni->NewLocalRef(k0));
  for (int depth = 0; k && depth < 32; depth++) {
    jint n = 0;
    jfieldID* fs = nullptr;
    jfieldID found = nullptr;
    if (ti->GetClassFields(k, &n, &fs) == JVMTI_ERROR_NONE && fs) {
      for (jint i = 0; i < n && !found; i++) {
        char *fn = nullptr, *fsig = nullptr;
        jint mods = 0;
        if (ti->GetFieldName(k, fs[i], &fn, &fsig, nullptr) == JVMTI_ERROR_NONE && fn && fsig && name == fn && sig == fsig &&
            ti->GetFieldModifiers(k, fs[i], &mods) == JVMTI_ERROR_NONE && !(mods & 0x0008))
          found = fs[i];
        dealloc(ti, fn);
        dealloc(ti, fsig);
      }
      dealloc(ti, fs);
    }
    if (found) { jni->DeleteLocalRef(k); return found; }
    jclass sup = jni->GetSuperclass(k);
    jni->DeleteLocalRef(k);
    k = sup;
  }
  if (k) jni->DeleteLocalRef(k);
  return nullptr;
}

struct Frame {
  JNIEnv* jni;
  bool ok;
  explicit Frame(JNIEnv* j) : jni(j), ok(j->PushLocalFrame(16) == JNI_OK) {}
  ~Frame() { if (ok) jni->PopLocalFrame(nullptr); }
};

// Valor leido (primitivo en v o objeto en o) segun su descriptor.
ReadValue toRead(JNIEnv* jni, char d, const jvalue& v, jobject o) {
  ReadValue r;
  switch (d) {
    case 'Z': r.kind = ReadValue::Bool; r.i = v.z; break;
    case 'B': r.kind = ReadValue::Byte; r.i = v.b; break;
    case 'S': r.kind = ReadValue::Short; r.i = v.s; break;
    case 'C': r.kind = ReadValue::Char; r.i = v.c; break;
    case 'I': r.kind = ReadValue::Int; r.i = v.i; break;
    case 'J': r.kind = ReadValue::Long; r.i = v.j; break;
    case 'F': r.kind = ReadValue::Float; r.d = v.f; break;
    case 'D': r.kind = ReadValue::Double; r.d = v.d; break;
    case 'L': case '[':
      if (!o) { r.kind = ReadValue::Null; break; }
      if (gStr && jni->IsInstanceOf(o, gStr)) {
        auto s = static_cast<jstring>(o);
        jsize n = jni->GetStringLength(s);
        if (n > 64 * 1024) break;  // ilegible: no se copia un texto enorme en el hilo de la app
        std::u16string buf(static_cast<size_t>(n), u'\0');
        if (n > 0) jni->GetStringRegion(s, 0, n, reinterpret_cast<jchar*>(&buf[0]));
        if (jni->ExceptionCheck()) { jni->ExceptionClear(); break; }
        utf16ToUtf8(reinterpret_cast<const jchar*>(buf.data()), buf.size(), r.s);
        r.kind = ReadValue::String;
      } else {
        r.kind = ReadValue::Object;
      }
      break;
    default: break;
  }
  return r;
}
}  // namespace

bool ivValueInit(JNIEnv* jni) {
  if (gStr) return true;
  for (Box& b : gBox) {
    jclass k = globalClass(jni, b.name);
    jfieldID f = k ? jni->GetFieldID(k, "value", b.field) : nullptr;
    if (!f) jni->ExceptionClear();
    b.f = f;
    b.k = f ? k : nullptr;
    if (k && !f) jni->DeleteGlobalRef(k);
  }
  gStr = globalClass(jni, "java/lang/String");
  return gStr != nullptr;
}

uint8_t ivMakeObject(jvmtiEnv* ti, JNIEnv* jni, const IValue& v, jobject* out) {
  *out = nullptr;
  jobject local = nullptr;
  switch (v.kind) {
    case IV_STRING: {
      std::u16string u;
      if (!utf8ToUtf16(v.s, u)) return 6;
      local = jni->NewString(reinterpret_cast<const jchar*>(u.data()), static_cast<jsize>(u.size()));
      break;
    }
    case IV_BOXED: {
      const Box* b = nullptr;
      for (const Box& x : gBox) if (v.boxSig == x.sig) b = &x;
      if (!b || !b->k || !v.boxed) return 4;
      local = jni->AllocObject(b->k);  // sin constructor: nada de codigo Java
      if (!local) break;
      jvalue p = ivPrimitive(b->field[0], *v.boxed);
      switch (b->field[0]) {
        case 'I': jni->SetIntField(local, b->f, p.i); break;
        case 'J': jni->SetLongField(local, b->f, p.j); break;
        case 'F': jni->SetFloatField(local, b->f, p.f); break;
        case 'D': jni->SetDoubleField(local, b->f, p.d); break;
        case 'Z': jni->SetBooleanField(local, b->f, p.z); break;
        case 'C': jni->SetCharField(local, b->f, p.c); break;
        case 'B': jni->SetByteField(local, b->f, p.b); break;
        default: jni->SetShortField(local, b->f, p.s); break;
      }
      break;
    }
    case IV_HANDLE: {
      if (v.handle == 0 || v.handle >= (uint64_t{1} << 62)) return 3;  // los tags de clase no son valores
      auto tag = static_cast<jlong>(v.handle);
      jint n = 0;
      jobject* objs = nullptr;
      if (ti->GetObjectsWithTags(1, &tag, &n, &objs, nullptr) != JVMTI_ERROR_NONE) return 4;
      for (jint i = 0; i < n; i++) {
        if (i == 0) local = objs[i];
        else jni->DeleteLocalRef(objs[i]);
      }
      dealloc(ti, objs);
      if (!local) return 3;
      break;
    }
    default: return v.kind <= IV_SHORT ? 0 : 4;  // null y primitivos: sin objeto
  }
  if (jni->ExceptionCheck()) jni->ExceptionClear();
  if (!local) return 4;
  *out = jni->NewGlobalRef(local);
  jni->DeleteLocalRef(local);
  return *out ? 0 : 4;
}

bool ivAssignable(jvmtiEnv* ti, JNIEnv* jni, jobject o, std::string_view desc) {
  if (!o) return true;
  jclass k = jni->GetObjectClass(o);
  bool ok = classAssignable(ti, jni, k, desc, 0);
  if (k) jni->DeleteLocalRef(k);
  return ok;
}

ReadValue ivReadOrigin(jvmtiEnv* ti, JNIEnv* jni, jthread th, const CondOrigin& o, bool isStatic,
                       const std::vector<std::string>& params, const std::vector<int>& slots) {
  ReadValue bad;
  Frame f(jni);
  if (!f.ok) { jni->ExceptionClear(); return bad; }
  char d;
  jvalue v{};
  jobject cur = nullptr;
  if (o.isThis) {
    if (isStatic || ti->GetLocalInstance(th, 0, &cur) != JVMTI_ERROR_NONE || !cur) return bad;
    d = 'L';
  } else {
    auto i = static_cast<size_t>(o.argIndex);
    if (i >= params.size() || i >= slots.size()) return bad;
    d = params[i][0];
    jvmtiError e;
    switch (d) {
      case 'L': case '[': e = ti->GetLocalObject(th, 0, slots[i], &cur); break;
      case 'J': e = ti->GetLocalLong(th, 0, slots[i], &v.j); break;
      case 'F': e = ti->GetLocalFloat(th, 0, slots[i], &v.f); break;
      case 'D': e = ti->GetLocalDouble(th, 0, slots[i], &v.d); break;
      default: {
        jint x = 0;
        e = ti->GetLocalInt(th, 0, slots[i], &x);
        switch (d) {
          case 'Z': v.z = static_cast<jboolean>(x != 0); break;
          case 'B': v.b = static_cast<jbyte>(x); break;
          case 'S': v.s = static_cast<jshort>(x); break;
          case 'C': v.c = static_cast<jchar>(x); break;
          default: v.i = x; break;
        }
        break;
      }
    }
    if (e != JVMTI_ERROR_NONE) return bad;
  }
  for (const CondField& hop : o.path) {
    if (!cur) return bad;  // salto sobre null: ilegible
    jclass k = jni->GetObjectClass(cur);
    jfieldID fid = k ? instanceField(ti, jni, k, hop.name, hop.sig) : nullptr;
    if (!fid) return bad;
    d = hop.sig[0];
    switch (d) {
      case 'L': case '[': cur = jni->GetObjectField(cur, fid); break;
      case 'Z': v.z = jni->GetBooleanField(cur, fid); break;
      case 'B': v.b = jni->GetByteField(cur, fid); break;
      case 'S': v.s = jni->GetShortField(cur, fid); break;
      case 'C': v.c = jni->GetCharField(cur, fid); break;
      case 'I': v.i = jni->GetIntField(cur, fid); break;
      case 'J': v.j = jni->GetLongField(cur, fid); break;
      case 'F': v.f = jni->GetFloatField(cur, fid); break;
      default: v.d = jni->GetDoubleField(cur, fid); break;
    }
  }
  return toRead(jni, d, v, cur);
}

}  // namespace insp
