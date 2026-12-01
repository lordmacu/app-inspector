#pragma once
#include <atomic>
#include <cstdint>
#include <cstring>
#include <vector>

namespace insp {

// SPSC de bytes. push nunca bloquea ni aloca; todo o nada por trama. Capacidad 0 rechaza todo.
class Ring {
 public:
  explicit Ring(size_t capacityBytes) : buf_(capacityBytes), cap_(capacityBytes) {}

  bool push(const uint8_t* frame, size_t n) {
    uint64_t h = head_.load(std::memory_order_relaxed), t = tail_.load(std::memory_order_acquire);
    if (cap_ == 0 || n > cap_ - (h - t)) { dropped_.fetch_add(1, std::memory_order_relaxed); return false; }
    size_t pos = h % cap_, first = n < cap_ - pos ? n : cap_ - pos;
    std::memcpy(&buf_[pos], frame, first);
    std::memcpy(&buf_[0], frame + first, n - first);
    head_.store(h + n, std::memory_order_release);
    return true;
  }

  // Consumidor: vuelca todo lo disponible al final de out.
  size_t drainTo(std::vector<uint8_t>& out) {
    if (cap_ == 0) return 0;
    uint64_t t = tail_.load(std::memory_order_relaxed), h = head_.load(std::memory_order_acquire);
    size_t n = (size_t)(h - t), pos = t % cap_, first = n < cap_ - pos ? n : cap_ - pos;
    out.insert(out.end(), buf_.begin() + pos, buf_.begin() + pos + first);
    out.insert(out.end(), buf_.begin(), buf_.begin() + (n - first));
    tail_.store(h, std::memory_order_release);
    return n;
  }

  uint64_t dropped() const { return dropped_.load(std::memory_order_relaxed); }

 private:
  std::vector<uint8_t> buf_;
  size_t cap_;
  std::atomic<uint64_t> head_{0}, tail_{0}, dropped_{0};
};

}  // namespace insp
