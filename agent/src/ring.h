#pragma once
#include <atomic>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <vector>

namespace insp {

// SPSC de bytes. push nunca bloquea, nunca aloca ni lanza; todo o nada por trama. Capacidad 0 rechaza todo.
// El bufer sale de malloc (sin cero-inicializar: las paginas se tocan solo al escribir); si malloc falla la
// capacidad queda en 0 y ok() es false.
class Ring {
 public:
  explicit Ring(size_t capacityBytes) noexcept
      : buf_(capacityBytes ? static_cast<uint8_t*>(std::malloc(capacityBytes)) : nullptr), cap_(buf_ ? capacityBytes : 0) {}
  ~Ring() { std::free(buf_); }
  Ring(const Ring&) = delete;
  Ring& operator=(const Ring&) = delete;

  bool ok() const { return buf_ != nullptr; }

  bool push(const uint8_t* frame, size_t n) noexcept {
    uint64_t h = head_.load(std::memory_order_relaxed), t = tail_.load(std::memory_order_acquire);
    if (cap_ == 0 || n > cap_ - (h - t)) { dropped_.fetch_add(1, std::memory_order_relaxed); return false; }
    size_t pos = h % cap_, first = n < cap_ - pos ? n : cap_ - pos;
    std::memcpy(buf_ + pos, frame, first);
    std::memcpy(buf_, frame + first, n - first);
    head_.store(h + n, std::memory_order_release);
    return true;
  }

  // Consumidor: vuelca todo lo disponible al final de out (puede lanzar bad_alloc; el ring queda intacto).
  size_t drainTo(std::vector<uint8_t>& out) {
    if (cap_ == 0) return 0;
    uint64_t t = tail_.load(std::memory_order_relaxed), h = head_.load(std::memory_order_acquire);
    size_t n = (size_t)(h - t), pos = t % cap_, first = n < cap_ - pos ? n : cap_ - pos;
    out.insert(out.end(), buf_ + pos, buf_ + pos + first);
    out.insert(out.end(), buf_, buf_ + (n - first));
    tail_.store(h, std::memory_order_release);
    return n;
  }

  uint64_t dropped() const { return dropped_.load(std::memory_order_relaxed); }
  // Bytes encolados sin drenar (aproximado: productor y consumidor corren a la vez).
  size_t used() const {
    return (size_t)(head_.load(std::memory_order_relaxed) - tail_.load(std::memory_order_relaxed));
  }
  size_t capacity() const { return cap_; }

 private:
  uint8_t* buf_;
  size_t cap_;
  std::atomic<uint64_t> head_{0}, tail_{0}, dropped_{0};
};

}  // namespace insp
