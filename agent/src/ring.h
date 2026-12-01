#pragma once
#include <atomic>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <sys/mman.h>
#include <vector>

namespace insp {

// SPSC de bytes. push nunca bloquea, nunca aloca ni lanza; todo o nada por trama. Capacidad 0 rechaza todo.
// El bufer es un mmap anonimo propio (no del heap): las paginas se tocan solo al escribir y releaseMemory puede
// devolverlas con MADV_DONTNEED sin romper nada del allocator (con MTE, las paginas del heap llevan etiquetas que
// MADV_DONTNEED pondria en cero bajo un puntero etiquetado). Si mmap falla la capacidad queda en 0 y ok() es false.
class Ring {
 public:
  explicit Ring(size_t capacityBytes) noexcept : buf_(map(capacityBytes)), cap_(buf_ ? capacityBytes : 0) {}
  ~Ring() { if (buf_) munmap(buf_, mappedBytes(cap_)); }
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
    out.reserve(out.size() + n);  // todo o nada: si lanza, ni out ni el ring cambian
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
  // Lugar libre para el productor (solo puede crecer mientras el productor no empuja: el consumidor libera).
  size_t freeBytes() const { size_t u = used(); return u < cap_ ? cap_ - u : 0; }

  // Solo sin productor ni consumidor activos (slot retirado y ya drenado): vacia el ring y devuelve al sistema sus
  // paginas (MADV_DONTNEED sobre el tramo alineado a pagina). Los descartes acumulados se conservan.
  void releaseMemory() noexcept {
    head_.store(0, std::memory_order_relaxed);
    tail_.store(0, std::memory_order_relaxed);
    if (!buf_ || cap_ == 0) return;
    madvise(buf_, mappedBytes(cap_), MADV_DONTNEED);  // mapeo propio, alineado a pagina
  }

 private:
  static size_t mappedBytes(size_t n) {
    const size_t page = 4096;
    return (n + page - 1) & ~(page - 1);
  }
  static uint8_t* map(size_t n) noexcept {
    if (!n) return nullptr;
    void* p = mmap(nullptr, mappedBytes(n), PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    return p == MAP_FAILED ? nullptr : static_cast<uint8_t*>(p);
  }

  uint8_t* buf_;
  size_t cap_;
  std::atomic<uint64_t> head_{0}, tail_{0}, dropped_{0};
};

}  // namespace insp
