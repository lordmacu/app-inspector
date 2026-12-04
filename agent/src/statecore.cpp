#include "statecore.h"

#include <atomic>
#include <cstdio>
#include <cstring>

#include "emitter.h"
#include "memwire.h"
#include "statewatch.h"
#include "wire.h"

namespace insp {

namespace {
constexpr size_t kNOff = 28;  // u32 len | type | ts 8 | tid 4 | hookId 2 | fase 1 | obj 8 | n
void put32(std::vector<uint8_t>& f, uint32_t v) { for (int i = 0; i < 4; i++) f.push_back(uint8_t(v >> (8 * i))); }
void fix(std::vector<uint8_t>& f) {
  if (f.size() <= kNOff) return;
  f[kNOff]++;
  uint32_t len = uint32_t(f.size() - 4);
  for (int i = 0; i < 4; i++) f[i] = uint8_t(len >> (8 * i));
}
// un now leido antes de tomar el candado puede llegar atrasado: no envuelve, cuenta como dentro de la ventana
uint64_t elapsed(uint64_t now, uint64_t t) { return now > t ? now - t : 0; }
std::atomic<bool (*)(const uint8_t*, size_t)> gEmitOverride{nullptr};
}  // namespace

void hookFrameAppendInt(std::vector<uint8_t>& f, int32_t v) {
  f.push_back(0x02);
  put32(f, uint32_t(v));
  fix(f);
}

void hookFrameAppendString(std::vector<uint8_t>& f, std::string_view s) {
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
  std::string s(classSig);
  if (s.size() >= 2 && s.front() == 'L' && s.back() == ';') s = s.substr(1, s.size() - 2);
  for (char& ch : s) if (ch == '/') ch = '.';
  return s + "." + std::string(method);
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

// shortcut: busqueda lineal de kStateKeys lugares; pasar a hash si el perfil lo pide
StateCoalescer::Slot* StateCoalescer::find(uint16_t watch, uint64_t obj, uint64_t field, uint64_t now) {
  Slot* freeSlot = nullptr;
  for (Slot& s : slots_) {
    if (s.used) { if (s.watch == watch && s.obj == obj && s.field == field) return &s; }
    else if (!freeSlot) freeSlot = &s;
  }
  if (!freeSlot) return nullptr;
  freeSlot->used = true; freeSlot->watch = watch; freeSlot->obj = obj; freeSlot->field = field;
  freeSlot->winStart = now; freeSlot->lastNs = now;  // la ventana abre al reservar el lugar
  freeSlot->count = 0; freeSlot->pendN = 0;
  return freeSlot;
}

bool StateCoalescer::offer(uint16_t watch, uint64_t obj, uint64_t now, std::vector<uint8_t>& f, const StateSink& sink,
                           uint64_t field) {
  std::lock_guard<std::mutex> g(mu_);
  Slot* s = find(watch, obj, field, now);
  if (!s) return false;
  if (elapsed(now, s->winStart) >= kStateWindowNs) {  // ventana nueva: antes, la pendiente de la anterior
    if (s->pendN) {
      hookFrameAppendInt(s->pending, int32_t(s->pendN - 1));
      sink(s->pending.data(), s->pending.size());
      s->pendN = 0;
    }
    s->winStart = now;
    s->count = 0;
  }
  if (now > s->lastNs) s->lastNs = now;
  if (s->count < kStatePerSec) {
    s->count++;
    hookFrameAppendInt(f, 0);
    return sink(f.data(), f.size());
  }
  s->pending.assign(f.begin(), f.end());  // solo la ultima; las anteriores quedan contadas
  s->pendN++;
  return true;
}

void StateCoalescer::flush(uint64_t now, const StateSink& sink) {
  std::lock_guard<std::mutex> g(mu_);
  for (Slot& s : slots_) {
    if (!s.used) continue;
    if (s.pendN && elapsed(now, s.winStart) >= kStateWindowNs) {
      hookFrameAppendInt(s.pending, int32_t(s.pendN - 1));
      sink(s.pending.data(), s.pending.size());
      s.pendN = 0; s.winStart = now; s.count = 1;
    } else if (!s.pendN && elapsed(now, s.lastNs) >= 2 * kStateWindowNs) s.used = false;
  }
}

void StateCoalescer::flushWatch(uint16_t watch, const StateSink& sink) {
  std::lock_guard<std::mutex> g(mu_);
  for (Slot& s : slots_) {
    if (!s.used || s.watch != watch) continue;
    if (s.pendN) {
      hookFrameAppendInt(s.pending, int32_t(s.pendN - 1));
      sink(s.pending.data(), s.pending.size());
      s.pendN = 0;
    }
    s.used = false;
  }
}

StateCoalescer& stateCoalescer() {
  static StateCoalescer c;
  return c;
}

}  // namespace insp
