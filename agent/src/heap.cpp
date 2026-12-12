#include "heap.h"

#include <android/log.h>
#include <time.h>

#include <algorithm>
#include <cstring>
#include <unordered_map>
#include <string>
#include <utility>
#include <vector>

#include "classreg.h"
#include "handles.h"
#include "heapcore.h"
#include "hooks.h"
#include "memthread.h"
#include "textscan.h"
#include "values.h"
#include "util.h"

namespace insp {

namespace {

constexpr uint64_t kWalkBudgetNs = 4'000'000'000ull;   // IterateThroughHeap (histograma, instancias)
// Texto: una pagina del recorrido. Corta para que recorrido + retenedores (4 s) + envio quepan en el plazo del cliente
// (30 s); lo que falte se pide con after = scannedTo.
constexpr uint64_t kTextWalkBudgetNs = 8'000'000'000ull;
constexpr uint64_t kTextSkipBudgetNs = 8'000'000'000ull;  // saltar lo ya visto: plazo aparte, no gasta el de la pagina
constexpr uint64_t kRefsBudgetNs = 4'000'000'000ull;   // FollowReferences (retenido por)
// Los textos de "tiempo agotado (4 s)" citan estos topes: si cambian, que no compile hasta actualizarlos.
static_assert(kWalkBudgetNs == 4'000'000'000ull && kRefsBudgetNs == 4'000'000'000ull, "actualiza los \"tiempo agotado (4 s)\" de heap.cpp");
constexpr uint64_t kSendBudgetNs = 20'000'000'000ull;  // envio de los HEAP_OBJECT de un find (fuera de la pausa)
constexpr const char* kRegistryFull = "registro de clases lleno (64 Ki clases): esta clase no se puede etiquetar";
constexpr uint16_t kHistoTopDefault = 300, kHistoTopMax = 2000;
constexpr uint32_t kFindDefault = 200, kHashCandidates = 100000, kRefsDefault = 100, kRefsMax = 1000;
constexpr uint32_t kArrayPage = 100, kMaxFields = 512;
// Se dejan de escribir campos al pasar esto: el ultimo value (STRING <= 64 KiB) aun cabe en kMemReplyMaxBytes.
constexpr size_t kFrameRoom = kMemReplyMaxBytes - 128 * 1024;
constexpr jint kAccStatic = 0x0008;
constexpr size_t kChunk = 256;  // objetos por GetObjectsWithTags: acota las referencias locales vivas



std::string classSigOf(jvmtiEnv* ti, jclass k) {
  char* s = nullptr;
  if (!k || ti->GetClassSignature(k, &s, nullptr) != JVMTI_ERROR_NONE || !s) return {};
  std::string r(s);
  dealloc(ti, s);
  return r;
}

std::string jvmtiErr(const char* what, jvmtiError e) { return std::string(what) + ": error de JVMTI " + std::to_string(e); }

jclass stringClass(JNIEnv* jni) {
  static jclass g = nullptr;  // solo inspector-mem
  if (!g) {
    jclass l = jni->FindClass("java/lang/String");
    if (!l) { jni->ExceptionClear(); return nullptr; }
    g = static_cast<jclass>(jni->NewGlobalRef(l));
    jni->DeleteLocalRef(l);
  }
  return g;
}

bool isString(JNIEnv* jni, jobject o) {
  jclass s = stringClass(jni);
  return s && jni->IsInstanceOf(o, s);
}

ClassFields declaredFields(jvmtiEnv* ti, jclass k) {
  ClassFields out;
  jint n = 0;
  jfieldID* fs = nullptr;
  if (ti->GetClassFields(k, &n, &fs) != JVMTI_ERROR_NONE) return out;
  for (jint i = 0; i < n; i++) {
    char *name = nullptr, *sig = nullptr;
    jint mods = 0;
    if (ti->GetFieldName(k, fs[i], &name, &sig, nullptr) == JVMTI_ERROR_NONE && name && sig &&
        ti->GetFieldModifiers(k, fs[i], &mods) == JVMTI_ERROR_NONE)
      out.fields.push_back(FieldDecl{name, sig, (mods & kAccStatic) != 0, reinterpret_cast<uintptr_t>(fs[i])});
    dealloc(ti, name);
    dealloc(ti, sig);
  }
  dealloc(ti, fs);
  return out;
}

// Campos declarados de k y de sus superclases (k primero).
std::vector<ClassFields> chainFields(jvmtiEnv* ti, JNIEnv* jni, jclass k) {
  std::vector<ClassFields> out;
  for (jclass c = k; c;) {
    out.push_back(declaredFields(ti, c));
    jclass s = jni->GetSuperclass(c);
    if (c != k) jni->DeleteLocalRef(c);
    c = s;
  }
  return out;
}

void addInterfaces(jvmtiEnv* ti, jclass c, std::vector<jclass>& todo) {
  jint n = 0;
  jclass* is = nullptr;
  if (ti->GetImplementedInterfaces(c, &n, &is) != JVMTI_ERROR_NONE) return;
  for (jint i = 0; i < n; i++) todo.push_back(is[i]);
  dealloc(ti, is);
}

// Campos de todas las interfaces que implementa k (directas, de sus superclases y superinterfaces): el desplazamiento
// del indice de campo de FollowReferences segun la spec de JVMTI.
uint32_t interfaceFieldCount(jvmtiEnv* ti, JNIEnv* jni, jclass k) {
  std::vector<jclass> todo, seen;
  for (jclass c = k; c;) {
    addInterfaces(ti, c, todo);
    jclass s = jni->GetSuperclass(c);
    if (c != k) jni->DeleteLocalRef(c);
    c = s;
  }
  uint32_t n = 0;
  while (!todo.empty()) {
    jclass i = todo.back();
    todo.pop_back();
    bool dup = false;
    for (jclass s : seen) if (jni->IsSameObject(s, i)) { dup = true; break; }
    if (dup) { jni->DeleteLocalRef(i); continue; }
    seen.push_back(i);
    n += static_cast<uint32_t>(declaredFields(ti, i).fields.size());
    addInterfaces(ti, i, todo);
  }
  for (jclass s : seen) jni->DeleteLocalRef(s);
  return n;
}

#define FIELD_VALUE(T) (o ? jni->Get##T##Field(o, fid) : jni->GetStatic##T##Field(k, fid))
// Valor de un campo de instancia de o, o (o == nullptr) del estatico de k. Solo Get<Tipo>Field de JNI: nunca codigo Java.
void writeField(jvmtiEnv* ti, JNIEnv* jni, WireWriter& w, jobject o, jclass k, const FieldRef& f, size_t maxStr) {
  auto fid = reinterpret_cast<jfieldID>(f.id);
  switch (f.sig[0]) {
    case 'Z': w.valueBool(FIELD_VALUE(Boolean) != 0); break;
    case 'B': w.valueInt(FIELD_VALUE(Byte)); break;
    case 'C': w.valueChar(FIELD_VALUE(Char)); break;
    case 'S': w.valueInt(FIELD_VALUE(Short)); break;
    case 'I': w.valueInt(FIELD_VALUE(Int)); break;
    case 'J': w.valueLong(FIELD_VALUE(Long)); break;
    case 'F': w.valueFloat(FIELD_VALUE(Float)); break;
    case 'D': w.valueDouble(FIELD_VALUE(Double)); break;
    default: {
      jobject v = FIELD_VALUE(Object);
      writeObject(ti, jni, v, w, maxStr);
      if (v) jni->DeleteLocalRef(v);
    }
  }
}
#undef FIELD_VALUE

#define ELEM(T, t, put) { t v = 0; jni->Get##T##ArrayRegion(static_cast<t##Array>(a), i, 1, &v); put; break; }
void writeElement(jvmtiEnv* ti, JNIEnv* jni, WireWriter& w, jarray a, char comp, jsize i, size_t maxStr) {
  switch (comp) {
    case 'Z': ELEM(Boolean, jboolean, w.valueBool(v != 0))
    case 'B': ELEM(Byte, jbyte, w.valueInt(v))
    case 'C': ELEM(Char, jchar, w.valueChar(v))
    case 'S': ELEM(Short, jshort, w.valueInt(v))
    case 'I': ELEM(Int, jint, w.valueInt(v))
    case 'J': ELEM(Long, jlong, w.valueLong(v))
    case 'F': ELEM(Float, jfloat, w.valueFloat(v))
    case 'D': ELEM(Double, jdouble, w.valueDouble(v))
    default: {
      jobject v = jni->GetObjectArrayElement(static_cast<jobjectArray>(a), i);
      if (jni->ExceptionCheck()) { jni->ExceptionClear(); w.valueUnreadable(); break; }
      writeObject(ti, jni, v, w, maxStr);
      if (v) jni->DeleteLocalRef(v);
    }
  }
}
#undef ELEM

void patchCount(std::vector<uint8_t>& f, size_t at, uint16_t n) {
  f[at] = static_cast<uint8_t>(n);
  f[at + 1] = static_cast<uint8_t>(n >> 8);
}

// Campos de instancia por tag de clase, solo dentro de un pedido (los jfieldID valen mientras la clase este cargada).
using Layouts = std::unordered_map<jlong, std::vector<FieldRef>>;

// HEAP_OBJECT de o (campos o pagina del arreglo desde `from`). false si la trama no salio. *more = quedaron campos sin
// mandar (mas de 512 desde `from` o el tope de la trama); un arreglo se pagina con su largo y no lo marca.
bool sendObject(jvmtiEnv* ti, JNIEnv* jni, MemReply& rep, jobject o, jlong handle, uint32_t from,
                Layouts* layouts = nullptr, bool* more = nullptr) {
  std::vector<uint8_t> f;
  WireWriter w(f);
  jclass k = jni->GetObjectClass(o);
  std::string sig = classSigOf(ti, k);
  jint hash = 0;
  jlong size = 0;
  ti->GetObjectHashCode(o, &hash);
  ti->GetObjectSize(o, &size);
  size_t maxStr = currentMaxStr();
  uint16_t written = 0;
  uint32_t n = 0;
  size_t nAt = 0, total = 0;
  if (!sig.empty() && sig[0] == '[') {
    auto len = static_cast<uint32_t>(jni->GetArrayLength(static_cast<jarray>(o)));
    n = from < len ? std::min(kArrayPage, len - from) : 0;
    beginHeapObject(w, rep.reqId(), static_cast<uint64_t>(handle), sig, static_cast<uint32_t>(hash),
                    static_cast<uint64_t>(size), len, from, static_cast<uint16_t>(n));
    nAt = f.size() - 2;
    std::string type = sig.substr(1);
    for (uint32_t i = 0; i < n && f.size() < kFrameRoom; i++, written++) {
      w.str("[" + std::to_string(from + i) + "]");
      w.str(type);
      writeElement(ti, jni, w, static_cast<jarray>(o), type[0], static_cast<jsize>(from + i), maxStr);
    }
  } else {
    jlong ct = 0;
    ti->GetTag(k, &ct);
    std::vector<FieldRef> own;
    const std::vector<FieldRef>* fsp = &own;
    if (layouts && classRegistry().idForTag(ct)) {
      auto it = layouts->find(ct);
      if (it == layouts->end()) it = layouts->emplace(ct, orderFields(chainFields(ti, jni, k))).first;
      fsp = &it->second;
    } else {
      own = orderFields(chainFields(ti, jni, k));
    }
    const std::vector<FieldRef>& fs = *fsp;
    total = fs.size();
    n = from < fs.size() ? std::min<uint32_t>(kMaxFields, static_cast<uint32_t>(fs.size()) - from) : 0;
    beginHeapObject(w, rep.reqId(), static_cast<uint64_t>(handle), sig, static_cast<uint32_t>(hash),
                    static_cast<uint64_t>(size), kArrayLenNone, from, static_cast<uint16_t>(n));
    nAt = f.size() - 2;
    for (uint32_t i = 0; i < n && f.size() < kFrameRoom; i++, written++) {
      const FieldRef& fr = fs[from + i];
      w.str(fr.name);
      w.str(fr.sig);
      writeField(ti, jni, w, o, k, fr, maxStr);
    }
    // Cola opcional: clase que declara cada campo (R8 lista el campo renombrado solo en su clase declarante).
    std::vector<std::string> sigs;  // por posicion en la cadena, la real = 0
    std::vector<std::string> owners;
    jclass c = k;
    for (uint32_t i = 0; i < written; i++) {
      uint32_t pos = fs[from + i].owner;
      while (c && sigs.size() <= pos) {
        sigs.push_back(classSigOf(ti, c));
        jclass s = jni->GetSuperclass(c);
        if (c != k) jni->DeleteLocalRef(c);
        c = s;
      }
      owners.push_back(pos < sigs.size() ? sigs[pos] : sig);
    }
    if (c && c != k) jni->DeleteLocalRef(c);
    writeFieldOwners(w, owners);
  }
  patchCount(f, nAt, written);
  w.end();
  jni->DeleteLocalRef(k);
  if (more) *more = written < n || (total && from + n < total);
  return rep.data(f);
}

// Vista de estaticos de k (handle = su tag de clase; tamano = bits de GetClassStatus). Los valores solo si la clase esta
// INITIALIZED: GetStatic<Tipo>Field con los jfieldID de GetClassFields, nunca GetStaticFieldID (correria su <clinit>).
// Pagina desde `from` (tope 512); *more = quedaron estaticos sin mandar.
bool sendClassView(jvmtiEnv* ti, JNIEnv* jni, MemReply& rep, jclass k, jlong tag, uint32_t from = 0, bool* more = nullptr) {
  std::vector<uint8_t> f;
  WireWriter w(f);
  std::string sig = classSigOf(ti, k);
  jint hash = 0, status = 0;
  ti->GetObjectHashCode(k, &hash);
  ti->GetClassStatus(k, &status);
  bool init = (status & JVMTI_CLASS_STATUS_INITIALIZED) != 0;
  std::vector<FieldRef> fs = orderStatics(declaredFields(ti, k));
  auto total = static_cast<uint32_t>(fs.size());
  uint32_t n = from < total ? std::min<uint32_t>(kMaxFields, total - from) : 0;
  beginHeapObject(w, rep.reqId(), static_cast<uint64_t>(tag), sig, static_cast<uint32_t>(hash),
                  static_cast<uint64_t>(static_cast<uint32_t>(status)), kArrayLenStatics, from, static_cast<uint16_t>(n));
  size_t nAt = f.size() - 2;
  size_t maxStr = currentMaxStr();
  uint16_t written = 0;
  for (uint32_t i = 0; i < n && f.size() < kFrameRoom; i++, written++) {
    const FieldRef& fr = fs[from + i];
    w.str(fr.name);
    w.str(fr.sig);
    if (init) writeField(ti, jni, w, nullptr, k, fr, maxStr);
    else w.valueUnreadable();
  }
  patchCount(f, nAt, written);
  w.end();
  if (more) *more = written < n || from + n < total;
  return rep.data(f);
}

// fn(objeto, tag) para cada tag que sigue vivo, de a kChunk, en orden de tag; las referencias se sueltan despues.
template <class Fn>
void forEachTagged(jvmtiEnv* ti, JNIEnv* jni, const std::vector<jlong>& tags, Fn&& fn) {
  for (size_t i = 0; i < tags.size(); i += kChunk) {
    jint n = static_cast<jint>(std::min(kChunk, tags.size() - i)), found = 0;
    jobject* objs = nullptr;
    jlong* got = nullptr;
    if (ti->GetObjectsWithTags(n, tags.data() + i, &found, &objs, &got) != JVMTI_ERROR_NONE) continue;
    std::vector<std::pair<jlong, jobject>> v;
    for (jint k = 0; k < found; k++) v.emplace_back(got[k], objs[k]);
    dealloc(ti, objs);
    dealloc(ti, got);
    std::sort(v.begin(), v.end(), [](const auto& a, const auto& b) { return a.first < b.first; });
    bool stop = false;
    for (auto& p : v) {
      // Un frame por objeto: lo que crea fn (campos, clases, firmas) se suelta enseguida, no crece con el pedido.
      if (!stop && jni->PushLocalFrame(32) != JNI_OK) {  // sin memoria: no seguir con la OOM pendiente
        jni->ExceptionClear();
        stop = true;
      } else if (!stop) {
        struct Pop { JNIEnv* j; ~Pop() { j->PopLocalFrame(nullptr); } } pop{jni};
        stop = !fn(p.second, p.first);
      }
      jni->DeleteLocalRef(p.second);
    }
    if (stop) return;
  }
}

// Recorre las clases cargadas: etiqueta con su id del registro las que no tienen tag (fuera de todo recorrido del heap)
// y, con `want`, junta (referencia local, tag de clase) de las que tienen esa firma (una por classloader).
void scanClasses(jvmtiEnv* ti, JNIEnv* jni, const std::string* want, std::vector<std::pair<jclass, jlong>>* out) {
  jint n = 0;
  jclass* ks = nullptr;
  if (ti->GetLoadedClasses(&n, &ks) != JVMTI_ERROR_NONE || !ks) return;
  ClassRegistry& reg = classRegistry();
  for (jint i = 0; i < n; i++) {
    jclass k = ks[i];
    jlong t = 0;
    ti->GetTag(k, &t);
    std::string sig;
    if (!t) {
      sig = classSigOf(ti, k);
      uint32_t id = sig.empty() ? 0 : reg.add(sig);
      if (id && ti->SetTag(k, reg.tagFor(id)) == JVMTI_ERROR_NONE) t = reg.tagFor(id);
    }
    bool keep = false;
    if (want) {  // con el registro lleno la clase queda sin id: igual se compara por su firma (el llamador lo avisa)
      const std::string* s = reg.idForTag(t) ? reg.sig(reg.idForTag(t)) : nullptr;
      if (!s) {
        if (sig.empty()) sig = classSigOf(ti, k);
        s = &sig;
      }
      keep = *s == *want;
    }
    if (keep) out->emplace_back(k, t);
    else jni->DeleteLocalRef(k);
  }
  dealloc(ti, ks);
}

// --- Callbacks de heap: solo tags y arreglos ya reservados; nada de JNI, JVMTI ni memoria nueva ---

struct HistoCtx {
  HistoAcc acc;
  const ClassRegistry* reg;
  uint64_t deadline, objects = 0, bytes = 0;
  bool aborted = false;
};

jint JNICALL histoCb(jlong classTag, jlong size, jlong*, jint, void* ud) {
  auto* c = static_cast<HistoCtx*>(ud);
  c->acc.add(c->reg->idForTag(classTag), static_cast<uint64_t>(size));
  c->objects++;
  c->bytes += static_cast<uint64_t>(size);
  if ((c->objects & 4095) == 0 && monoNs() > c->deadline) { c->aborted = true; return JVMTI_VISIT_ABORT; }
  return 0;
}

struct FindCtx {
  const TargetSet* targets;
  const ClassRegistry* reg;
  std::vector<jlong>* found;  // capacidad reservada = cap
  std::vector<jlong>* fresh;  // tags puestos por este recorrido (misma capacidad)
  size_t cap;
  uint64_t total = 0, seen = 0, deadline;
  bool aborted = false;
};

jint JNICALL findCb(jlong classTag, jlong, jlong* tagPtr, jint, void* ud) {
  auto* c = static_cast<FindCtx*>(ud);
  if ((++c->seen & 4095) == 0 && monoNs() > c->deadline) { c->aborted = true; return JVMTI_VISIT_ABORT; }
  uint32_t id = c->reg->idForTag(classTag);
  if (!id || !c->targets->has(id)) return 0;
  c->total++;
  if (c->found->size() < c->cap) {
    jlong t = *tagPtr;
    if (!t) {
      t = handleNext();
      *tagPtr = t;
      c->fresh->push_back(t);
    }
    c->found->push_back(t);
  }
  return 0;
}

struct Ref {
  jvmtiHeapReferenceKind kind;
  jlong tag, classTag;
  jint index;
  jmethodID method;
};

struct RefsCtx {
  jlong target;
  Ref* refs;
  size_t cap, n = 0;
  std::vector<jlong>* fresh;  // capacidad reservada = cap
  uint64_t deadline, seen = 0;
  bool aborted = false, more = false;
};

bool classReferrer(jvmtiHeapReferenceKind k) {  // el referente es una clase: ya tiene (o no lleva) tag de clase
  return k == JVMTI_HEAP_REFERENCE_STATIC_FIELD || k == JVMTI_HEAP_REFERENCE_CONSTANT_POOL ||
         k == JVMTI_HEAP_REFERENCE_SUPERCLASS || k == JVMTI_HEAP_REFERENCE_INTERFACE ||
         k == JVMTI_HEAP_REFERENCE_SIGNERS || k == JVMTI_HEAP_REFERENCE_PROTECTION_DOMAIN ||
         k == JVMTI_HEAP_REFERENCE_CLASS_LOADER;
}

jint JNICALL refsCb(jvmtiHeapReferenceKind kind, const jvmtiHeapReferenceInfo* info, jlong, jlong referrerClassTag,
                    jlong, jlong* tagPtr, jlong* referrerTagPtr, jint, void* ud) {
  auto* c = static_cast<RefsCtx*>(ud);
  if ((++c->seen & 4095) == 0 && monoNs() > c->deadline) { c->aborted = true; return JVMTI_VISIT_ABORT; }
  if (*tagPtr != c->target) return JVMTI_VISIT_OBJECTS;
  if (c->n == c->cap) { c->more = true; return JVMTI_VISIT_ABORT; }
  Ref& r = c->refs[c->n++];
  r = Ref{kind, 0, referrerClassTag, -1, nullptr};
  if (referrerTagPtr) {
    jlong t = *referrerTagPtr;
    if (!t && !classReferrer(kind)) {
      t = handleNext();
      *referrerTagPtr = t;
      c->fresh->push_back(t);
    }
    r.tag = t;
  }
  if (info) {
    switch (kind) {
      case JVMTI_HEAP_REFERENCE_FIELD:
      case JVMTI_HEAP_REFERENCE_STATIC_FIELD: r.index = info->field.index; break;
      case JVMTI_HEAP_REFERENCE_ARRAY_ELEMENT: r.index = info->array.index; break;
      case JVMTI_HEAP_REFERENCE_CONSTANT_POOL: r.index = info->constant_pool.index; break;
      case JVMTI_HEAP_REFERENCE_STACK_LOCAL: r.method = info->stack_local.method; break;
      case JVMTI_HEAP_REFERENCE_JNI_LOCAL: r.method = info->jni_local.method; break;
      default: break;
    }
  }
  return JVMTI_VISIT_OBJECTS;
}

// --- Busqueda de texto: callbacks de primitivos de IterateThroughHeap y de un salto de FollowReferences ---

struct TextCtx {
  Needle* needle;  // deadlineNs se fija al empezar lo nuevo de la pagina
  HitTable* hits;
  std::vector<jlong>* fresh;  // capacidad reservada = la de la tabla
  TextWalk walk;  // after: se saltan los objetos de paginas anteriores; scannedTo para continuar
  bool timedOut = false, full = false, armed = false;
};

jint textRecord(TextCtx* c, jlong* tagPtr, uint8_t kind, int32_t pos, int32_t len, uint8_t enc) {
  jlong t = *tagPtr;
  bool isNew = t == 0;
  if (isNew) t = handleNext();
  if (!c->hits->add(TextHit{t, kind, pos, len, enc, c->walk.cur.visited})) {
    c->full = true;
    return JVMTI_VISIT_ABORT;
  }
  if (isNew) {
    *tagPtr = t;
    c->fresh->push_back(t);
  }
  return 0;
}

// ART llama a heap_iteration_callback sin comprobar que no sea nulo (SIGSEGV, probado en Android 15): hace falta uno,
// aunque solo sirva de reloj. Se llama por cada objeto; los de texto se miran en los callbacks de primitivos.
jint JNICALL textObjCb(jlong, jlong, jlong*, jint, void* ud) {
  auto* c = static_cast<TextCtx*>(ud);
  WalkStep st = c->walk.onObject(monoNs, kTextWalkBudgetNs);
  if (st == WalkStep::Skip) return 0;  // ya visto en otra pagina: ni mira ni gasta el plazo de esta
  if (st == WalkStep::Abort) { c->timedOut = true; return JVMTI_VISIT_ABORT; }
  if (!c->armed) { c->armed = true; c->needle->deadlineNs = c->walk.deadline; }  // tambien dentro de los arreglos grandes
  if (c->needle->expired) { c->timedOut = true; return JVMTI_VISIT_ABORT; }
  return 0;
}

jint JNICALL textStringCb(jlong, jlong, jlong* tagPtr, const jchar* v, jint n, void* ud) {
  auto* c = static_cast<TextCtx*>(ud);
  if (c->walk.cur.skipping()) return 0;
  int32_t p = findInChars(*c->needle, v, static_cast<size_t>(n));
  if (c->needle->expired) { c->timedOut = true; return JVMTI_VISIT_ABORT; }
  return p < 0 ? 0 : textRecord(c, tagPtr, 0, p, static_cast<int32_t>(c->needle->u16.size()), kEncUtf16);
}

jint JNICALL textArrayCb(jlong, jlong, jlong* tagPtr, jint n, jvmtiPrimitiveType type, const void* el, void* ud) {
  auto* c = static_cast<TextCtx*>(ud);
  if (c->walk.cur.skipping()) return 0;
  if (type == JVMTI_PRIMITIVE_TYPE_CHAR && (c->needle->where & WHERE_CHARS)) {
    int32_t p = findInChars(*c->needle, static_cast<const uint16_t*>(el), static_cast<size_t>(n));
    if (c->needle->expired) { c->timedOut = true; return JVMTI_VISIT_ABORT; }
    return p < 0 ? 0 : textRecord(c, tagPtr, 1, p, static_cast<int32_t>(c->needle->u16.size()), kEncUtf16);
  }
  if (type == JVMTI_PRIMITIVE_TYPE_BYTE && (c->needle->where & WHERE_BYTES)) {
    uint8_t enc;
    int32_t len;
    int32_t p = findInBytesEnc(*c->needle, static_cast<const uint8_t*>(el), static_cast<size_t>(n), &enc, &len);
    if (c->needle->expired) { c->timedOut = true; return JVMTI_VISIT_ABORT; }
    return p < 0 ? 0 : textRecord(c, tagPtr, 2, p, len, enc);
  }
  return 0;
}

struct TextRefsCtx {
  const HitTable* hits;
  HitRefs* refs;
  std::vector<jlong>* fresh;  // capacidad reservada = hits * perHit
  uint64_t deadline, seen = 0;
  bool aborted = false;
};

jint JNICALL textRefsCb(jvmtiHeapReferenceKind kind, const jvmtiHeapReferenceInfo* info, jlong, jlong, jlong,
                        jlong* tagPtr, jlong* referrerTagPtr, jint, void* ud) {
  auto* c = static_cast<TextRefsCtx*>(ud);
  if ((++c->seen & 4095) == 0 && monoNs() > c->deadline) { c->aborted = true; return JVMTI_VISIT_ABORT; }
  if (*tagPtr == 0) return JVMTI_VISIT_OBJECTS;
  int32_t h = c->hits->indexOfTag(*tagPtr);
  if (h < 0) return JVMTI_VISIT_OBJECTS;
  jlong rt = 0;
  if (referrerTagPtr) {
    rt = *referrerTagPtr;
    if (!rt && !classReferrer(kind) && c->refs->count(static_cast<size_t>(h)) < c->refs->perHit()) {
      rt = handleNext();
      *referrerTagPtr = rt;
      c->fresh->push_back(rt);
    }
  }
  int32_t idx = -1;
  jmethodID method = nullptr;
  if (info) {
    switch (kind) {
      case JVMTI_HEAP_REFERENCE_FIELD:
      case JVMTI_HEAP_REFERENCE_STATIC_FIELD: idx = info->field.index; break;
      case JVMTI_HEAP_REFERENCE_ARRAY_ELEMENT: idx = info->array.index; break;
      case JVMTI_HEAP_REFERENCE_CONSTANT_POOL: idx = info->constant_pool.index; break;
      case JVMTI_HEAP_REFERENCE_STACK_LOCAL: method = info->stack_local.method; break;
      case JVMTI_HEAP_REFERENCE_JNI_LOCAL: method = info->jni_local.method; break;
      default: break;
    }
  }
  c->refs->add(static_cast<size_t>(h), static_cast<uint8_t>(kind), rt, idx, method);
  return JVMTI_VISIT_OBJECTS;
}

// "com.x.Clase.metodo" de un metodo (vía de una raiz de pila).
std::string methodText(jvmtiEnv* ti, JNIEnv* jni, jmethodID m) {
  if (!m) return {};
  char* name = nullptr;
  jclass k = nullptr;
  std::string r;
  if (ti->GetMethodDeclaringClass(m, &k) == JVMTI_ERROR_NONE && k) {
    std::string s = classSigOf(ti, k);
    jni->DeleteLocalRef(k);
    if (s.size() > 2 && s[0] == 'L') s = s.substr(1, s.size() - 2);
    std::replace(s.begin(), s.end(), '/', '.');
    r = s;
  }
  if (ti->GetMethodName(m, &name, nullptr, nullptr) == JVMTI_ERROR_NONE && name) r += "." + std::string(name);
  dealloc(ti, name);
  return r;
}

}  // namespace

void heapHisto(jvmtiEnv* ti, JNIEnv* jni, const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  scanClasses(ti, jni, nullptr, nullptr);
  ClassRegistry& reg = classRegistry();
  HistoCtx ctx;
  ctx.reg = &reg;
  ctx.acc.reset(reg.size());
  jvmtiHeapCallbacks cb{};
  cb.heap_iteration_callback = histoCb;
  uint64_t t0 = monoNs();
  ctx.deadline = t0 + kWalkBudgetNs;
  jvmtiError e = ti->IterateThroughHeap(0, nullptr, &cb, &ctx);
  uint64_t pause = monoNs() - t0;
  if (e != JVMTI_ERROR_NONE) { rep.status(4, 0, pause, jvmtiErr("IterateThroughHeap", e)); return; }
  if (ctx.aborted) { rep.status(5, 0, pause, "tiempo agotado (4 s): histograma incompleto"); return; }
  size_t top = c.top ? std::min(c.top, kHistoTopMax) : kHistoTopDefault;
  auto rows = ctx.acc.top(top, reg);
  std::vector<uint8_t> f;
  WireWriter w(f);
  w.begin(MSG_HEAP_HISTO_RESULT);
  w.u32(c.reqId);
  w.u64(pause);
  w.u64(ctx.objects);
  w.u64(ctx.bytes);
  w.u16(0);
  size_t nAt = f.size() - 2;
  uint16_t n = 0;
  for (const auto& r : rows) {
    if (f.size() > kFrameRoom) break;
    w.str(histoSig(std::get<0>(r), reg));
    w.u64(std::get<1>(r));
    w.u64(std::get<2>(r));
    n++;
  }
  patchCount(f, nAt, n);
  w.end();
  rep.final(f);
}

void heapFind(jvmtiEnv* ti, JNIEnv* jni, const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  if (c.flags & FIND_CLASSES) {
    if (c.flags != FIND_CLASSES) rep.status(6, 0, 0, "la bandera 8 (clases) no se combina con otras");
    else classViews(ti, jni, c);
    return;
  }
  if (c.flags & FIND_TEXT) {
    if (c.flags != FIND_TEXT || !c.classSig.empty()) rep.status(6, 0, 0, "la bandera 4 (texto) no se combina con otras ni con una clase");
    else heapTextSearch(ti, jni, c);
    return;
  }
  if (c.classSig.empty()) { rep.status(6, 0, 0, "falta la clase"); return; }
  std::vector<std::pair<jclass, jlong>> named;
  scanClasses(ti, jni, &c.classSig, &named);
  if (named.empty()) { rep.status(3, 0, 0, "no existe: ninguna clase cargada con esa firma"); return; }
  ClassRegistry& reg = classRegistry();
  TargetSet targets;
  bool untagged = false;  // alguna clase con esa firma quedo sin id (registro lleno): sus instancias no se buscan
  for (const auto& p : named) {
    if (reg.idForTag(p.second)) targets.set(reg.idForTag(p.second));
    else untagged = true;
  }
  if (targets.empty()) { rep.status(5, 0, 0, kRegistryFull); return; }
  if (c.flags & FIND_SUB) {  // subclases e implementaciones: IsAssignableFrom antes del recorrido
    jint n = 0;
    jclass* ks = nullptr;
    if (ti->GetLoadedClasses(&n, &ks) == JVMTI_ERROR_NONE && ks) {
      for (jint i = 0; i < n; i++) {
        jlong t = 0;
        ti->GetTag(ks[i], &t);
        uint32_t id = reg.idForTag(t);
        if (id && !targets.has(id))
          for (const auto& p : named)
            if (jni->IsAssignableFrom(ks[i], p.first)) { targets.set(id); break; }
        jni->DeleteLocalRef(ks[i]);
      }
      dealloc(ti, ks);
    }
  }
  bool byHash = (c.flags & FIND_HASH) != 0;
  uint32_t max = c.max ? c.max : kFindDefault;
  size_t room = handlesRoom();
  size_t cap = std::min<size_t>(byHash ? kHashCandidates : max, room);
  if (!cap) { rep.status(5, 0, 0, kHandlesFull); return; }
  std::vector<jlong> found, fresh;
  found.reserve(cap);
  fresh.reserve(cap);
  FindCtx ctx{&targets, &reg, &found, &fresh, cap};
  jvmtiHeapCallbacks cb{};
  cb.heap_iteration_callback = findCb;
  uint64_t t0 = monoNs();
  ctx.deadline = t0 + kWalkBudgetNs;
  jvmtiError e = ti->IterateThroughHeap(0, nullptr, &cb, &ctx);
  uint64_t pause = monoNs() - t0;
  std::sort(fresh.begin(), fresh.end());
  auto isFresh = [&](jlong t) { return std::binary_search(fresh.begin(), fresh.end(), t); };
  uint64_t total = ctx.total;
  bool more = ctx.aborted || total > found.size();
  if (byHash) {  // GetObjectHashCode fuera del recorrido; los candidatos que no coinciden se desetiquetan
    std::vector<jlong> keep;
    total = 0;
    forEachTagged(ti, jni, found, [&](jobject o, jlong t) {
      jint h = 0;
      bool match = ti->GetObjectHashCode(o, &h) == JVMTI_ERROR_NONE && static_cast<uint32_t>(h) == c.hash;
      if (match) total++;
      if (match && keep.size() < max) keep.push_back(t);
      else if (isFresh(t)) ti->SetTag(o, 0);
      return true;
    });
    more = more || total > keep.size();
    std::sort(keep.begin(), keep.end());
    std::vector<jlong> kept;
    for (jlong t : fresh) if (std::binary_search(keep.begin(), keep.end(), t)) kept.push_back(t);
    fresh.swap(kept);
    found.swap(keep);
  }
  for (jlong t : fresh) handlesNote(t, c.gen);
  if (e != JVMTI_ERROR_NONE) { rep.status(4, 0, pause, jvmtiErr("IterateThroughHeap", e)); return; }
  std::sort(found.begin(), found.end());
  Layouts layouts;  // un orderFields por clase en todo el pedido
  uint64_t sendDeadline = monoNs() + kSendBudgetNs;
  bool late = false;
  forEachTagged(ti, jni, found, [&](jobject o, jlong t) {
    if (monoNs() > sendDeadline) { late = true; return false; }
    return isClassHandle(static_cast<uint64_t>(t)) ? sendClassView(ti, jni, rep, static_cast<jclass>(o), t)
                                                    : sendObject(ti, jni, rep, o, t, 0, &layouts);
  });
  uint32_t count = static_cast<uint32_t>(std::min<uint64_t>(total, 0xFFFFFFFFu));
  if (late) rep.status(5, count, pause, "tiempo agotado (20 s) al enviar los objetos: pide menos (max)");
  else if (untagged) rep.status(5, count, pause, kRegistryFull);
  else if (more) rep.status(5, count, pause, ctx.aborted ? "tiempo agotado (4 s): hay más" : "hay más que el máximo pedido");
  else rep.status(0, count, pause, "ok");
}

namespace {

constexpr uint32_t kTextDefault = 100, kTextMax = 1000, kExcerptBefore = 48, kExcerptLen = 400;
constexpr const char* kTextSig[] = {"Ljava/lang/String;", "[C", "[B"};
constexpr const char* kEncName[] = {"utf8", "utf16le", "utf16be", "utf16", "raw"};

struct RefOut {
  std::string sig, via;
  jint hash = 0;
};

// HEAP_OBJECT de una coincidencia (ventana de kExcerptLen unidades que arranca kExcerptBefore antes de pos; desde =
// su inicio) y despues su HEAP_REFS. false si alguna trama no salio.
bool sendTextHit(jvmtiEnv* ti, JNIEnv* jni, MemReply& rep, jobject o, const TextHit& h, const HitRefs& refs, size_t hi,
                 const std::vector<RefOut>& outs, bool refsCut) {
  std::vector<uint8_t> f;
  WireWriter w(f);
  jint hash = 0;
  jlong size = 0;
  ti->GetObjectHashCode(o, &hash);
  ti->GetObjectSize(o, &size);
  bool isString = h.kind == 0;
  jsize total = isString ? jni->GetStringLength(static_cast<jstring>(o)) : jni->GetArrayLength(static_cast<jarray>(o));
  jsize from = std::min<jsize>(h.pos > static_cast<int32_t>(kExcerptBefore) ? h.pos - kExcerptBefore : 0, total);
  jsize len = std::min<jsize>(total - from, kExcerptLen);
  beginHeapObject(w, rep.reqId(), static_cast<uint64_t>(h.tag), kTextSig[h.kind], static_cast<uint32_t>(hash),
                  static_cast<uint64_t>(size), isString ? kArrayLenNone : static_cast<uint32_t>(total),
                  static_cast<uint32_t>(from), 4);
  if (h.kind == 2) {
    std::vector<jbyte> b(static_cast<size_t>(len));
    if (len) jni->GetByteArrayRegion(static_cast<jbyteArray>(o), from, len, b.data());
    w.str("(bytes)");
    w.str("[B");
    // totalLen = lo que queda del arreglo desde `from`: si es mas que el extracto, valueBytes marca truncated
    w.valueBytes(reinterpret_cast<const uint8_t*>(b.data()), static_cast<size_t>(total - from), static_cast<size_t>(len));
  } else {
    std::vector<jchar> c(static_cast<size_t>(len));
    if (len) {
      if (isString) jni->GetStringRegion(static_cast<jstring>(o), from, len, c.data());
      else jni->GetCharArrayRegion(static_cast<jcharArray>(o), from, len, c.data());
    }
    std::string u8;
    appendMutf8(u8, c.data(), c.size());
    bool cut = from + len < total;
    size_t mx = currentMaxStr();
    if (u8.size() > mx) {  // sin partir un caracter, como valueString
      size_t k = mx;
      while (k > 0 && (static_cast<uint8_t>(u8[k]) & 0xC0) == 0x80) k--;
      u8.resize(k);
      cut = true;
    }
    w.str("(texto)");
    w.str("Ljava/lang/String;");
    w.u8(8);
    w.u8(cut ? 1 : 0);
    w.str(u8);
  }
  if (jni->ExceptionCheck()) jni->ExceptionClear();
  w.str("(posición)");
  w.str("I");
  w.valueInt(h.pos);
  w.str("(codificación)");
  w.str("Ljava/lang/String;");
  w.valueString(kEncName[h.enc], 16);
  w.str("(largo)");
  w.str("I");
  w.valueInt(h.len);
  w.end();
  if (!rep.data(f)) return false;
  f.clear();
  WireWriter r(f);
  r.begin(MSG_HEAP_REFS);
  r.u32(rep.reqId());
  r.u8(refs.overflow(hi) || refsCut ? 5 : 0);  // 5 = no entraron todos los retenedores
  r.u16(static_cast<uint16_t>(refs.count(hi)));
  for (size_t i = 0; i < refs.count(hi); i++) {
    const HitRef& e = refs.at(hi, i);
    const RefOut& out = outs[hi * refs.perHit() + i];
    auto k = static_cast<jvmtiHeapReferenceKind>(e.kind);
    r.u8(refKind(k));
    r.u64(static_cast<uint64_t>(refHasReferrer(k) ? e.referrer : 0));
    r.str(out.sig);
    r.u32(static_cast<uint32_t>(out.hash));
    r.str(out.via);
  }
  r.end();
  return rep.data(f);
}

}  // namespace

void heapTextSearch(jvmtiEnv* ti, JNIEnv* jni, const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  Needle nd;
  std::string err;
  if (!prepareNeedle(c, nd, err)) { rep.status(6, 0, 0, err); return; }
  // Cada coincidencia puede etiquetar hasta 8 retenedores: 9 handles por coincidencia en el peor caso.
  size_t maxHits = std::min<size_t>({c.max ? c.max : kTextDefault, kTextMax, handlesRoom() / 9});
  if (!maxHits) { rep.status(5, 0, 0, kHandlesFull); return; }
  HitTable hits(maxHits);
  std::vector<jlong> fresh;
  fresh.reserve(maxHits);
  TextCtx ctx{&nd, &hits, &fresh};
  ctx.walk.cur.from = c.hash;  // HEAP_FIND texto: el campo hash (sin uso con la bandera 4) lleva `after`
  jvmtiHeapCallbacks cb{};
  cb.heap_iteration_callback = textObjCb;
  if (nd.where & WHERE_STRING) cb.string_primitive_value_callback = textStringCb;
  if (nd.where & (WHERE_CHARS | WHERE_BYTES)) cb.array_primitive_value_callback = textArrayCb;
  uint64_t t0 = monoNs();
  ctx.walk.begin(t0, kTextSkipBudgetNs);
  jvmtiError e = ti->IterateThroughHeap(0, nullptr, &cb, &ctx);
  uint64_t pause = monoNs() - t0;
  for (jlong t : fresh) handlesNote(t, c.gen);
  if (e != JVMTI_ERROR_NONE) { rep.status(4, 0, pause, jvmtiErr("IterateThroughHeap", e)); return; }
  auto count = static_cast<uint32_t>(hits.size());
  bool cutWalk = ctx.timedOut || ctx.full;
  const char* cutMsg = ctx.timedOut ? "tiempo agotado (8 s): sigue con after = scannedTo" : "hay más coincidencias que el máximo pedido: sigue con after = scannedTo";
  // scannedTo solo si el recorrido se cortó (plazo o tabla llena); un recorrido completo no lleva cola
  // Sin progreso: (a) ni saltar lo ya visto cupo en su plazo -> sin cursor, el cliente para; (b) un solo objeto nuevo no entra
  // en el plazo -> se salta (cursor = from + 1) para no repetirlo para siempre.
  uint64_t sc = ctx.walk.cur.scannedTo();
  bool skipStalled = cutWalk && ctx.walk.cur.skipping();
  if (cutWalk && !skipStalled && sc <= ctx.walk.cur.from) sc = ctx.walk.cur.from + 1;
  uint32_t cursor = cutWalk && !skipStalled ? static_cast<uint32_t>(std::min<uint64_t>(sc, 0xFFFFFFFFu)) : 0;
  if (skipStalled) cutMsg = "tiempo agotado saltando lo ya recorrido: no se pudo avanzar (repite sin after o con un after menor)";
  if (hits.size() == 0) {
    if (cutWalk) rep.status(5, 0, pause, cutMsg, cursor); else rep.status(0, 0, pause, "ok");
    return;
  }
  hits.sortByTag();
  // Un unico FollowReferences anota quién referencia cada coincidencia. Las clases cargadas se fijan con referencias
  // locales durante el recorrido (ART no reporta como raices las de los classloaders de la app), como en objReferrers.
  scanClasses(ti, jni, nullptr, nullptr);
  HitRefs refs(hits.size());
  std::vector<jlong> fresh2;
  fresh2.reserve(hits.size() * refs.perHit());
  TextRefsCtx rctx{&hits, &refs, &fresh2};
  jvmtiHeapCallbacks rcb{};
  rcb.heap_reference_callback = textRefsCb;
  jint nk = 0;
  jclass* ks = nullptr;
  if (ti->GetLoadedClasses(&nk, &ks) != JVMTI_ERROR_NONE) { nk = 0; ks = nullptr; }
  uint64_t t1 = monoNs();
  rctx.deadline = t1 + kRefsBudgetNs;
  e = ti->FollowReferences(0, nullptr, nullptr, &rcb, &rctx);
  uint64_t pause2 = monoNs() - t1;
  for (jint i = 0; i < nk; i++) jni->DeleteLocalRef(ks[i]);
  dealloc(ti, ks);
  for (jlong t : fresh2) handlesNote(t, c.gen);
  __android_log_print(ANDROID_LOG_INFO, "inspector", "texto: %u coincidencias, IterateThroughHeap %llu ms + FollowReferences %llu ms (%d)%s%s",
                      count, static_cast<unsigned long long>(pause / 1000000), static_cast<unsigned long long>(pause2 / 1000000), e,
                      ctx.timedOut ? ", tiempo agotado" : "", rctx.aborted ? ", refs: tiempo agotado" : "");
  pause += pause2;
  bool refsFailed = e != JVMTI_ERROR_NONE;
  if (refsFailed) refs = HitRefs(hits.size());  // las coincidencias se mandan igual, sin retenedores (HEAP_REFS status 5)

  // Hash, firma y via de cada retenedor: una pasada de GetObjectsWithTags sobre los tags distintos.
  std::vector<RefOut> outs(hits.size() * refs.perHit());
  std::unordered_map<jlong, std::vector<size_t>> byTag;  // tag del retenedor -> posiciones en outs
  for (size_t i = 0; i < hits.size(); i++)
    for (size_t j = 0; j < refs.count(i); j++) {
      const HitRef& r = refs.at(i, j);
      if (refHasReferrer(static_cast<jvmtiHeapReferenceKind>(r.kind)) && r.referrer) byTag[r.referrer].push_back(i * refs.perHit() + j);
    }
  std::vector<jlong> rtags;
  for (const auto& kv : byTag) rtags.push_back(kv.first);
  std::sort(rtags.begin(), rtags.end());
  forEachTagged(ti, jni, rtags, [&](jobject ref, jlong t) {
    jclass k = isClassHandle(static_cast<uint64_t>(t)) ? static_cast<jclass>(ref) : jni->GetObjectClass(ref);
    std::string sig = classSigOf(ti, k);
    jint h = 0;
    ti->GetObjectHashCode(ref, &h);
    std::vector<ClassFields> chain;
    uint32_t ifc = 0;
    int chainKind = -1;
    for (size_t pos : byTag[t]) {
      const HitRef& r = refs.at(pos / refs.perHit(), pos % refs.perHit());
      RefOut& o = outs[pos];
      o.sig = sig;
      o.hash = h;
      if (r.kind == JVMTI_HEAP_REFERENCE_ARRAY_ELEMENT) { o.via = "[" + std::to_string(r.index) + "]"; continue; }
      if (r.kind == JVMTI_HEAP_REFERENCE_FIELD || r.kind == JVMTI_HEAP_REFERENCE_STATIC_FIELD) {
        if (chainKind != r.kind) {
          jclass kk = r.kind == JVMTI_HEAP_REFERENCE_STATIC_FIELD ? static_cast<jclass>(ref)
                    : (isClassHandle(static_cast<uint64_t>(t)) ? jni->GetObjectClass(ref) : k);
          chain = chainFields(ti, jni, kk);
          ifc = interfaceFieldCount(ti, jni, kk);
          chainKind = r.kind;
        }
        o.via = jvmtiFieldName(chain, ifc, r.index);
      }
      if (o.via.empty() && r.index >= 0) o.via = "campo #" + std::to_string(r.index);
    }
    return true;
  });

  for (size_t i = 0; i < hits.size(); i++)  // raices de pila / JNI local: la via es el metodo
    for (size_t j = 0; j < refs.count(i); j++)
      if (refs.at(i, j).method) outs[i * refs.perHit() + j].via = methodText(ti, jni, refs.at(i, j).method);

  // Los pares HEAP_OBJECT + HEAP_REFS, en orden de tag; al primer envio rechazado no sale nada mas (MemReply).
  std::vector<jlong> htags;
  for (size_t i = 0; i < hits.size(); i++) htags.push_back(hits.at(i).tag);
  uint64_t sendDeadline = monoNs() + kSendBudgetNs;
  bool late = false;
  // hits va ordenado por tag = orden del recorrido: seguir tras el ultimo enviado (los recogidos por el GC entre medio no se visitan)
  size_t sentN = 0;
  forEachTagged(ti, jni, htags, [&](jobject o, jlong t) {
    if (monoNs() > sendDeadline) { late = true; return false; }
    auto hi = static_cast<size_t>(hits.indexOfTag(t));
    bool ok = sendTextHit(ti, jni, rep, o, hits.at(hi), refs, hi, outs, rctx.aborted || refsFailed);
    if (ok) sentN = hi + 1;
    return ok;
  });
  if (late && sentN < hits.size()) cursor = static_cast<uint32_t>(std::min<uint64_t>(hits.at(sentN).at - 1, 0xFFFFFFFFu));
  if (late) rep.status(5, count, pause, "tiempo agotado (20 s) al enviar las coincidencias: sigue con after = scannedTo", late && sentN < hits.size() ? cursor : 0);
  else if (cutWalk) rep.status(5, count, pause, cutMsg, cursor);
  else if (refsFailed) rep.status(0, count, pause, jvmtiErr("FollowReferences", e) + ": coincidencias sin retenedores (cada HEAP_REFS lleva 5)");
  else if (rctx.aborted) rep.status(0, count, pause, "tiempo agotado (4 s) buscando retenedores: pueden faltar (cada HEAP_REFS lleva 5)");
  else rep.status(0, count, pause, "ok");
}

void classViews(jvmtiEnv* ti, JNIEnv* jni, const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  std::vector<std::pair<jclass, jlong>> named;
  scanClasses(ti, jni, &c.classSig, &named);
  if (named.empty()) { rep.status(3, 0, 0, "no existe: ninguna clase cargada con esa firma"); return; }
  uint32_t n = 0;
  bool more = false, untagged = false;
  for (const auto& p : named) {
    if (!classRegistry().idForTag(p.second)) { untagged = true; continue; }  // sin tag de clase no hay handle
    if (jni->PushLocalFrame(32) != JNI_OK) { jni->ExceptionClear(); break; }
    bool m = false, ok = sendClassView(ti, jni, rep, p.first, p.second, c.from, &m);
    jni->PopLocalFrame(nullptr);
    if (!ok) break;
    more = more || m;
    n++;
  }
  if (untagged && !n) rep.status(5, 0, 0, kRegistryFull);
  else if (untagged) rep.status(5, n, 0, kRegistryFull);
  else if (more) rep.status(5, n, 0, "hay más estáticos: pide desde un índice mayor");
  else rep.status(0, n, 0, "ok");
}

void objOpen(jvmtiEnv* ti, JNIEnv* jni, const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  auto handle = static_cast<jlong>(c.handle);
  jobject o = objectForTag(ti, jni, handle);
  if (!o) { rep.status(3, 0, 0, "el objeto ya no existe (GC): fíjalo con pin o con call --pin"); return; }
  bool cls = isClassHandle(c.handle);
  auto close = [&](bool more) {
    if (more) rep.status(5, 1, 0, "hay más campos: pide desde un índice mayor");
    else rep.status(0, 1, 0, "ok");
  };
  bool more = false;
  if (c.index == kIndexSelf) {
    if (cls) sendClassView(ti, jni, rep, static_cast<jclass>(o), handle, c.from, &more);
    else sendObject(ti, jni, rep, o, handle, c.from, nullptr, &more);
    close(more);
    return;
  }
  jobject child = nullptr;
  if (cls) {
    auto k = static_cast<jclass>(o);
    std::vector<FieldRef> fs = orderStatics(declaredFields(ti, k));
    if (c.index >= fs.size()) { rep.status(6, 0, 0, "índice fuera de rango"); return; }
    const FieldRef& fr = fs[c.index];
    if (fr.sig[0] != 'L' && fr.sig[0] != '[') { rep.status(6, 0, 0, "un primitivo no se abre"); return; }
    jint st = 0;
    ti->GetClassStatus(k, &st);
    if (!(st & JVMTI_CLASS_STATUS_INITIALIZED)) { rep.status(6, 0, 0, "clase sin inicializar"); return; }
    child = jni->GetStaticObjectField(k, reinterpret_cast<jfieldID>(fr.id));
  } else {
    jclass k = jni->GetObjectClass(o);
    std::string sig = classSigOf(ti, k);
    if (!sig.empty() && sig[0] == '[') {
      if (sig[1] != 'L' && sig[1] != '[') { rep.status(6, 0, 0, "un primitivo no se abre"); return; }
      if (c.index >= static_cast<uint32_t>(jni->GetArrayLength(static_cast<jarray>(o)))) {
        rep.status(6, 0, 0, "índice fuera de rango");
        return;
      }
      child = jni->GetObjectArrayElement(static_cast<jobjectArray>(o), static_cast<jsize>(c.index));
    } else {
      std::vector<FieldRef> fs = orderFields(chainFields(ti, jni, k));
      if (c.index >= fs.size()) { rep.status(6, 0, 0, "índice fuera de rango"); return; }
      const FieldRef& fr = fs[c.index];
      if (fr.sig[0] != 'L' && fr.sig[0] != '[') { rep.status(6, 0, 0, "un primitivo no se abre"); return; }
      child = jni->GetObjectField(o, reinterpret_cast<jfieldID>(fr.id));
    }
  }
  if (jni->ExceptionCheck()) { jni->ExceptionClear(); child = nullptr; }
  if (!child) { rep.status(6, 0, 0, "null no se abre"); return; }
  if (isString(jni, child)) { rep.status(6, 0, 0, "un String no se abre"); return; }
  const char* why = nullptr;
  jlong h = handleFor(ti, jni, child, c.gen, &why);
  if (!h) { rep.status(5, 0, 0, why ? why : kHandlesFull); return; }
  if (isClassHandle(static_cast<uint64_t>(h))) sendClassView(ti, jni, rep, static_cast<jclass>(child), h, c.from, &more);
  else sendObject(ti, jni, rep, child, h, c.from, nullptr, &more);
  close(more);
}

namespace {
constexpr uint32_t kHandleReadMax = 16 * 1024;  // tope de len de un trozo de read (cabe en la respuesta sin recorte)

// Tamano en bytes de un elemento de arreglo primitivo; 0 si no es primitivo.
uint32_t primElemSize(char comp) {
  switch (comp) {
    case 'Z': case 'B': return 1;
    case 'C': case 'S': return 2;
    case 'I': case 'F': return 4;
    case 'J': case 'D': return 8;
    default: return 0;
  }
}

void writeHandleBytes(MemReply& rep, uint32_t reqId, uint8_t kind, uint64_t total, uint64_t off, const std::vector<uint8_t>& b) {
  std::vector<uint8_t> f;
  f.reserve(b.size() + 32);
  WireWriter w(f);
  w.begin(MSG_HANDLE_BYTES); w.u32(reqId); w.u8(kind); w.u64(total); w.u32(static_cast<uint32_t>(off));
  w.u32(static_cast<uint32_t>(b.size()));
  for (uint8_t x : b) w.u8(x);
  w.end();
  rep.final(f);
}
}  // namespace

// CMD_HANDLE_READ: trozo [off, off+len) de un String (utf-8), byte[], char[] (utf-16le) o arreglo primitivo (le crudo),
// con el total en bytes; sin el recorte de 8 KB (len <= kHandleReadMax). Solo lectura (GetPrimitiveArrayCritical: solo
// memcpy dentro de la seccion critica, nada de JNI/JVMTI).
void handleRead(jvmtiEnv* ti, JNIEnv* jni, const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  uint32_t len = c.max;
  if (len == 0 || len > kHandleReadMax) { rep.status(6, 0, 0, "largo fuera de rango (1..16384)"); return; }
  jobject o = objectForTag(ti, jni, static_cast<jlong>(c.handle));
  if (!o) { rep.status(3, 0, 0, "no existe: el recolector ya lo liberó (fíjalo con pin o con call --pin)"); return; }
  uint64_t off = c.from;
  if (isString(jni, o)) {
    auto s = static_cast<jstring>(o);
    jsize n16 = jni->GetStringLength(s);
    const jchar* u = jni->GetStringChars(s, nullptr);  // UTF-16; re-codificamos a UTF-8 estandar (no el modificado de GetStringUTFChars)
    if (!u) { rep.status(4, 0, 0, "no se pudo leer la cadena"); return; }
    std::string utf8;
    utf8.reserve(static_cast<size_t>(n16));
    appendUtf8Std(utf8, reinterpret_cast<const uint16_t*>(u), static_cast<size_t>(n16));
    jni->ReleaseStringChars(s, u);
    auto total = static_cast<uint64_t>(utf8.size());
    std::vector<uint8_t> out;
    if (off < total) {
      size_t n = static_cast<size_t>(std::min<uint64_t>(len, total - off));
      out.assign(reinterpret_cast<const uint8_t*>(utf8.data()) + off, reinterpret_cast<const uint8_t*>(utf8.data()) + off + n);
    }
    writeHandleBytes(rep, c.reqId, 0, total, off, out);
    return;
  }
  jclass k = jni->GetObjectClass(o);
  std::string sig = classSigOf(ti, k);
  jni->DeleteLocalRef(k);
  uint32_t elemSize = sig.size() >= 2 && sig[0] == '[' ? primElemSize(sig[1]) : 0;
  if (elemSize == 0) { rep.status(6, 0, 0, "solo se puede leer un String, byte[], char[] o un arreglo primitivo"); return; }
  uint8_t kind = sig[1] == 'B' ? 1 : sig[1] == 'C' ? 2 : 3;
  auto alen = static_cast<uint64_t>(static_cast<uint32_t>(jni->GetArrayLength(static_cast<jarray>(o))));
  uint64_t total = alen * elemSize;
  std::vector<uint8_t> out;
  if (off < total) {
    size_t n = static_cast<size_t>(std::min<uint64_t>(len, total - off));
    out.resize(n);
    void* data = jni->GetPrimitiveArrayCritical(static_cast<jarray>(o), nullptr);
    if (!data) { rep.status(4, 0, 0, "no se pudo leer el arreglo"); return; }
    std::memcpy(out.data(), reinterpret_cast<const uint8_t*>(data) + off, n);
    jni->ReleasePrimitiveArrayCritical(static_cast<jarray>(o), data, JNI_ABORT);
  }
  writeHandleBytes(rep, c.reqId, kind, total, off, out);
}

void objReferrers(jvmtiEnv* ti, JNIEnv* jni, const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  if (isClassHandle(c.handle)) {
    rep.status(6, 0, 0, "retenido por de una clase: no disponible (ART no informa quién referencia un objeto Class)");
    return;
  }
  auto target = static_cast<jlong>(c.handle);
  jobject o = objectForTag(ti, jni, target);
  if (!o) { rep.status(3, 0, 0, "no existe: el recolector ya lo liberó"); return; }
  jni->DeleteLocalRef(o);  // ninguna referencia nuestra durante el recorrido (seria una raiz mas)
  scanClasses(ti, jni, nullptr, nullptr);  // los referentes que son clases ya tienen su tag de clase
  size_t cap = std::min<size_t>(c.max ? std::min(c.max, kRefsMax) : kRefsDefault, handlesRoom());
  if (!cap) { rep.status(5, 0, 0, kHandlesFull); return; }
  std::vector<Ref> refs(cap);
  std::vector<jlong> fresh;
  fresh.reserve(cap);
  RefsCtx ctx{target, refs.data(), cap, 0, &fresh};
  jvmtiHeapCallbacks cb{};
  cb.heap_reference_callback = refsCb;
  // ART no reporta como raices las clases de los classloaders de la app (su tabla de clases es nativa): sin esto, sus
  // estaticos y todo lo que cuelga de ellos (Cache.INSTANCIA -> ... -> Entrada) nunca se visita. Se las fija con las
  // referencias locales de GetLoadedClasses durante el recorrido (raices JNI locales de este hilo). El objetivo nunca es
  // una clase (status 6 arriba), asi que no se le inventa un retenedor.
  jint nk = 0;
  jclass* ks = nullptr;
  if (ti->GetLoadedClasses(&nk, &ks) != JVMTI_ERROR_NONE) { nk = 0; ks = nullptr; }
  uint64_t t0 = monoNs();
  ctx.deadline = t0 + kRefsBudgetNs;
  jvmtiError e = ti->FollowReferences(0, nullptr, nullptr, &cb, &ctx);
  uint64_t pause = monoNs() - t0;
  for (jint i = 0; i < nk; i++) jni->DeleteLocalRef(ks[i]);
  dealloc(ti, ks);
  __android_log_print(ANDROID_LOG_INFO, "inspector", "refs: FollowReferences %d en %llu ms: %llu referencias, %zu al objetivo%s (%d clases fijadas)",
                      e, static_cast<unsigned long long>(pause / 1000000), static_cast<unsigned long long>(ctx.seen), ctx.n,
                      ctx.aborted ? ", tiempo agotado" : "", nk);
  for (jlong t : fresh) handlesNote(t, c.gen);
  if (e != JVMTI_ERROR_NONE) { rep.status(4, 0, pause, jvmtiErr("FollowReferences", e)); return; }
  // Hash y via de todos los referentes con una sola pasada de GetObjectsWithTags (no una por referente).
  std::vector<jint> hashes(ctx.n, 0);
  std::vector<std::string> vias(ctx.n);
  std::unordered_map<jlong, std::vector<size_t>> byTag;
  for (size_t i = 0; i < ctx.n; i++)
    if (refHasReferrer(refs[i].kind) && refs[i].tag) byTag[refs[i].tag].push_back(i);
  std::vector<jlong> tags;
  for (const auto& kv : byTag) tags.push_back(kv.first);
  std::sort(tags.begin(), tags.end());
  forEachTagged(ti, jni, tags, [&](jobject ref, jlong t) {
    jint h = 0;
    ti->GetObjectHashCode(ref, &h);
    std::vector<ClassFields> chain;
    uint32_t ifc = 0;
    int chainKind = -1;  // la cadena depende del tipo: STATIC_FIELD = la propia clase, FIELD = la clase del objeto
    for (size_t i : byTag[t]) {
      hashes[i] = h;
      const Ref& r = refs[i];
      if (r.kind != JVMTI_HEAP_REFERENCE_FIELD && r.kind != JVMTI_HEAP_REFERENCE_STATIC_FIELD) continue;
      if (chainKind != r.kind) {
        jclass k = r.kind == JVMTI_HEAP_REFERENCE_STATIC_FIELD ? static_cast<jclass>(jni->NewLocalRef(ref)) : jni->GetObjectClass(ref);
        chain = chainFields(ti, jni, k);
        ifc = interfaceFieldCount(ti, jni, k);
        jni->DeleteLocalRef(k);
        chainKind = r.kind;
      }
      vias[i] = jvmtiFieldName(chain, ifc, r.index);
    }
    return true;
  });
  ClassRegistry& reg = classRegistry();
  std::vector<uint8_t> f;
  WireWriter w(f);
  w.begin(MSG_HEAP_REFS);
  w.u32(c.reqId);
  w.u8(0);
  size_t stAt = f.size() - 1;
  w.u16(0);
  size_t nAt = f.size() - 2;
  uint16_t n = 0;
  for (size_t i = 0; i < ctx.n && f.size() < kFrameRoom; i++, n++) {
    const Ref& r = refs[i];
    bool obj = refHasReferrer(r.kind);
    jlong tag = obj ? r.tag : 0;
    const std::string* sig = nullptr;
    if (obj) sig = reg.sig(reg.idForTag(isClassHandle(static_cast<uint64_t>(tag)) ? tag : r.classTag));
    std::string via = std::move(vias[i]);
    if (r.kind == JVMTI_HEAP_REFERENCE_ARRAY_ELEMENT) via = "[" + std::to_string(r.index) + "]";
    else if (via.empty() && r.method) via = methodText(ti, jni, r.method);
    if (via.empty() && r.index >= 0) via = "campo #" + std::to_string(r.index);
    w.u8(refKind(r.kind));
    w.u64(static_cast<uint64_t>(tag));
    w.str(sig ? std::string_view(*sig) : std::string_view());
    w.u32(static_cast<uint32_t>(hashes[i]));
    w.str(via);
  }
  bool cut = ctx.aborted || ctx.more || n < ctx.n;  // tiempo, max o el tope de la trama
  f[stAt] = cut ? 5 : 0;
  patchCount(f, nAt, n);
  w.end();
  rep.data(f);
  // OBJ_REFERRERS siempre cierra con REPLY_STATUS: lleva la pausa de FollowReferences (y 5 si HEAP_REFS no entro).
  if (!cut) rep.status(0, n, pause, "ok");
  else rep.status(5, n, pause, ctx.aborted ? "tiempo agotado (4 s): puede haber más retenedores"
                                           : "hay más retenedores que el máximo pedido");
}

}  // namespace insp
