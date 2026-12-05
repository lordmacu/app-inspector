#include "statecore.h"

#include <atomic>
#include <cstdio>
#include <cstring>

#include "emitter.h"
#include "handles.h"
#include "memwire.h"
#include "statewatch.h"
#include "wire.h"

namespace insp {

namespace {
constexpr size_t kNOff = 28;  // u32 len | type | ts 8 | tid 4 | hookId 2 | fase 1 | obj 8 | n
void put32(std::vector<uint8_t>& f, uint32_t v) { for (int i = 0; i < 4; i++) f.push_back(uint8_t(v >> (8 * i))); }
bool room(const std::vector<uint8_t>& f) { return f.size() > kNOff && f[kNOff] < 0xFF; }  // n es u8: no da la vuelta
void setLen(std::vector<uint8_t>& f) {
  uint32_t len = uint32_t(f.size() - 4);
  for (int i = 0; i < 4; i++) f[i] = uint8_t(len >> (8 * i));
}
void fix(std::vector<uint8_t>& f) { f[kNOff]++; setLen(f); }
// un now leido antes de tomar el candado puede llegar atrasado: no envuelve, cuenta como dentro de la ventana
uint64_t elapsed(uint64_t now, uint64_t t) { return now > t ? now - t : 0; }
std::atomic<bool (*)(const uint8_t*, size_t)> gEmitOverride{nullptr};
std::mutex gTagMu;  // primera etiqueta de un objeto
}  // namespace

void hookFrameAppendInt(std::vector<uint8_t>& f, int32_t v) {
  if (!room(f)) return;
  f.push_back(0x02);
  put32(f, uint32_t(v));
  fix(f);
}

void hookFrameAppendString(std::vector<uint8_t>& f, std::string_view s) {
  if (!room(f)) return;
  f.push_back(0x08);
  f.push_back(0x00);
  put32(f, uint32_t(s.size()));
  f.insert(f.end(), s.begin(), s.end());
  fix(f);
}

void stateContainerFrame(std::vector<uint8_t>& f, std::string_view writer) {
  constexpr size_t kPhaseOff = 19;  // u32 len | type | ts 8 | tid 4 | hookId 2 | fase
  if (f.size() <= kNOff) return;
  f[kPhaseOff] = 1;
  hookFrameAppendString(f, writer);
}

bool stateEmitHooks(const uint8_t* frame, size_t n) {
  if (auto fn = gEmitOverride.load(std::memory_order_acquire)) return fn(frame, n);
  return emit(frame, n, Channel::Hooks);
}
void stateSetEmitHooksForTest(bool (*fn)(const uint8_t*, size_t)) { gEmitOverride.store(fn, std::memory_order_release); }

std::string stateHookName(const StateCmd& c) { return c.cls + "." + c.field + (c.sig.empty() ? "" : ":" + c.sig); }

bool stateFieldMatches(const StateCmd& c, std::string_view name, std::string_view sig) {
  return (c.field == "*" || c.field == name) && (c.sig.empty() || c.sig == sig);
}

StateReply stateReplyOk(uint16_t wireId, bool pending) {
  return {0, wireId, pending ? "pendiente: la clase aún no se cargó" : "instalada"};
}
StateReply stateReplyNoCap() { return {2, 0, "este dispositivo no permite vigilar campos"}; }
StateReply stateReplyUnknownKind() { return {2, 0, "tipo de vigilancia no soportado por este agente"}; }
StateReply stateReplyNoField(const StateCmd& c) {
  return {3, 0, "el campo " + c.field + " no está declarado en " + c.cls + " (¿lo declara una superclase?)"};
}
StateReply stateReplyNoWatch() { return {3, 0, "no existe esa vigilancia"}; }
StateReply stateReplyJvmti(int err) { return {4, 0, "error de JVMTI (" + std::to_string(err) + ")"}; }
StateReply stateReplyFull() { return {5, 0, "tope de 256 vigilancias"}; }

void stateReplyFrame(std::vector<uint8_t>& out, uint32_t reqId, const StateReply& r) {
  WireWriter w(out);
  writeReplyStatus(w, reqId, r.status, r.count, 0, r.msg);
}

void stateHookDefFrame(std::vector<uint8_t>& out, uint16_t wireId, const std::string& name) {
  WireWriter w(out);
  w.begin(MSG_HOOK_DEF); w.u16(wireId); w.str("state"); w.str(name); w.end();
}

std::string stateWatchLogLine(uint16_t wireId, const std::string& name, const char* what, size_t nFields) {
  char b[40];
  snprintf(b, sizeof b, "0x%x", wireId);
  return std::string("estado: vigilancia ") + b + " " + name + " " + what + " (" + std::to_string(nFields) + " campos)";
}

std::string stateMethodTextFromSig(std::string_view classSig, std::string_view method) {
  if (classSig.size() >= 2 && classSig.front() == 'L' && classSig.back() == ';') classSig = classSig.substr(1, classSig.size() - 2);
  std::string s;  // una sola reserva: corre en cada escritura vigilada
  s.reserve(classSig.size() + 1 + method.size());
  s.append(classSig);
  for (char& ch : s) if (ch == '/') ch = '.';
  s += '.';
  s.append(method);
  return s;
}

std::vector<std::string> stateApplyCfgWatches(const std::vector<std::string>& lines,
                                              const std::function<StateReply(const StateCmd&)>& watch) {
  std::vector<std::string> log;
  for (const std::string& l : lines) {
    StateCmd c;
    if (!parseWatchLine(l, c)) { log.push_back("estado: cfg watch " + l + ": linea invalida"); continue; }
    StateReply r = watch(c);
    if (r.status != 0) log.push_back("estado: cfg watch " + l + ": " + r.msg);
  }
  return log;
}

// shortcut: el candado solo ordena a stateTag entre si; handleFor (inspector-mem) etiqueta sin el. Compartirlo si aparece.
jlong stateTag(jvmtiEnv* ti, jobject o) {
  jlong t = 0;
  if (!o || ti->GetTag(o, &t) != JVMTI_ERROR_NONE) return 0;
  if (t) return t;
  std::lock_guard<std::mutex> g(gTagMu);
  if (ti->GetTag(o, &t) != JVMTI_ERROR_NONE) return 0;  // otro hilo pudo etiquetarlo mientras esperabamos
  if (t) return t;
  t = handleNext();
  return ti->SetTag(o, t) == JVMTI_ERROR_NONE ? t : 0;
}

jint JNICALL stateInitialCb(jlong, jlong, jlong* tagPtr, jint, void* ud) {
  auto* c = static_cast<StateInitCtx*>(ud);
  if (c->n >= kStateInitialMax) return JVMTI_VISIT_ABORT;
  if (!*tagPtr) *tagPtr = handleNext();
  c->tags[c->n++] = *tagPtr;
  return c->n >= kStateInitialMax ? JVMTI_VISIT_ABORT : 0;
}

void stateHookHead(WireWriter& w, uint64_t ts, uint32_t tid, uint16_t watchId, uint8_t phase, uint64_t objId) {
  w.begin(MSG_HOOK); w.u64(ts); w.u32(tid); w.u16(watchId); w.u8(phase); w.u64(objId); w.u8(4);
}

void stateHookTail(WireWriter& w, std::string_view field, const char* ownerSig, uint32_t ownerHash, std::string_view writer) {
  w.valueString(field, kStateMaxStr);
  if (ownerSig) w.valueObject(ownerSig, ownerHash);
  else w.valueNull();
  w.valueString(writer, kStateMaxStr);
  w.end();
}

void stateHookSetWatch(std::vector<uint8_t>& f, uint16_t watchId) {
  constexpr size_t kIdOff = 17;  // u32 len | type | ts 8 | tid 4 | hookId 2
  if (f.size() < kIdOff + 2) return;
  f[kIdOff] = uint8_t(watchId);
  f[kIdOff + 1] = uint8_t(watchId >> 8);
}

StateWatchTable::Add StateWatchTable::add(const WatchKey& k, uint16_t& wireId) {
  for (size_t i = 0; i < e_.size(); i++) {
    if (e_[i].k.a == k.a && e_[i].k.b == k.b && e_[i].k.c == k.c) {
      wireId = uint16_t(base_ + i);
      if (e_[i].active) return Add::Existing;
      e_[i].active = true;
      return Add::Reactivated;
    }
  }
  if (e_.size() >= max_) return Add::Full;  // una baja real no libera su id: ya pudo emitir y el historial lo usa
  e_.push_back({k, true});
  wireId = uint16_t(base_ + e_.size() - 1);
  return Add::Added;
}

void StateWatchTable::drop(uint16_t id) {
  if (e_.empty()) return;
  if (id == base_ + e_.size() - 1) e_.pop_back();  // nunca emitio: el id se reutiliza
  else remove(id);                                  // otro alta quedo detras: el id queda consumido
}

bool StateWatchTable::remove(uint16_t id) {
  if (id < base_ || size_t(id - base_) >= e_.size() || !e_[id - base_].active) return false;
  e_[id - base_].active = false;
  return true;
}
const WatchKey* StateWatchTable::key(uint16_t id) const {
  return (id < base_ || size_t(id - base_) >= e_.size()) ? nullptr : &e_[id - base_].k;
}
bool StateWatchTable::active(uint16_t id) const {
  return id >= base_ && size_t(id - base_) < e_.size() && e_[id - base_].active;
}

size_t stateKeyBucket(uint16_t watch, uint64_t obj, uint64_t field) {
  uint64_t x = (obj ^ (field * 0x9E3779B97F4A7C15ull) ^ (uint64_t(watch) << 48)) * 0xBF58476D1CE4E5B9ull;
  return size_t(x >> (64 - kStateBucketBits));
}

StateCoalescer::StateCoalescer() {
  for (size_t i = 0; i < kStateKeys; i++) slots_[i].next = i + 1 < kStateKeys ? uint16_t(i + 1) : kNil;
}

StateCoalescer::Slot* StateCoalescer::find(uint16_t watch, uint64_t obj, uint64_t field, uint64_t now) {
  uint16_t& head = head_[stateKeyBucket(watch, obj, field)];
  for (uint16_t i = head; i != kNil; i = slots_[i].next) {
    Slot& s = slots_[i];
    if (s.watch == watch && s.obj == obj && s.field == field) return &s;
  }
  if (free_ == kNil) return nullptr;
  uint16_t i = free_;
  Slot& s = slots_[i];
  free_ = s.next;
  s.next = head;
  head = i;
  s.used = true; s.watch = watch; s.obj = obj; s.field = field;
  s.winStart = now; s.lastNs = now;  // la ventana abre al reservar el lugar
  s.count = 0; s.pendN = 0;
  used_.fetch_add(1, std::memory_order_relaxed);
  return &s;
}

void StateCoalescer::release(uint16_t i) {
  Slot& s = slots_[i];
  uint16_t* p = &head_[stateKeyBucket(s.watch, s.obj, s.field)];
  while (*p != i) p = &slots_[*p].next;
  *p = s.next;
  s.used = false;
  std::vector<uint8_t>().swap(s.pending);  // con --full guarda hasta 64 KiB: un hueco libre no retiene la capacidad
  s.next = free_;
  free_ = i;
  used_.fetch_sub(1, std::memory_order_relaxed);
}

// Saca la pendiente con su INT agrupados; si el sink la rechaza, sigue pendiente (sin el INT) para el proximo intento.
bool StateCoalescer::emitPending(Slot& s, const StateSink& sink) {
  size_t at = s.pending.size();
  hookFrameAppendInt(s.pending, int32_t(s.pendN - 1));
  if (sink(s.pending.data(), s.pending.size())) {
    s.pendN = 0;
    return true;
  }
  if (s.pending.size() > at) {
    s.pending.resize(at);
    s.pending[kNOff]--;
    setLen(s.pending);
  }
  return false;
}

bool StateCoalescer::offer(uint16_t watch, uint64_t obj, uint64_t now, std::vector<uint8_t>& f, const StateSink& sink,
                           uint64_t field) {
  std::lock_guard<std::mutex> g(mu_);
  Slot* s = find(watch, obj, field, now);
  if (!s) return false;
  // Ventana nueva: antes, la pendiente de la anterior. Si se rechaza, la ventana sigue vencida y se reintenta.
  if (elapsed(now, s->winStart) >= kStateWindowNs && (!s->pendN || emitPending(*s, sink))) {
    s->winStart = now;
    s->count = 0;
  }
  if (now > s->lastNs) s->lastNs = now;
  if (!s->pendN && s->count < kStatePerSec) {
    s->count++;
    hookFrameAppendInt(f, 0);
    sink(f.data(), f.size());  // si la rechaza, emit ya conto el descarte
    return true;
  }
  s->pending.assign(f.begin(), f.end());  // solo la ultima; las anteriores quedan contadas
  s->pendN++;
  return true;
}

void StateCoalescer::flush(uint64_t now, const StateSink& sink) {
  std::lock_guard<std::mutex> g(mu_);
  for (uint16_t i = 0; i < kStateKeys; i++) {
    Slot& s = slots_[i];
    if (!s.used) continue;
    if (s.pendN) {
      if (elapsed(now, s.winStart) >= kStateWindowNs && emitPending(s, sink)) { s.winStart = now; s.count = 1; }
    } else if (elapsed(now, s.lastNs) >= 2 * kStateWindowNs) {
      release(i);
    }
  }
}

void StateCoalescer::flushWatch(uint16_t watch, const StateSink& sink) {
  std::lock_guard<std::mutex> g(mu_);
  for (uint16_t i = 0; i < kStateKeys; i++) {
    Slot& s = slots_[i];
    if (s.used && s.watch == watch && (!s.pendN || emitPending(s, sink))) release(i);  // rechazada: la saca flush
  }
}

StateCoalescer& stateCoalescer() {
  static StateCoalescer c;
  return c;
}

}  // namespace insp
