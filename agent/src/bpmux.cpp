#include "bpmux.h"

#include <cstdlib>

namespace insp {

namespace {

uint32_t pack(BpListener l) { return static_cast<uint32_t>(l.kind) << 24 | l.id; }
BpListener unpack(uint32_t v) { return BpListener{static_cast<BpKind>(v >> 24), v & 0xFFFFFF}; }

size_t hashOf(jmethodID m, jlocation loc, size_t mask) {
  uint64_t h = (reinterpret_cast<uintptr_t>(m) >> 3) ^ (static_cast<uint64_t>(loc) * 0x9E3779B97F4A7C15ull);
  return static_cast<size_t>((h * 0x9E3779B97F4A7C15ull) >> 40) & mask;
}

}  // namespace

BpMux::BpMux(SetFn set, ClearFn clear)
    : set_(set), clear_(clear), slots_(static_cast<Slot*>(std::calloc(kSlots, sizeof(Slot)))) {}

BpMux::~BpMux() { std::free(slots_); }

// Sondeo lineal; las claves se escriben una sola vez (loc antes que m, con release) y nunca se borran.
BpMux::Slot* BpMux::find(jmethodID m, jlocation loc, bool create) const {
  if (!slots_ || !m) return nullptr;
  size_t mask = kSlots - 1;
  for (size_t i = hashOf(m, loc, mask), k = 0; k < kSlots; i = (i + 1) & mask, k++) {
    Slot& s = slots_[i];
    jmethodID sm = s.m.load(std::memory_order_acquire);
    if (!sm) {
      if (!create) return nullptr;
      s.loc.store(loc, std::memory_order_relaxed);
      s.m.store(m, std::memory_order_release);
      return &s;
    }
    if (sm == m && s.loc.load(std::memory_order_relaxed) == loc) return &s;
  }
  return nullptr;
}

bool BpMux::add(jmethodID m, jlocation loc, BpListener l) {
  if (l.id > 0xFFFFFF) return false;
  std::lock_guard<std::mutex> g(mu_);
  Slot* s = find(m, loc, true);
  if (!s) return false;
  uint32_t n = s->n.load(std::memory_order_relaxed);
  if (n >= kPerSite) return false;
  if (n == 0 && !set_(m, loc)) return false;
  uint32_t v = pack(l);
  uint32_t seq = s->seq.load(std::memory_order_relaxed);
  s->seq.store(seq + 1, std::memory_order_relaxed);
  std::atomic_thread_fence(std::memory_order_release);
  uint32_t at = n;  // orden por (tipo, id): insercion
  while (at > 0 && s->ls[at - 1].load(std::memory_order_relaxed) > v) {
    s->ls[at].store(s->ls[at - 1].load(std::memory_order_relaxed), std::memory_order_relaxed);
    at--;
  }
  s->ls[at].store(v, std::memory_order_relaxed);
  s->n.store(n + 1, std::memory_order_relaxed);
  s->seq.store(seq + 2, std::memory_order_release);
  return true;
}

void BpMux::remove(jmethodID m, jlocation loc, BpListener l) {
  std::lock_guard<std::mutex> g(mu_);
  Slot* s = find(m, loc, false);
  if (!s) return;
  uint32_t n = s->n.load(std::memory_order_relaxed);
  uint32_t v = pack(l);
  uint32_t at = 0;
  while (at < n && s->ls[at].load(std::memory_order_relaxed) != v) at++;
  if (at == n) return;
  uint32_t seq = s->seq.load(std::memory_order_relaxed);
  s->seq.store(seq + 1, std::memory_order_relaxed);
  std::atomic_thread_fence(std::memory_order_release);
  for (uint32_t i = at; i + 1 < n; i++) s->ls[i].store(s->ls[i + 1].load(std::memory_order_relaxed), std::memory_order_relaxed);
  s->n.store(n - 1, std::memory_order_relaxed);
  s->seq.store(seq + 2, std::memory_order_release);
  if (n == 1) clear_(m, loc);  // despues de despublicar: un disparo en curso ya no ve al oyente
}

size_t BpMux::listeners(jmethodID m, jlocation loc, BpListener* out, size_t max) const noexcept {
  Slot* s = find(m, loc, false);
  if (!s) return 0;
  uint32_t tmp[kPerSite];
  for (;;) {
    uint32_t s1 = s->seq.load(std::memory_order_acquire);
    if (s1 & 1) continue;  // un escritor a mitad: unos ciclos
    uint32_t n = s->n.load(std::memory_order_relaxed);
    if (n > kPerSite) n = kPerSite;
    for (uint32_t i = 0; i < n; i++) tmp[i] = s->ls[i].load(std::memory_order_relaxed);
    std::atomic_thread_fence(std::memory_order_acquire);
    if (s->seq.load(std::memory_order_relaxed) != s1) continue;
    size_t k = n < max ? n : max;
    for (size_t i = 0; i < k; i++) out[i] = unpack(tmp[i]);
    return k;
  }
}

namespace {
jvmtiEnv* gMuxTi;
bool muxSet(jmethodID m, jlocation loc) {
  jvmtiError e = gMuxTi ? gMuxTi->SetBreakpoint(m, loc) : JVMTI_ERROR_NOT_AVAILABLE;
  return e == JVMTI_ERROR_NONE || e == JVMTI_ERROR_DUPLICATE;
}
void muxClear(jmethodID m, jlocation loc) { if (gMuxTi) gMuxTi->ClearBreakpoint(m, loc); }
}  // namespace

void bpmuxSetEnv(jvmtiEnv* ti) { gMuxTi = ti; }
BpMux& bpmux() {
  static BpMux* mux = new BpMux(muxSet, muxClear);  // nunca se destruye (callbacks al salir del proceso)
  return *mux;
}

}  // namespace insp
