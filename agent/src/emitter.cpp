#include "emitter.h"

#include <errno.h>
#include <fcntl.h>
#include <sys/socket.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <condition_variable>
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

// Un par de rings (traza, ganchos) por hilo; al morir el hilo se marca kRetiring y el emisor lo devuelve a kFree tras
// drenarlo (se recicla).
struct RingSlot {
  Ring trace{kRingBytes};
  Ring hooks{kHookRingBytes};
  std::atomic<int> state{kOwned};
};
std::atomic<RingSlot*> gSlots[kMaxRings];
std::atomic<int> gSlotCount{0};
std::atomic<uint64_t> gNoRingDropped[2];  // por canal (indice = Channel)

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
  if (!s->trace.ok() || !s->hooks.ok()) { s->~RingSlot(); std::free(mem); return nullptr; }
  int i = gSlotCount.fetch_add(1, std::memory_order_acq_rel);
  if (i >= kMaxRings) { s->~RingSlot(); std::free(mem); return nullptr; }
  gSlots[i].store(s, std::memory_order_release);
  return s;
}

// Registro de HOOK_DEF: tramas completas concatenadas (solo crece, acotado por kHookDefRegistryBytes).
std::mutex gHookDefMu;
std::vector<uint8_t> gHookDefs;

std::mutex gClientMu;

// Despertador del emisor: el ciclo normal drena cada 20 ms; un hilo que emite ganchos grandes (red: 8-64 KiB por
// evento) llena su ring de 128 KiB antes. Cuando un ring de ganchos pasa de 1/4 lleno, el productor despierta al
// emisor (notify sin tomar el mutex: un futex wake, no bloquea). Si el aviso se pierde, el emisor despierta igual a los
// 20 ms.
std::mutex gWakeMu;
std::condition_variable gWakeCv;
std::atomic<bool> gWake{false};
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

void writeHello(std::vector<uint8_t>& out, uint32_t pid, std::string_view process, bool captureOn) {
  WireWriter w(out);
  w.begin(MSG_HELLO); w.u16(kProtocolVersion); w.u32(pid); w.str(process); w.u8(captureOn ? 1 : 0); w.end();
}

void writeDropped(std::vector<uint8_t>& out, const DropCounts& d) {
  WireWriter w(out);
  w.begin(MSG_DROPPED); w.u64(d.total()); w.u64(d.trace); w.u64(d.hooks); w.end();
}

DropCounts appendBounded(Backlog& backlog, const std::vector<uint8_t>& src, const BacklogBudget& budget) {
  // Dos pasadas con la misma decision: la primera mide y reserva (puede lanzar sin haber tocado nada), la segunda copia
  // sin realocar. Asi el camino de error del emisor cuenta cada trama una sola vez.
  auto walk = [&](bool copy, DropCounts& dropped) {
    size_t trace = backlog.traceBytes, hooks = backlog.hookBytes, added = 0;
    for (size_t p = 0; p + 5 <= src.size();) {
      size_t n = 4 + static_cast<size_t>(rd32(&src[p]));
      if (n < 5 || p + n > src.size()) break;
      bool isHook = channelOf(src[p + 4]) == Channel::Hooks;
      size_t& used = isHook ? hooks : trace;
      if (used + n <= (isHook ? budget.hooks : budget.trace)) {
        used += n;
        added += n;
        if (copy) backlog.bytes.insert(backlog.bytes.end(), src.begin() + p, src.begin() + p + n);
      } else {
        dropped.add(isHook ? Channel::Hooks : Channel::Trace);
      }
      p += n;
    }
    if (copy) { backlog.traceBytes = trace; backlog.hookBytes = hooks; }
    return added;
  };
  DropCounts dropped;
  size_t added = walk(false, dropped);
  // Crecimiento geometrico (no realocar y copiar todo el backlog en cada tanda), acotado por la suma de presupuestos.
  size_t need = backlog.bytes.size() + added;
  if (need > backlog.bytes.capacity())
    backlog.bytes.reserve(std::max(need, std::min(2 * backlog.bytes.capacity(), budget.trace + budget.hooks)));
  dropped = DropCounts{};
  walk(true, dropped);
  return dropped;
}

DropCounts countLostFrames(const std::vector<uint8_t>& b, size_t sentBytes) {
  DropCounts lost;
  for (size_t p = 0; p + 5 <= b.size();) {
    size_t n = 4 + static_cast<size_t>(rd32(&b[p]));
    if (n < 5 || p + n > b.size()) break;
    uint8_t type = b[p + 4];
    if (p + n > sentBytes && type != MSG_HELLO && type != MSG_METHOD_DEF && type != MSG_DROPPED && type != MSG_HOOK_DEF)
      lost.add(channelOf(type));
    p += n;
  }
  return lost;
}

bool emitterRegisterHookDef(const uint8_t* frame, size_t len) noexcept {
  if (!frame || len < 5 || 4 + static_cast<size_t>(rd32(frame)) != len || frame[4] != MSG_HOOK_DEF) {
    countDropped(Channel::Hooks);
    return false;
  }
  try {
    std::lock_guard<std::mutex> g(gHookDefMu);
    if (gHookDefs.size() + len > kHookDefRegistryBytes) {
      countDropped(Channel::Hooks);
      return false;
    }
    gHookDefs.insert(gHookDefs.end(), frame, frame + len);
    return true;
  } catch (...) {
    countDropped(Channel::Hooks);
    return false;
  }
}

#ifdef INSPECTOR_TESTING
void emitterResetHookDefsForTest() {
  std::lock_guard<std::mutex> g(gHookDefMu);
  std::vector<uint8_t>().swap(gHookDefs);
}
#endif

void appendHookDefs(std::vector<uint8_t>& out, size_t& sentBytes) {
  std::lock_guard<std::mutex> g(gHookDefMu);
  if (sentBytes < gHookDefs.size()) out.insert(out.end(), gHookDefs.begin() + sentBytes, gHookDefs.end());
  sentBytes = gHookDefs.size();
}

bool threadExiting() noexcept { return tDead; }

void touchThreadRing() noexcept { (void)tRing.s; }

void countDropped(Channel ch) noexcept { gNoRingDropped[static_cast<int>(ch)].fetch_add(1, std::memory_order_relaxed); }

bool emit(const uint8_t* frame, size_t n, Channel ch) noexcept {
  if (tDead) { countDropped(ch); return false; }
  ThreadRing& tr = tRing;
  if (!tr.s) {
    if (tr.retryIn > 0) { tr.retryIn--; countDropped(ch); return false; }
    tr.s = claimRing();
    if (!tr.s) { tr.retryIn = kClaimRetryEvents; countDropped(ch); return false; }
  }
  if (ch != Channel::Hooks) return tr.s->trace.push(frame, n);
  bool ok = tr.s->hooks.push(frame, n);
  if (tr.s->hooks.used() > tr.s->hooks.capacity() / 4 && !gWake.exchange(true, std::memory_order_acq_rel))
    gWakeCv.notify_one();
  return ok;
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

void emitterLoop(uint32_t pid, std::string process, const std::atomic<bool>* captureOn, BacklogBudget budget) {
  std::vector<uint8_t> chunk, out;
  Backlog backlog;
  std::unordered_set<uint64_t> sent;
  // lost: tramas perdidas fuera de los rings (backlog lleno, envio cortado, sin memoria); se suman a DROPPED.
  DropCounts lost, lastDropped;
  uint64_t curGen = 0;
  size_t hookDefsSent = 0;  // bytes del registro de HOOK_DEF ya enviados a este cliente
  int fd = -1;  // dup propio del cliente: se usa sin tener gClientMu tomado
  bool needHello = false;
  for (unsigned iter = 1;; iter++) {
    {
      std::unique_lock<std::mutex> lk(gWakeMu);
      gWakeCv.wait_for(lk, std::chrono::milliseconds(20), [] { return gWake.load(std::memory_order_acquire); });
    }
    gWake.store(false, std::memory_order_release);
    try {
      chunk.clear();
      DropCounts dropped;
      dropped.trace = gNoRingDropped[0].load(std::memory_order_relaxed);
      dropped.hooks = gNoRingDropped[1].load(std::memory_order_relaxed);
      int n = std::min(gSlotCount.load(std::memory_order_acquire), kMaxRings);
      for (int i = 0; i < n; i++) {
        RingSlot* s = gSlots[i].load(std::memory_order_acquire);
        if (!s) continue;
        int st = s->state.load(std::memory_order_acquire);  // leer antes de drenar: si ya se retiro, todo lo suyo esta visible
        s->trace.drainTo(chunk);  // traza antes que ganchos: el THREAD del hilo llega antes que sus HOOK de la tanda
        s->hooks.drainTo(chunk);
        dropped.trace += s->trace.dropped();
        dropped.hooks += s->hooks.dropped();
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
          hookDefsSent = 0;
          lastDropped = DropCounts{};
        }
      }

      if (fd < 0) {
        lost += appendBounded(backlog, chunk, budget);
        chunk.clear();  // ya quedo en el backlog o contada: el camino de error no la vuelve a contar
      } else {
        out.clear();
        bool helloNow = needHello;
        if (helloNow) writeHello(out, pid, process, captureOn->load());
        // Despues de drenar los rings: todo HOOK de esta tanda tiene su HOOK_DEF ya registrado (ver el contrato).
        appendHookDefs(out, hookDefsSent);
        if (helloNow) {
          appendWithDefs(out, backlog.bytes, sent);
          needHello = false;
        }
        appendWithDefs(out, chunk, sent);
        dropped += lost;
        if (dropped != lastDropped) {
          writeDropped(out, dropped);
          lastDropped = dropped;
        }
        if (!out.empty()) {
          size_t k = sendAll(fd, out.data(), out.size());
          if (k < out.size()) {  // cliente caido: lo que no llego entero se cuenta
            lost += countLostFrames(out, k);
            closeClient(fd);
          }
        }
        // Recien ahora: si algo lanzaba antes, el catch contaba el backlog (sus copias en `out` no se cuentan).
        if (helloNow) backlog.release();
      }

      if (iter % kShrinkEvery == 0) {
        chunk.clear(); chunk.shrink_to_fit();
        out.clear(); out.shrink_to_fit();
        if (backlog.bytes.empty()) backlog.bytes.shrink_to_fit();
      }
    } catch (...) {
      // Sin memoria (u otra excepcion): se suelta todo lo acumulado y se cuenta. Se corta al cliente: el estado de
      // `sent` ya no es fiable y el Inspector puede reconectar.
      // appendBounded es todo o nada y chunk se vacia al pasar al backlog: cada trama se cuenta una sola vez.
      lost += countLostFrames(chunk, 0);
      lost += countLostFrames(backlog.bytes, 0);
      std::vector<uint8_t>().swap(chunk);
      std::vector<uint8_t>().swap(out);
      backlog.release();
      sent.clear();
      needHello = false;
      closeClient(fd);
    }
  }
}

}  // namespace insp
