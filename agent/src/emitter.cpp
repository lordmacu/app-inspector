#include "emitter.h"

#include <sys/socket.h>
#include <unistd.h>

#include <algorithm>
#include <mutex>
#include <new>
#include <unordered_set>

#include "ring.h"
#include "wire.h"

namespace insp {

namespace {

constexpr size_t kRingBytes = 512 * 1024;
constexpr size_t kBacklogBytes = 32u << 20;
constexpr int kMaxRings = 4096;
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
  ~ThreadRing() {
    tDead = true;  // un callback posterior no puede volver a escribir en un ring ya devuelto (seria un 2do productor)
    if (s) s->state.store(kRetiring, std::memory_order_release);
    s = nullptr;
  }
};
thread_local ThreadRing tRing;

RingSlot* claimRing() {
  int n = std::min(gSlotCount.load(std::memory_order_acquire), kMaxRings);
  for (int i = 0; i < n; i++) {
    RingSlot* s = gSlots[i].load(std::memory_order_acquire);
    int f = kFree;
    if (s && s->state.compare_exchange_strong(f, kOwned, std::memory_order_acq_rel)) return s;
  }
  int i = gSlotCount.fetch_add(1, std::memory_order_acq_rel);
  if (i >= kMaxRings) return nullptr;
  auto* s = new (std::nothrow) RingSlot;
  gSlots[i].store(s, std::memory_order_release);
  return s;
}

std::mutex gClientMu;
int gClientFd = -1;
uint64_t gClientGen = 0;  // cambia en cada attach/detach: el emisor detecta cliente nuevo aunque se repita el fd

uint32_t rd32(const uint8_t* p) { return p[0] | p[1] << 8 | p[2] << 16 | static_cast<uint32_t>(p[3]) << 24; }
uint64_t rd64(const uint8_t* p) { return rd32(p) | static_cast<uint64_t>(rd32(p + 4)) << 32; }

// Copia tramas completas de src a out; antes del primer ENTER/EXIT de cada key escribe su METHOD_DEF.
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

// Agrega tramas completas al backlog mientras quepan; las que no, cuentan como descartadas.
uint64_t appendBounded(std::vector<uint8_t>& backlog, const std::vector<uint8_t>& src) {
  uint64_t dropped = 0;
  for (size_t p = 0; p + 4 <= src.size();) {
    size_t n = 4 + rd32(&src[p]);
    if (p + n > src.size()) break;
    if (backlog.size() + n <= kBacklogBytes) backlog.insert(backlog.end(), src.begin() + p, src.begin() + p + n);
    else dropped++;
    p += n;
  }
  return dropped;
}

bool sendAll(int fd, const std::vector<uint8_t>& b) {
  for (size_t off = 0; off < b.size();) {
    ssize_t k = send(fd, b.data() + off, b.size() - off, MSG_NOSIGNAL);  // sin SIGPIPE: nunca tumbar la app
    if (k <= 0) return false;
    off += static_cast<size_t>(k);
  }
  return true;
}

}  // namespace

bool threadExiting() { return tDead; }

void countDropped() { gNoRingDropped.fetch_add(1, std::memory_order_relaxed); }

bool emit(const uint8_t* frame, size_t n) {
  if (tDead) { countDropped(); return false; }
  RingSlot* s = tRing.s;
  if (!s) {
    s = claimRing();
    if (!s) { gNoRingDropped.fetch_add(1, std::memory_order_relaxed); return false; }
    tRing.s = s;
  }
  return s->ring.push(frame, n);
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
  uint64_t backlogDropped = 0, lastDropped = 0, curGen = 0;
  for (;;) {
    usleep(20 * 1000);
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

    std::lock_guard<std::mutex> g(gClientMu);
    if (gClientGen != curGen) {  // cliente nuevo o desconectado
      curGen = gClientGen;
      sent.clear();
      lastDropped = 0;
      if (gClientFd >= 0) {
        out.clear();
        WireWriter w(out);
        w.begin(1); w.u16(1); w.u32(pid); w.str(process); w.u8(captureOn->load() ? 1 : 0); w.end();
        appendWithDefs(out, backlog, sent);
        backlog.clear();
        backlog.shrink_to_fit();
        if (!sendAll(gClientFd, out)) { shutdown(gClientFd, SHUT_RDWR); gClientFd = -1; curGen = ++gClientGen; }
      }
    }
    dropped += backlogDropped;
    if (gClientFd < 0) {
      backlogDropped += appendBounded(backlog, chunk);
      continue;
    }
    out.clear();
    appendWithDefs(out, chunk, sent);
    if (dropped != lastDropped) {
      WireWriter w(out);
      w.begin(5); w.u64(dropped); w.end();
      lastDropped = dropped;
    }
    if (!out.empty() && !sendAll(gClientFd, out)) { shutdown(gClientFd, SHUT_RDWR); gClientFd = -1; curGen = ++gClientGen; }
  }
}

}  // namespace insp
