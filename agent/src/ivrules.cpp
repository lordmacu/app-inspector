#include "ivrules.h"

#include <android/log.h>
#include <unistd.h>

#include <cstring>
#include <mutex>
#include <new>
#include <vector>

#include "emitter.h"
#include "hooks.h"
#include "hooktable.h"
#include "ivvalue.h"
#include "sig.h"
#include "util.h"

#define RLOG(...) __android_log_print(ANDROID_LOG_INFO, "inspector", __VA_ARGS__)

namespace insp {

namespace {

constexpr size_t kMaxRules = 256;
constexpr size_t kMaxDetail = 1024;  // bytes de IV_EVENT.detalle (un String largo no llena el ring)

std::atomic<ValueRule*> gSlots[kMaxRules];
std::atomic<uint32_t> gIds[kMaxRules];   // id de la regla publicada en cada ranura (para buscar sin tocar la regla)
std::mutex gMu;                          // altas/bajas: hilo servidor y ClassPrepare; nunca un Breakpoint
std::vector<ValueRule*>& gFree = *new std::vector<ValueRule*>;  // cascarones reusables (nunca se liberan: ver pin)
std::atomic<int> gPending{0};
JavaVM* gVm;
bool gCanEarly, gCanLocals;


// Corta en un limite de caracter UTF-8.
std::string_view cut(std::string_view s, size_t max) {
  if (s.size() <= max) return s;
  size_t n = max;
  while (n > 0 && (static_cast<uint8_t>(s[n]) & 0xC0) == 0x80) n--;
  return s.substr(0, n);
}

// Fija la regla `id` para un disparo: users++ y se vuelve a mirar la ranura (si una baja la despublico entretanto, se
// suelta sin leer nada mas). Los cascarones nunca se liberan, asi un users++ tardio nunca escribe memoria ajena.
ValueRule* pin(uint32_t id) {
  for (size_t i = 0; i < kMaxRules; i++) {
    ValueRule* r = gSlots[i].load(std::memory_order_acquire);
    if (!r || gIds[i].load(std::memory_order_acquire) != id) continue;
    r->users.fetch_add(1, std::memory_order_seq_cst);
    if (gSlots[i].load(std::memory_order_seq_cst) == r && r->id == id) return r;
    r->users.fetch_sub(1, std::memory_order_release);
  }
  return nullptr;
}
void unpin(ValueRule* r) { r->users.fetch_sub(1, std::memory_order_release); }

ValueRule* allocRule() {
  ValueRule* r;
  if (!gFree.empty()) { r = gFree.back(); gFree.pop_back(); }
  else if (!(r = new (std::nothrow) ValueRule)) return nullptr;
  r->id = 0; r->m = nullptr; r->action = 0; r->argIndex = 0; r->value = IValue(); r->cond = Cond(); r->once = false;
  r->hits.store(0); r->on.store(true);
  r->classSig.clear(); r->method.clear(); r->sig.clear(); r->params.clear(); r->ret.clear(); r->slots.clear();
  r->isStatic = false; r->obj = nullptr; r->detail.clear();
  return r;
}

// Una regla despublicada a la espera de retiro.
struct Retiring { ValueRule* r; bool releaseObj; };

// Cascaron recien creado o pendiente (users == 0 garantizado: nunca se fijo con pin): la espera es instantanea, asi que
// retire() se puede llamar con gMu tomado (lo usa resolveIn). Para reglas INSTALADAS ver dropSlot/retireAll.
void retire(JNIEnv* jni, ValueRule* r, bool releaseObj) {
  for (int i = 0; i < 1000 && r->users.load(std::memory_order_seq_cst) != 0; i++) usleep(1000);
  if (r->users.load(std::memory_order_seq_cst) != 0) {
    RLOG("intervenir: regla %u en uso al quitarla; se deja sin liberar", r->id);
    return;
  }
  if (releaseObj && r->obj && jni) jni->DeleteGlobalRef(r->obj);
  r->obj = nullptr;
  try { gFree.push_back(r); } catch (...) {}
}

// Sin gMu (fase 7, Task 4): espera a que ningun disparo use cada regla (hasta 1 s c/u) y la suelta. La espera va FUERA de
// gMu porque ahora un hilo puede quedar fijado en un disparo mientras esta en pausa dentro de un callback; esperarlo con
// gMu tomado colgaria todas las altas/bajas hasta 1 s por regla. gFree se toca bajo gMu (como allocRule). Si no se suelta
// en 1 s, se deja tal cual: nunca se borra algo en uso.
void retireAll(JNIEnv* jni, std::vector<Retiring>& items) {
  for (Retiring& it : items) {
    ValueRule* r = it.r;
    for (int i = 0; i < 1000 && r->users.load(std::memory_order_seq_cst) != 0; i++) usleep(1000);
    if (r->users.load(std::memory_order_seq_cst) != 0) {
      RLOG("intervenir: regla %u en uso al quitarla; se deja sin liberar", r->id);
      continue;
    }
    if (it.releaseObj && r->obj && jni) jni->DeleteGlobalRef(r->obj);
    r->obj = nullptr;
    std::lock_guard<std::mutex> g(gMu);
    try { gFree.push_back(r); } catch (...) {}
  }
  items.clear();  // reusable: el llamador puede volver a recolectar en el mismo vector
}

int slotOf(uint16_t id) {  // con gMu
  for (size_t i = 0; i < kMaxRules; i++) {
    ValueRule* r = gSlots[i].load(std::memory_order_relaxed);
    if (r && r->id == id) return static_cast<int>(i);
  }
  return -1;
}

// Con gMu: despublica la ranura i y quita su breakpoint; encola la regla para retiro FUERA de gMu (ver retireAll).
void dropSlot(size_t i, std::vector<Retiring>& out) {
  ValueRule* r = gSlots[i].load(std::memory_order_relaxed);
  if (!r) return;
  gSlots[i].store(nullptr, std::memory_order_seq_cst);
  if (r->m) bpmux().remove(r->m, 0, BpListener{BpKind::Rule, r->id});
  else gPending.fetch_sub(1);
  try { out.push_back({r, true}); } catch (...) {}
}

std::string valueDetail(const ValueRule& r) {
  std::string d = r.classSig + "." + r.method + r.sig;
  if (r.action == 1) d += " arg" + std::to_string(r.argIndex);
  return d + " \xE2\x86\x92 " + ivValueText(r.value);  // →
}

// Con gMu: instala la pendiente de la ranura i en la clase k. 0 instalada; 3 sin el metodo; 6 nativo/abstracto; 4 bpmux.
// Si falla, la pendiente sigue publicada (el llamador la quita con dropSlot); si fallo bpmux, la ranura ya quedo vacia.
uint8_t resolveIn(jvmtiEnv* ti, JNIEnv* jni, jclass k, size_t i, std::string& why) {
  ValueRule* p = gSlots[i].load(std::memory_order_relaxed);
  if (!p || p->m) return 0;
  jint n = 0;
  jmethodID* ms = nullptr;
  jmethodID m = nullptr;
  if (ti->GetClassMethods(k, &n, &ms) == JVMTI_ERROR_NONE && ms) {
    for (jint j = 0; j < n && !m; j++) {
      char *name = nullptr, *sig = nullptr;
      if (ti->GetMethodName(ms[j], &name, &sig, nullptr) == JVMTI_ERROR_NONE && name && sig && p->method == name && p->sig == sig)
        m = ms[j];
      dealloc(ti, name);
      dealloc(ti, sig);
    }
    dealloc(ti, ms);
  }
  if (!m) { why = "el método no existe en la clase"; return 3; }
  jint mods = 0, argsSize = 0, maxLocals = 0;
  if (ti->GetMethodModifiers(m, &mods) != JVMTI_ERROR_NONE || (mods & (0x0100 | 0x0400))) {
    why = "método nativo o abstracto";
    return 6;
  }
  ValueRule* r = allocRule();
  if (!r) { why = "sin memoria"; return 4; }
  r->id = p->id; r->action = p->action; r->argIndex = p->argIndex; r->value = p->value; r->cond = p->cond; r->once = p->once;
  r->classSig = p->classSig; r->method = p->method; r->sig = p->sig; r->params = p->params; r->ret = p->ret;
  r->detail = p->detail; r->obj = p->obj;
  r->m = m;
  r->isStatic = (mods & 0x0008) != 0;
  ParsedSig ps;
  if (parseSignature(r->sig, ps) && ti->GetArgumentsSize(m, &argsSize) == JVMTI_ERROR_NONE &&
      ti->GetMaxLocals(m, &maxLocals) == JVMTI_ERROR_NONE)
    r->slots = argSlots(ps, r->isStatic, maxLocals, argsSize);
  if (r->action == 1 && r->argIndex >= r->slots.size()) {
    r->obj = nullptr;
    retire(nullptr, r, false);
    why = "no se pudo calcular el registro del argumento";
    return 6;
  }
  gSlots[i].store(r, std::memory_order_seq_cst);  // reemplaza a la pendiente (mismo id)
  gPending.fetch_sub(1);
  retire(nullptr, p, false);  // su objeto ahora es de r
  if (!bpmux().add(m, 0, BpListener{BpKind::Rule, r->id})) {
    gSlots[i].store(nullptr, std::memory_order_seq_cst);
    retire(jni, r, true);
    why = "no se pudo poner el breakpoint";
    return 4;
  }
  RLOG("intervenir: regla %u instalada en %s.%s%s", r->id, r->classSig.c_str(), r->method.c_str(), r->sig.c_str());
  return 0;
}

// jint para SetLocalInt/ForceEarlyReturnInt de un descriptor de 32 bits o menos.
jint asInt(char d, const jvalue& p) {
  switch (d) {
    case 'Z': return p.z;
    case 'B': return p.b;
    case 'C': return p.c;
    case 'S': return p.s;
    default: return p.i;
  }
}

jvmtiError applyArg(jvmtiEnv* ti, jthread th, const ValueRule& r) {
  const std::string& d = r.params[r.argIndex];
  int slot = r.slots[r.argIndex];
  jvalue p = ivPrimitive(d[0], r.value);
  switch (d[0]) {
    case 'L': case '[': return ti->SetLocalObject(th, 0, slot, r.obj);
    case 'J': return ti->SetLocalLong(th, 0, slot, p.j);
    case 'F': return ti->SetLocalFloat(th, 0, slot, p.f);
    case 'D': return ti->SetLocalDouble(th, 0, slot, p.d);
    default: return ti->SetLocalInt(th, 0, slot, asInt(d[0], p));
  }
}

jvmtiError forceReturn(jvmtiEnv* ti, jthread th, const ValueRule& r) {
  return forceReturnValue(ti, th, r.ret.c_str(), r.value, r.obj);
}

std::string jvmtiWhy(const char* what, jvmtiError e) { return std::string(what) + ": error JVMTI " + std::to_string(e); }

void eventFor(uint8_t kind, const ValueRule& r, std::string_view prefix = {}) {
  if (prefix.empty()) { ivEmitEvent(kind, r.id, 0, r.detail); return; }
  std::string d;
  try { d.append(prefix).append(": ").append(r.detail); } catch (...) { countDropped(Channel::Hooks, DropWhy::Other); return; }
  ivEmitEvent(kind, r.id, 0, d);
}

}  // namespace

// Switch compartido por la regla "devolver" y el force-return en pausa (G2). `obj` = global ref ya creada para retornos de
// objeto/arreglo (la crea el llamador, que tiene el JNIEnv). Un tipo o marco incompatible vuelve como error JVMTI (sin crash).
jvmtiError forceReturnValue(jvmtiEnv* ti, jthread th, const char* retDesc, const IValue& v, jobject obj) {
  jvalue p = ivPrimitive(retDesc[0], v);
  switch (retDesc[0]) {
    case 'V': return ti->ForceEarlyReturnVoid(th);
    case 'L': case '[': return ti->ForceEarlyReturnObject(th, obj);
    case 'J': return ti->ForceEarlyReturnLong(th, p.j);
    case 'F': return ti->ForceEarlyReturnFloat(th, p.f);
    case 'D': return ti->ForceEarlyReturnDouble(th, p.d);
    default: return ti->ForceEarlyReturnInt(th, asInt(retDesc[0], p));
  }
}

bool ivCanEarlyReturn() { return gCanEarly; }

void ivEmitEvent(uint8_t kind, uint16_t ruleId, uint64_t objId, std::string_view detail) {
  HookFrameBusy busy;
  std::vector<uint8_t>& f = hookFrameBuf();
  WireWriter w(f);
  writeIvEvent(w, hookNowNanos(), static_cast<uint32_t>(gettid()), kind, ruleId, objId, cut(detail, kMaxDetail));
  emit(f.data(), f.size(), Channel::Hooks);
  hookFrameDone();
}

void ivRulesInit(JavaVM* vm, bool canEarlyReturn, bool canLocals) {
  gVm = vm;
  gCanEarly = canEarlyReturn;
  gCanLocals = canLocals;
}

IvReply ivRulesSet(jvmtiEnv* ti, JNIEnv* jni, const IvCmd& c) {
  IvReply rep;
  auto fail = [&](uint8_t st, std::string msg) { rep.status = st; rep.msg = std::move(msg); return rep; };
  auto bad = [](const std::string& s) { return !validUtf8(s) || s.find('\0') != std::string::npos; };
  if (bad(c.classSig) || bad(c.method) || bad(c.sig) || !validUtf8(c.cond)) return fail(6, "texto que no es UTF-8");
  if (c.classSig.size() < 3 || c.classSig.front() != 'L' || c.classSig.back() != ';' || c.method.empty())
    return fail(6, "clase o método inválido (clase como Lcom/x/Y;)");
  std::vector<std::string> params;
  std::string ret;
  ParsedSig ps;
  if (!parseSignature(c.sig, ps) || !splitSignature(c.sig.c_str(), params, ret)) return fail(6, "firma inválida");
  if (c.action == 0) {
    if (!gCanEarly) return fail(2, "no soportado: sin can_force_early_return");
    if (!ivFitsType(ret, c.value)) return fail(8, "tipo incompatible con el retorno " + ret);
  } else {
    if (!gCanLocals) return fail(2, "no soportado: sin acceso a variables locales");
    if (c.argIndex >= params.size()) return fail(6, "el método no tiene el argumento " + std::to_string(c.argIndex));
    if (!ivFitsType(params[c.argIndex], c.value)) return fail(8, "tipo incompatible con el argumento " + params[c.argIndex]);
  }
  Cond cond;
  std::string err;
  if (!parseCond(c.cond, cond, err)) return fail(6, "condición: " + err);
  if (!cond.empty && !cond.origin.isThis && static_cast<size_t>(cond.origin.argIndex) >= params.size())
    return fail(6, "condición: el método no tiene el argumento " + std::to_string(cond.origin.argIndex));
  jobject obj = nullptr;
  if (uint8_t st = ivMakeObject(ti, jni, c.value, &obj))
    return fail(st, st == 3 ? "el handle ya no existe" : st == 6 ? "texto que no es UTF-8" : "no se pudo crear el valor");
  const std::string& desc = c.action == 0 ? ret : params[c.argIndex];
  if (obj && c.value.kind == IV_HANDLE && !ivAssignable(ti, jni, obj, desc)) {
    jni->DeleteGlobalRef(obj);
    return fail(8, "el objeto no es un " + desc);
  }
  size_t slot = kMaxRules;
  std::vector<Retiring> retiring;
  {
    std::lock_guard<std::mutex> g(gMu);
    int old = slotOf(c.id);
    if (old >= 0) dropSlot(static_cast<size_t>(old), retiring);
    for (size_t i = 0; i < kMaxRules && slot == kMaxRules; i++)
      if (!gSlots[i].load(std::memory_order_relaxed)) slot = i;
    ValueRule* r = slot < kMaxRules ? allocRule() : nullptr;
    if (!r) {
      if (obj) jni->DeleteGlobalRef(obj);
      return fail(5, "tope de reglas de valores (256)");
    }
    r->id = c.id; r->action = c.action; r->argIndex = c.argIndex; r->value = c.value; r->cond = std::move(cond);
    r->once = (c.flags & 1) != 0;
    r->classSig = c.classSig; r->method = c.method; r->sig = c.sig; r->params = std::move(params); r->ret = std::move(ret);
    r->obj = obj;
    r->detail = valueDetail(*r);
    gIds[slot].store(c.id, std::memory_order_release);
    gPending.fetch_add(1);
    gSlots[slot].store(r, std::memory_order_seq_cst);  // pendiente: ClassPrepare ya la puede resolver
  }
  retireAll(jni, retiring);  // la regla vieja reemplazada: su espera va fuera de gMu
  // Clase ya cargada: se busca sin el lock (GetLoadedClasses tarda) y se resuelve con el lock.
  jint n = 0;
  jclass* ks = nullptr;
  bool done = false;
  uint8_t st = 0;
  std::string why;
  if (ti->GetLoadedClasses(&n, &ks) == JVMTI_ERROR_NONE && ks) {
    for (jint i = 0; i < n; i++) {
      jint cs = 0;
      char* sig = nullptr;
      if (!done && ti->GetClassStatus(ks[i], &cs) == JVMTI_ERROR_NONE && (cs & JVMTI_CLASS_STATUS_PREPARED) &&
          ti->GetClassSignature(ks[i], &sig, nullptr) == JVMTI_ERROR_NONE && sig && c.classSig == sig) {
        std::lock_guard<std::mutex> g(gMu);
        ValueRule* p = gSlots[slot].load(std::memory_order_relaxed);
        if (p && p->id == c.id) {
          st = resolveIn(ti, jni, ks[i], slot, why);
          if (st != 0) {
            ValueRule* r = gSlots[slot].load(std::memory_order_relaxed);
            if (r) dropSlot(slot, retiring);  // pendiente o instalada a medias: fuera, con su objeto
          }
        }
        done = true;
      }
      dealloc(ti, sig);
      jni->DeleteLocalRef(ks[i]);  // hilo servidor: las refs locales no se sueltan solas
    }
    dealloc(ti, ks);
  }
  retireAll(jni, retiring);
  if (st != 0) return fail(st, why);
  std::lock_guard<std::mutex> g(gMu);
  ValueRule* r = gSlots[slot].load(std::memory_order_relaxed);
  rep.count = r && r->id == c.id && r->m ? 1 : 0;
  rep.msg = rep.count ? "instalada" : "pendiente: la clase todavía no se cargó";
  return rep;
}

IvReply ivRulesClear(jvmtiEnv*, JNIEnv* jni, uint16_t id) {
  IvReply rep;
  std::vector<Retiring> retiring;
  int i;
  {
    std::lock_guard<std::mutex> g(gMu);
    i = slotOf(id);
    if (i >= 0) dropSlot(static_cast<size_t>(i), retiring);
  }
  retireAll(jni, retiring);
  rep.count = i >= 0 ? 1 : 0;
  rep.msg = i >= 0 ? "quitada" : "no había regla con ese id";
  return rep;
}

size_t ivRulesCount() {
  size_t n = 0;
  for (auto& s : gSlots) n += s.load(std::memory_order_acquire) != nullptr;
  return n;
}

void ivRulesClearAll(jvmtiEnv*, uint8_t) {
  JNIEnv* jni = nullptr;
  if (gVm) gVm->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6);
  std::vector<Retiring> retiring;
  {
    std::lock_guard<std::mutex> g(gMu);
    for (size_t i = 0; i < kMaxRules; i++) dropSlot(i, retiring);
  }
  retireAll(jni, retiring);
}

void ivRulesOnClassPrepare(jvmtiEnv* ti, JNIEnv* jni, jclass k) {
  if (gPending.load(std::memory_order_acquire) <= 0) return;
  char* sig = nullptr;
  if (ti->GetClassSignature(k, &sig, nullptr) != JVMTI_ERROR_NONE || !sig) { dealloc(ti, sig); return; }
  std::vector<Retiring> retiring;
  {
    std::lock_guard<std::mutex> g(gMu);
    for (size_t i = 0; i < kMaxRules; i++) {
      ValueRule* p = gSlots[i].load(std::memory_order_relaxed);
      if (!p || p->m || p->classSig != sig) continue;
      std::string why;
      if (resolveIn(ti, jni, k, i, why) != 0) {
        if (ValueRule* r = gSlots[i].load(std::memory_order_relaxed)) eventFor(8, *r, "no se pudo instalar (" + why + ")");
        dropSlot(i, retiring);
      }
    }
  }
  retireAll(jni, retiring);
  dealloc(ti, sig);
}

bool ivRulesOnEntry(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, const BpListener* ls, size_t n) {
  if (jni->ExceptionCheck()) return false;  // excepcion ajena pendiente: no se toca nada
  ValueRule* pinned[BpMux::kPerSite];
  size_t np = 0;
  ValueRule* winner = nullptr;
  for (size_t k = 0; k < n && np < BpMux::kPerSite; k++) {
    if (ls[k].kind != BpKind::Rule) continue;
    ValueRule* r = pin(ls[k].id);
    if (!r) continue;
    pinned[np++] = r;
    if (r->m != m || !r->on.load(std::memory_order_acquire)) continue;
    if (!r->cond.empty) {
      ReadValue v = ivReadOrigin(ti, jni, th, r->cond.origin, r->isStatic, r->params, r->slots);
      if (evalCond(r->cond, v) != Tri::True) continue;  // Unknown cuenta como no cumplida
    }
    if (r->action == 0 && winner) { eventFor(8, *r, "otra regla ya devolvió"); continue; }
    if (r->once && !r->on.exchange(false)) continue;  // otro hilo ya la uso
    if (r->action == 0) { winner = r; continue; }
    jvmtiError e = applyArg(ti, th, *r);
    if (e == JVMTI_ERROR_NONE) {
      r->hits.fetch_add(1, std::memory_order_relaxed);
      eventFor(1, *r);
    } else {
      if (r->once) r->on.store(true);
      eventFor(8, *r, jvmtiWhy("SetLocal", e));
    }
  }
  bool returned = false;
  if (winner) {
    jvmtiError e = forceReturn(ti, th, *winner);
    if (e == JVMTI_ERROR_NONE) {
      returned = true;
      winner->hits.fetch_add(1, std::memory_order_relaxed);
      eventFor(0, *winner);
    } else {
      if (winner->once) winner->on.store(true);
      eventFor(8, *winner, jvmtiWhy("ForceEarlyReturn", e));
    }
  }
  if (jni->ExceptionCheck()) jni->ExceptionClear();  // solo pudo ser nuestra: se entro sin excepcion
  for (size_t k = 0; k < np; k++) unpin(pinned[k]);
  return returned;
}

}  // namespace insp
