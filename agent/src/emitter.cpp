#include "emitter.h"

#include <errno.h>
#include <fcntl.h>
#include <sys/socket.h>
#include <unistd.h>

#include <algorithm>
#include <cstdlib>
#include <mutex>
#include <new>

#include "ring.h"
#include "wire.h"

namespace insp {

namespace {

constexpr int kMaxRings = 4096;
constexpr uint32_t kClaimRetryEvents = 1024;  // tras un malloc fallido, el hilo descarta (contando) N eventos antes de reintentar
constexpr unsigned kShrinkEvery = 250;        // ~5 s de iteraciones: devolver la memoria de los buferes del emisor
enum : int { kFree = 0, kOwned = 1, kRetiring = 2 };

// Un ring por hilo; al morir el hilo se marca kRetiring y el emisor lo devuelve a kFree tras drenarlo (se recicla).
struct RingSlot {
  Ring ring{kRingBytes};
  std::atomic<int> state{kOwned};
};
std::atomic<RingSlot*> gSlots[kMaxRings];
std::atomic<int> gSlotCount{0};
std::atomic<uint64_t> gNoRingDropped{0};

thread_local bool tDead;  // trivial: sigue valido despues de los destructores del hilo

struct ThreadRing {
  RingSlot* s = nullptr;
  uint32_t retryIn = 0;
  ~ThreadRing() {
    tDead = true;  // un callback posterior no puede volver a escribir en un ring ya devuelto (seria un 2do productor)
    if (s) s->state.store(kRetiring, std::memory_order_release);
    s = nullptr;
  }
};
thread_local ThreadRing tRing;

// Sin excepciones posibles: malloc comprobado + placement new de un constructor noexcept.
RingSlot* claimRing() noexcept {
  int n = std::min(gSlotCount.load(std::memory_order_acquire), kMaxRings);
  for (int i = 0; i < n; i++) {
    RingSlot* s = gSlots[i].load(std::memory_order_acquire);
    int f = kFree;
    if (s && s->state.compare_exchange_strong(f, kOwned, std::memory_order_acq_rel)) return s;
  }
  if (gSlotCount.load(std::memory_order_relaxed) >= kMaxRings) return nullptr;
  void* mem = std::malloc(sizeof(RingSlot));
  if (!mem) return nullptr;
  auto* s = new (mem) RingSlot;
  if (!s->ring.ok()) { s->~RingSlot(); std::free(mem); return nullptr; }
  int i = gSlotCount.fetch_add(1, std::memory_order_acq_rel);
  if (i >= kMaxRings) { s->~RingSlot(); std::free(mem); return nullptr; }
  gSlots[i].store(s, std::memory_order_release);
  return s;
}

std::mutex gClientMu;
int gClientFd = -1;
uint64_t gClientGen = 0;  // cambia en cada attach/detach: el emisor detecta cliente nuevo aunque se repita el fd

uint32_t rd32(const uint8_t* p) { return p[0] | p[1] << 8 | p[2] << 16 | static_cast<uint32_t>(p[3]) << 24; }
uint64_t rd64(const uint8_t* p) { return rd32(p) | static_cast<uint64_t>(rd32(p + 4)) << 32; }

// Bytes efectivamente enviados (== n si todo salio). Bloqueante y sin timeout: un cliente muerto da EPIPE/EOF y el
// servidor destraba un envio en curso con shutdown().
size_t sendAll(int fd, const uint8_t* p, size_t n) {
  size_t off = 0;
  while (off < n) {
    ssize_t k = send(fd, p + off, n - off, MSG_NOSIGNAL);  // sin SIGPIPE: nunca tumbar la app
    if (k < 0 && errno == EINTR) continue;
    if (k <= 0) break;
    off += static_cast<size_t>(k);
  }
  return off;
}

void closeClient(int& fd) {
  if (fd < 0) return;
  shutdown(fd, SHUT_RDWR);  // el servidor ve EOF en su lectura y libera la conexion
  close(fd);
  fd = -1;
}

}  // namespace

void appendWithDefs(std::vector<uint8_t>& out, const std::vector<uint8_t>& src, std::unordered_set<uint64_t>& sent) {
  WireWriter w(out);
  for (size_t p = 0; p + 5 <= src.size();) {
    size_t len = rd32(&src[p]);
    if (len < 1 || p + 4 + len > src.size()) break;
    uint8_t type = src[p + 4];
    if ((type == 3 || type == 4) && len >= 1 + 8 + 4 + 2 + 8) {
      uint64_t key = rd64(&src[p + 4 + 1 + 8 + 4 + 2]);
      if (sent.insert(key).second) {
        const auto* m = reinterpret_cast<const MethodInfo*>(static_cast<uintptr_t>(key));
        w.begin(2); w.u64(key); w.str(m->cls); w.str(m->name); w.str(m->sig); w.end();
      }
    }
    out.insert(out.end(), src.begin() + p, src.begin() + p + 4 + len);
    p += 4 + len;
  }
}

uint64_t appendBounded(std::vector<uint8_t>& backlog, const std::vector<uint8_t>& src, size_t cap) {
  uint64_t dropped = 0;
  for (size_t p = 0; p + 4 <= src.size();) {
    size_t n = 4 + rd32(&src[p]);
    if (p + n > src.size()) break;
    if (backlog.size() + n <= cap) backlog.insert(backlog.end(), src.begin() + p, src.begin() + p + n);
    else dropped++;
    p += n;
  }
  return dropped;
}

uint64_t countLostFrames(const std::vector<uint8_t>& b, size_t sentBytes) {
  uint64_t lost = 0;
  for (size_t p = 0; p + 5 <= b.size();) {
    size_t n = 4 + static_cast<size_t>(rd32(&b[p]));
    if (n < 5 || p + n > b.size()) break;
    uint8_t type = b[p + 4];
    if (p + n > sentBytes && type != 1 && type != 2 && type != 5) lost++;
    p += n;
  }
  return lost;
}

bool threadExiting() noexcept { return tDead; }

void touchThreadRing() noexcept { (void)tRing.s; }

void countDropped() noexcept { gNoRingDropped.fetch_add(1, std::memory_order_relaxed); }

bool emit(const uint8_t* frame, size_t n) noexcept {
  if (tDead) { countDropped(); return false; }
  ThreadRing& tr = tRing;
  if (!tr.s) {
    if (tr.retryIn > 0) { tr.retryIn--; countDropped(); return false; }
    tr.s = claimRing();
    if (!tr.s) { tr.retryIn = kClaimRetryEvents; countDropped(); return false; }
  }
  return tr.s->ring.push(frame, n);
}

void emitterAttach(int fd) {
  std::lock_guard<std::mutex> g(gClientMu);
  gClientFd = fd;
  gClientGen++;
}

void emitterDetach(int fd) {
  std::lock_guard<std::mutex> g(gClientMu);
  if (gClientFd == fd) { gClientFd = -1; gClientGen++; }
}

void emitterLoop(uint32_t pid, std::string process, const std::atomic<bool>* captureOn) {
  std::vector<uint8_t> chunk, out, backlog;
  std::unordered_set<uint64_t> sent;
  // lost: tramas perdidas fuera de los rings (backlog lleno, envio cortado, sin memoria); se suman a DROPPED.
  uint64_t lost = 0, lastDropped = 0, curGen = 0;
  int fd = -1;  // dup propio del cliente: se usa sin tener gClientMu tomado
  bool needHello = false;
  for (unsigned iter = 1;; iter++) {
    usleep(20 * 1000);
    try {
      chunk.clear();
      uint64_t dropped = gNoRingDropped.load(std::memory_order_relaxed);
      int n = std::min(gSlotCount.load(std::memory_order_acquire), kMaxRings);
      for (int i = 0; i < n; i++) {
        RingSlot* s = gSlots[i].load(std::memory_order_acquire);
        if (!s) continue;
        int st = s->state.load(std::memory_order_acquire);  // leer antes de drenar: si ya se retiro, todo lo suyo esta visible
        s->ring.drainTo(chunk);
        dropped += s->ring.dropped();
        if (st == kRetiring) s->state.store(kFree, std::memory_order_release);
      }

      {
        std::lock_guard<std::mutex> g(gClientMu);
        if (gClientGen != curGen) {  // cliente nuevo o desconectado
          curGen = gClientGen;
          if (fd >= 0) close(fd);  // el servidor ya hizo shutdown del socket
          fd = gClientFd >= 0 ? fcntl(gClientFd, F_DUPFD_CLOEXEC, 0) : -1;
          if (gClientFd >= 0 && fd < 0) shutdown(gClientFd, SHUT_RDWR);  // sin fd propio no se le puede servir
          needHello = fd >= 0;
          sent.clear();
          lastDropped = 0;
        }
      }

      if (fd < 0) {
        lost += appendBounded(backlog, chunk);
      } else {
        out.clear();
        if (needHello) {
          WireWriter w(out);
          w.begin(1); w.u16(1); w.u32(pid); w.str(process); w.u8(captureOn->load() ? 1 : 0); w.end();
          appendWithDefs(out, backlog, sent);
          backlog.clear();
          backlog.shrink_to_fit();
          needHello = false;
        }
        appendWithDefs(out, chunk, sent);
        dropped += lost;
        if (dropped != lastDropped) {
          WireWriter w(out);
          w.begin(5); w.u64(dropped); w.end();
          lastDropped = dropped;
        }
        if (!out.empty()) {
          size_t k = sendAll(fd, out.data(), out.size());
          if (k < out.size()) {  // cliente caido: lo que no llego entero se cuenta
            lost += countLostFrames(out, k);
            closeClient(fd);
          }
        }
      }

      if (iter % kShrinkEvery == 0) {
        chunk.clear(); chunk.shrink_to_fit();
        out.clear(); out.shrink_to_fit();
        if (backlog.empty()) backlog.shrink_to_fit();
      }
    } catch (...) {
      // Sin memoria (u otra excepcion): se suelta todo lo acumulado y se cuenta. Se corta al cliente: el estado de
      // `sent` ya no es fiable y el Inspector puede reconectar.
      lost += countLostFrames(chunk, 0) + countLostFrames(backlog, 0);
      std::vector<uint8_t>().swap(chunk);
      std::vector<uint8_t>().swap(out);
      std::vector<uint8_t>().swap(backlog);
      sent.clear();
      needHello = false;
      closeClient(fd);
    }
  }
}

}  // namespace insp
