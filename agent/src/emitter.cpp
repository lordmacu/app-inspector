#include "emitter.h"

#include <errno.h>
#include <fcntl.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <new>

#include "ring.h"
#include "wire.h"

namespace insp {

namespace {

constexpr int kMaxRings = 4096;
constexpr uint32_t kClaimRetryEvents = 1024;  // tras un malloc fallido, el hilo descarta (contando) N eventos antes de reintentar
constexpr uint64_t kShrinkEveryNs = 5000000000ull;  // cada 5 s: devolver la memoria de los buferes del emisor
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
std::atomic<uint64_t> gDropWhy[static_cast<int>(DropWhy::Count)];
std::atomic<void (*)()> gTick{nullptr};
std::atomic<void (*)(std::vector<uint8_t>&)> gCaptureSummaries{nullptr};
std::atomic<void (*)(std::vector<uint8_t>&)> gStateFlush{nullptr};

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
// Nunca se libera: sin destructor estatico al salir mientras el emisor o un callback lo usan.
std::vector<uint8_t>& gHookDefs = *new std::vector<uint8_t>;

std::mutex gClientMu;
// Cola de respuestas (emitterQueueReply). La protege gClientMu: "sin cliente" y el vaciado de emitterDetach van juntos
// con el cambio de cliente, sin un segundo mutex que ordenar. Nunca se libera (como gHookDefs).
std::vector<uint8_t>& gReplies = *new std::vector<uint8_t>;
size_t gReplySmall = 0, gReplyMem = 0;  // bytes de gReplies por presupuesto (HOOKS_RESULT / memoria); bajo gClientMu
std::atomic<uint32_t> gCaps{0}, gCapsVer{0};

// Despertador del emisor: el ciclo normal drena cada 20 ms; un hilo que emite ganchos grandes (red: 8-64 KiB por
// evento) llena su ring de 128 KiB antes. Cuando un ring de ganchos pasa de 1/4 lleno, el productor despierta al
// emisor (notify sin tomar el mutex: un futex wake, no bloquea). Si el aviso se pierde, el emisor despierta igual a los
// 20 ms.
std::mutex gWakeMu;
std::condition_variable& gWakeCv = *new std::condition_variable;  // el emisor espera en ella hasta el final del proceso
std::atomic<bool> gWake{false};
int gClientFd = -1;
uint64_t gClientGen = 0;  // cambia en cada attach/detach: el emisor detecta cliente nuevo aunque se repita el fd

uint32_t rd32(const uint8_t* p) { return p[0] | p[1] << 8 | p[2] << 16 | static_cast<uint32_t>(p[3]) << 24; }
uint64_t rd64(const uint8_t* p) { return rd32(p) | static_cast<uint64_t>(rd32(p + 4)) << 32; }

std::atomic<size_t> gIndirect{0};  // bytes fuera del ring sin drenar
std::atomic<uint64_t> gIndirectN{0}, gIndirectRescued{0};  // tramas fuera del ring; de esas, las que no cabian en el ring

void wr32(uint8_t* p, uint32_t v) { for (int i = 0; i < 4; i++) p[i] = static_cast<uint8_t>(v >> (8 * i)); }
void wr64(uint8_t* p, uint64_t v) { for (int i = 0; i < 8; i++) p[i] = static_cast<uint8_t>(v >> (8 * i)); }

// Copia propia de la trama + marcador. false (sin tocar nada) si no hay presupuesto o memoria.
bool indirectCopy(const uint8_t* frame, size_t n, uint8_t (&m)[kIndirectMarkerBytes]) noexcept {
  if (gIndirect.fetch_add(n, std::memory_order_relaxed) + n > kIndirectBudget) {
    gIndirect.fetch_sub(n, std::memory_order_relaxed);
    return false;
  }
  auto* p = static_cast<uint8_t*>(std::malloc(n));
  if (!p) { gIndirect.fetch_sub(n, std::memory_order_relaxed); return false; }
  std::memcpy(p, frame, n);
  wr32(m, kIndirectMarkerBytes - 4);
  m[4] = kMsgIndirect;
  wr64(m + 5, static_cast<uint64_t>(reinterpret_cast<uintptr_t>(p)));
  wr32(m + 13, static_cast<uint32_t>(n));
  return true;
}

uint8_t* markerPtr(const uint8_t* m, size_t& n) {
  n = rd32(m + 13);
  return reinterpret_cast<uint8_t*>(static_cast<uintptr_t>(rd64(m + 5)));
}

void releaseIndirect(uint8_t* p, size_t n) {
  std::free(p);
  gIndirect.fetch_sub(n, std::memory_order_relaxed);
}

bool isMarker(const std::vector<uint8_t>& b, size_t p, size_t len) {
  return len == kIndirectMarkerBytes - 4 && b[p + 4] == kMsgIndirect;
}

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

// Envio sin bloquear: lo que el socket no acepta queda en `pend` (empieza siempre en un borde de trama; `off` = bytes
// ya enviados). Asi un cliente lento no frena el drenado de los rings (los hilos de la app no descartan mientras el
// emisor espera al socket). false si el cliente se cayo.
bool sendSome(int fd, std::vector<uint8_t>& pend, size_t& off) {
  while (off < pend.size()) {
    ssize_t k = send(fd, pend.data() + off, pend.size() - off, MSG_NOSIGNAL | MSG_DONTWAIT);
    if (k < 0 && errno == EINTR) continue;
    if (k < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) return true;
    if (k <= 0) return false;
    off += static_cast<size_t>(k);
  }
  return true;
}

// Suelta del frente de `pend` las tramas ya enviadas enteras (se compacta en un borde de trama).
void compactSent(std::vector<uint8_t>& pend, size_t& off) {
  if (off == pend.size()) { pend.clear(); off = 0; return; }
  if (off < (1u << 20)) return;
  size_t b = 0;
  while (b + 4 <= pend.size()) {
    size_t n = 4 + static_cast<size_t>(rd32(&pend[b]));
    if (b + n > off) break;
    b += n;
  }
  pend.erase(pend.begin(), pend.begin() + static_cast<std::ptrdiff_t>(b));
  off -= b;
}

// Recorre `pend` por tramas. insertAt = primer borde de trama en lo no enviado (nunca dentro de la trama a medio enviar),
// o justo despues de la ultima trama de control no enviada si la hay: solo las tramas de datos comunes (ENTER, EXIT, THREAD,
// HOOK, METHOD_DEF: una respuesta no depende de ellas) y DROPPED (se emite en cada vuelta con descartes, si no las respuestas nunca adelantarian) se pueden adelantar; HELLO, HOOK_DEF, otras respuestas... conservan su lugar. ctlBytes = bytes pendientes
// que no son de datos (la trama a medio enviar cuenta entera como control).
struct PendScan { size_t insertAt, ctlBytes; };
PendScan scanPend(const std::vector<uint8_t>& pend, size_t off) {
  PendScan r{pend.size(), 0};
  bool found = false;
  for (size_t b = 0; b + 5 <= pend.size();) {
    size_t n = 4 + static_cast<size_t>(rd32(&pend[b]));
    if (n < 5 || b + n > pend.size()) break;
    uint8_t t = pend[b + 4];
    bool data = t == MSG_ENTER || t == MSG_EXIT || t == MSG_THREAD || t == MSG_HOOK || t == MSG_DROPPED ||  // DROPPED: contadores acumulados, el ultimo manda
                t == MSG_METHOD_DEF;  // la traza define metodos todo el rato: si frenara, la respuesta volveria al final de pend
    if (b >= off) {
      if (!found) { found = true; r.insertAt = b; }
      if (!data) { r.insertAt = b + n; r.ctlBytes += n; }
    } else if (b + n > off) {
      r.ctlBytes += b + n - off;
    }
    b += n;
  }
  return r;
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
    if (p + n > sentBytes && type != MSG_HELLO && type != MSG_METHOD_DEF && type != MSG_DROPPED && type != MSG_HOOK_DEF &&
        type != MSG_HOOKS_RESULT && type != MSG_NATIVE_LIBS && type != kMsgIndirect && (type < MSG_AGENT_CAPS || type > MSG_ALLOC_STATS))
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

bool emitterQueueReply(const uint8_t* frame, size_t len) noexcept {
  if (!frame || len < 5 || len > kReplyMaxBytes || 4 + static_cast<size_t>(rd32(frame)) != len) return false;
  try {
    std::lock_guard<std::mutex> g(gClientMu);
    if (gClientFd < 0 || gReplySmall + len > kReplyQueueBytes) return false;
    gReplies.insert(gReplies.end(), frame, frame + len);
    gReplySmall += len;
    return true;
  } catch (...) {
    return false;
  }
}

uint64_t emitterClientGen() noexcept {
  std::lock_guard<std::mutex> g(gClientMu);
  return gClientGen;
}

bool emitterReply(uint64_t gen, const uint8_t* frame, size_t n) noexcept {
  if (!frame || n < 5 || n > kMemReplyMaxBytes || 4 + static_cast<size_t>(rd32(frame)) != n) return false;
  try {
    std::lock_guard<std::mutex> g(gClientMu);
    size_t room = kMemReplyQueueBytes - (frame[4] == MSG_REPLY_STATUS ? 0 : kMemStatusReserve);  // reserva solo para el cierre
    if (gClientFd < 0 || gen != gClientGen || gReplyMem + n > room) return false;
    gReplies.insert(gReplies.end(), frame, frame + n);
    gReplyMem += n;
    return true;
  } catch (...) {
    return false;
  }
}

#ifdef INSPECTOR_TESTING
void emitterResetCapsForTest() { gCaps.store(0); gCapsVer.store(0); }
#endif

void emitterSetCaps(uint32_t bits) noexcept {
  gCaps.store(bits, std::memory_order_release);
  gCapsVer.fetch_add(1, std::memory_order_release);
}

void writeAgentCapsFrame(std::vector<uint8_t>& out, uint32_t bits) {
  WireWriter w(out);
  w.begin(MSG_AGENT_CAPS); w.u32(bits); w.end();
}

static std::atomic<uint64_t> gStallNs{10000000000ull};  // cliente vivo pero sin aceptar un byte durante esto = muerto
#ifdef INSPECTOR_TESTING
void emitterSetStallNsForTest(uint64_t ns) { gStallNs.store(ns); }
static std::atomic<bool> gStopForTest{false};
void emitterStopForTest() {
  gStopForTest.store(true);
  gWake.store(true);
  gWakeCv.notify_one();
}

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

static std::atomic<uint64_t> gEmitterLoopNs{0};  // CLOCK_MONOTONIC de la ultima vuelta del emisor
static std::atomic<size_t> gEmitterPend{0};      // bytes pendientes de enviar al cliente

static uint64_t monoNs() {
  timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return static_cast<uint64_t>(t.tv_sec) * 1000000000ull + static_cast<uint64_t>(t.tv_nsec);
}

size_t hookRingFree() noexcept {
  if (tDead) return 0;
  RingSlot* s = tRing.s;
  return s ? s->hooks.freeBytes() : kHookRingBytes;
}

size_t indirectBytes() noexcept { return gIndirect.load(std::memory_order_relaxed); }
uint64_t indirectFrames() noexcept { return gIndirectN.load(std::memory_order_relaxed); }
uint64_t indirectRescued() noexcept { return gIndirectRescued.load(std::memory_order_relaxed); }

size_t hookRoom() noexcept {
  size_t ring = hookRingFree();
  if (ring < kIndirectMarkerBytes) return ring;  // ni el marcador cabe
  size_t used = gIndirect.load(std::memory_order_relaxed);
  return std::max(ring, used < kIndirectBudget ? kIndirectBudget - used : size_t{0});
}

bool makeIndirect(const uint8_t* frame, size_t n, std::vector<uint8_t>& marker) noexcept {
  uint8_t m[kIndirectMarkerBytes];
  if (!indirectCopy(frame, n, m)) return false;
  try {
    marker.assign(m, m + sizeof m);
  } catch (...) {
    size_t k = 0;
    releaseIndirect(markerPtr(m, k), k);
    return false;
  }
  return true;
}

void expandIndirect(const std::vector<uint8_t>& src, std::vector<uint8_t>& out) {
  size_t need = 0;
  bool any = false;
  for (size_t p = 0; p + 5 <= src.size();) {
    size_t len = rd32(&src[p]);
    if (len < 1 || p + 4 + len > src.size()) break;
    if (isMarker(src, p, len)) { any = true; need += rd32(&src[p + 13]); }
    else need += 4 + len;
    p += 4 + len;
  }
  if (!any) { out.insert(out.end(), src.begin(), src.end()); return; }
  out.reserve(out.size() + need);  // si lanza, src y sus buferes quedan intactos
  for (size_t p = 0; p + 5 <= src.size();) {
    size_t len = rd32(&src[p]);
    if (len < 1 || p + 4 + len > src.size()) break;
    if (isMarker(src, p, len)) {
      size_t n = 0;
      uint8_t* b = markerPtr(&src[p], n);
      out.insert(out.end(), b, b + n);  // sin realocar (reservado)
      releaseIndirect(b, n);
    } else {
      out.insert(out.end(), src.begin() + p, src.begin() + p + 4 + len);
    }
    p += 4 + len;
  }
}

void freeIndirect(const std::vector<uint8_t>& src, DropCounts& lost) noexcept {
  for (size_t p = 0; p + 5 <= src.size();) {
    size_t len = rd32(&src[p]);
    if (len < 1 || p + 4 + len > src.size()) break;
    if (isMarker(src, p, len)) {
      size_t n = 0;
      uint8_t* b = markerPtr(&src[p], n);
      releaseIndirect(b, n);
      lost.add(Channel::Hooks);
    }
    p += 4 + len;
  }
}

uint64_t emitterLagNs() noexcept {
  uint64_t last = gEmitterLoopNs.load(std::memory_order_relaxed), now = monoNs();
  return last && now > last ? now - last : 0;
}

size_t emitterPendBytes() noexcept { return gEmitterPend.load(std::memory_order_relaxed); }

void countDropped(Channel ch) noexcept { countDropped(ch, DropWhy::Other); }

void countDropped(Channel ch, DropWhy why) noexcept {
  gNoRingDropped[static_cast<int>(ch)].fetch_add(1, std::memory_order_relaxed);
  gDropWhy[static_cast<int>(why)].fetch_add(1, std::memory_order_relaxed);
}

uint64_t droppedFor(DropWhy why) noexcept { return gDropWhy[static_cast<int>(why)].load(std::memory_order_relaxed); }

const char* dropWhyName(DropWhy why) noexcept {
  static const char* const kNames[] = {"otro", "ocupado", "tope-caliente", "tope-excepciones", "ambiguo", "desalojado",
                                       "sin-profundidad", "sin-local-frame", "excepcion-c++", "cache-llena", "sin-ring"};
  static_assert(sizeof kNames / sizeof kNames[0] == static_cast<size_t>(DropWhy::Count), "un nombre por motivo");
  return kNames[static_cast<int>(why)];
}

uint64_t ringFullDropped(Channel ch) noexcept {
  uint64_t n = 0;
  int c = std::min(gSlotCount.load(std::memory_order_acquire), kMaxRings);
  for (int i = 0; i < c; i++)
    if (RingSlot* s = gSlots[i].load(std::memory_order_acquire)) n += (ch == Channel::Hooks ? s->hooks : s->trace).dropped();
  return n;
}

void emitterSetTick(void (*fn)()) noexcept { gTick.store(fn, std::memory_order_release); }
void emitterSetCaptureSummaries(void (*fn)(std::vector<uint8_t>& out)) noexcept {
  gCaptureSummaries.store(fn, std::memory_order_release);
}
void emitterSetStateFlush(void (*fn)(std::vector<uint8_t>& out)) noexcept { gStateFlush.store(fn, std::memory_order_release); }

bool emit(const uint8_t* frame, size_t n, Channel ch) noexcept {
  if (tDead) { countDropped(ch, DropWhy::NoRing); return false; }
  ThreadRing& tr = tRing;
  if (!tr.s) {
    if (tr.retryIn > 0) { tr.retryIn--; countDropped(ch, DropWhy::NoRing); return false; }
    tr.s = claimRing();
    if (!tr.s) { tr.retryIn = kClaimRetryEvents; countDropped(ch, DropWhy::NoRing); return false; }
  }
  if (ch != Channel::Hooks) return tr.s->trace.push(frame, n);
  bool ok;
  uint8_t m[kIndirectMarkerBytes];
  // Grande, o que no cabe en el ring (el emisor va atrasado): fuera del ring; el marcador conserva el orden del hilo.
  bool fits = n <= tr.s->hooks.freeBytes();
  if ((n >= kIndirectMin || !fits) && indirectCopy(frame, n, m)) {
    gIndirectN.fetch_add(1, std::memory_order_relaxed);
    if (!fits) gIndirectRescued.fetch_add(1, std::memory_order_relaxed);
    ok = tr.s->hooks.push(m, sizeof m);
    if (!ok) { size_t k = 0; releaseIndirect(markerPtr(m, k), k); }  // ring lleno: descarte ya contado por el ring
  } else {
    ok = tr.s->hooks.push(frame, n);
  }
  // Despertar al emisor si el ring pasa de 1/4 o si lo de fuera del ring pasa de 1/8 de su presupuesto.
  bool full = tr.s->hooks.used() > tr.s->hooks.capacity() / 4 || gIndirect.load(std::memory_order_relaxed) > kIndirectBudget / 8;
  if (full && !gWake.exchange(true, std::memory_order_acq_rel)) gWakeCv.notify_one();
  return ok;
}

void emitterAttach(int fd) {
  std::lock_guard<std::mutex> g(gClientMu);
  gClientFd = fd;
  gClientGen++;
}

void emitterDetach(int fd) {
  std::lock_guard<std::mutex> g(gClientMu);
  if (gClientFd == fd) { gClientFd = -1; gClientGen++; gReplies.clear(); gReplySmall = gReplyMem = 0; }
}

void emitterLoop(uint32_t pid, std::string process, const std::atomic<bool>* captureOn, BacklogBudget budget) {
  std::vector<uint8_t> chunk, out, replies;
  std::vector<uint8_t> hooksTmp;  // ring de ganchos drenado, con marcadores de tramas fuera del ring
  std::vector<uint8_t> pend;  // enviado en parte al cliente actual (ver sendSome)
  size_t pendOff = 0;
  // Por encima de esto (cliente que no lee) no se agrega mas traza a `pend` (se cuenta como descartada); nunca se bloquea.
  constexpr size_t kPendMax = 8u << 20;
  Backlog backlog;
  std::unordered_set<uint64_t> sent;
  // lost: tramas perdidas fuera de los rings (backlog lleno, envio cortado, sin memoria); se suman a DROPPED.
  DropCounts lost, lastDropped;
  uint64_t curGen = 0;
  size_t hookDefsSent = 0;  // bytes del registro de HOOK_DEF ya enviados a este cliente
  int fd = -1;  // dup propio del cliente: se usa sin tener gClientMu tomado
  bool needHello = false;
  uint32_t capsSent = 0;  // gCapsVer ya mandado a este cliente
  uint64_t lastShrink = monoNs();
  uint64_t lastProgress = lastShrink;  // ultima vez que el cliente acepto bytes (o no habia nada pendiente)
  for (;;) {
    {
      std::unique_lock<std::mutex> lk(gWakeMu);
      auto wait = std::chrono::milliseconds(pend.empty() ? 20 : 2);  // con envio pendiente, reintentar pronto
      gWakeCv.wait_for(lk, wait, [] { return gWake.load(std::memory_order_acquire); });
    }
    gWake.store(false, std::memory_order_release);
#ifdef INSPECTOR_TESTING
    if (gStopForTest.exchange(false)) {
      if (fd >= 0) close(fd);
      return;
    }
#endif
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
        hooksTmp.clear();
        s->hooks.drainTo(hooksTmp);
        expandIndirect(hooksTmp, chunk);  // si lanza, el catch libera y cuenta lo de hooksTmp
        hooksTmp.clear();
        dropped.trace += s->trace.dropped();
        dropped.hooks += s->hooks.dropped();
        if (st == kRetiring) {
          // Sin productor (el hilo murio) y ya drenado: se devuelven sus paginas antes de reciclarlo, para que el RSS no
          // quede en el pico de hilos que alguna vez emitieron.
          s->trace.releaseMemory();
          s->hooks.releaseMemory();
          s->state.store(kFree, std::memory_order_release);
        }
      }

      // Resumenes de las capturas (a lo sumo uno por segundo y gancho), detras de lo drenado de los rings.
      if (auto fn = gCaptureSummaries.load(std::memory_order_acquire)) fn(chunk);
      if (auto fn = gStateFlush.load(std::memory_order_acquire)) fn(chunk);

      // Cliente lento: con lo pendiente por encima del tope no se agrega mas traza (se cuenta como descartada) y las respuestas
      // adelantan a los datos encolados. El envio nunca bloquea.
      size_t backlogNow = pend.size() - pendOff;
      bool overCap = backlogNow > kPendMax;
      PendScan scan{pend.size(), 0};
      if (fd >= 0 && backlogNow > 0) scan = scanPend(pend, pendOff);
      {
        std::lock_guard<std::mutex> g(gClientMu);
        if (gClientGen != curGen) {  // cliente nuevo o desconectado
          curGen = gClientGen;
          if (fd >= 0) close(fd);  // el servidor ya hizo shutdown del socket
          lost += countLostFrames(pend, pendOff);  // lo que no llego entero al cliente anterior
          pend.clear();
          pendOff = 0;
          fd = gClientFd >= 0 ? fcntl(gClientFd, F_DUPFD_CLOEXEC, 0) : -1;
          if (gClientFd >= 0 && fd < 0) shutdown(gClientFd, SHUT_RDWR);  // sin fd propio no se le puede servir
          needHello = fd >= 0;
          capsSent = 0;
          sent.clear();
          hookDefsSent = 0;
          lastDropped = DropCounts{};
        }
        replies.clear();
        // Contrapresion: con lo pendiente al cliente por encima de este umbral las respuestas se quedan en la cola (con su
        // cupo gastado: emitterReply devuelve false). Los datos de traza pendientes no cuentan (las respuestas los adelantan).
        size_t held = scan.ctlBytes + (overCap ? 0 : chunk.size());
        if (fd < 0 || held + gReplySmall + gReplyMem <= kPendMax) {  // solo si cabe de verdad
          replies.swap(gReplies);  // del cliente actual (emitterDetach vacia la cola); sin cliente se descartan abajo
          gReplySmall = gReplyMem = 0;
        }
      }

      if (fd < 0) {
        lost += appendBounded(backlog, chunk, budget);
        chunk.clear();  // ya quedo en el backlog o contada: el camino de error no la vuelve a contar
      } else {
        if (overCap) {  // cliente vivo pero lento: esta tanda de los rings se pierde (contada), no se bloquea
          lost += countLostFrames(chunk, 0);
          chunk.clear();
        }
        out.clear();
        bool helloNow = needHello;
        if (helloNow) writeHello(out, pid, process, captureOn->load());
        // AGENT_CAPS justo despues de HELLO (y otra vez si cambian con el cliente conectado, p. ej. tras VMInit).
        if (uint32_t v = gCapsVer.load(std::memory_order_acquire); v != capsSent) {
          capsSent = v;
          writeAgentCapsFrame(out, gCaps.load(std::memory_order_acquire));
        }
        // Despues de drenar los rings: todo HOOK de esta tanda tiene su HOOK_DEF ya registrado (ver el contrato).
        appendHookDefs(out, hookDefsSent);
        // Tomadas antes que estos HOOK_DEF: todo HOOK_DEF registrado antes de encolar una respuesta ya va delante. Con datos
        // sin enviar en `pend`, lo de control de esta vuelta (CAPS, HOOK_DEF nuevos; p. ej. el de native-hook set) adelanta
        // JUNTO con las respuestas (y tambien SIN ellas): una definicion solo debe ir antes de sus HOOK (que vienen despues, ya
        // fuera de `out`); si se quedara al final de pend, toda respuesta posterior (que no pasa delante de un control)
        // esperaria detras de ~8 MiB. La traza vieja encolada nunca referencia una definicion registrada despues.
        if ((!out.empty() || !replies.empty()) && !helloNow && pend.size() > pendOff) {  // con o sin respuesta: un control nuevo no espera detras de la traza
          out.insert(out.end(), replies.begin(), replies.end());
          pend.insert(pend.begin() + static_cast<std::ptrdiff_t>(scan.insertAt), out.begin(), out.end());
          out.clear();
        } else {
          out.insert(out.end(), replies.begin(), replies.end());
        }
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
        if (!out.empty() || !pend.empty()) {
          uint64_t t = monoNs();
          if (pend.size() == pendOff) lastProgress = t;  // nada pendiente: el reloj del plazo empieza ahora
          pend.insert(pend.end(), out.begin(), out.end());
          size_t before = pendOff;
          bool alive = sendSome(fd, pend, pendOff);
          if (pendOff != before || pend.size() == pendOff) lastProgress = t;
          // Ni un byte aceptado durante el plazo con envio pendiente: cliente muerto (un vivo pero lento sigue avanzando).
          if (alive && t - lastProgress > gStallNs.load(std::memory_order_relaxed)) alive = false;
          if (!alive) {  // cliente caido: lo que no llego entero se cuenta
            lost += countLostFrames(pend, pendOff);
            pend.clear();
            pendOff = 0;
            closeClient(fd);
          } else {
            compactSent(pend, pendOff);
          }
        }
        // Recien ahora: si algo lanzaba antes, el catch contaba el backlog (sus copias en `out` no se cuentan).
        if (helloNow) backlog.release();
      }

      if (void (*tick)() = gTick.load(std::memory_order_acquire)) tick();
      uint64_t now = monoNs();
      gEmitterLoopNs.store(now, std::memory_order_relaxed);
      gEmitterPend.store(pend.size() - pendOff, std::memory_order_relaxed);
      if (now - lastShrink >= kShrinkEveryNs) {
        lastShrink = now;
        chunk.clear(); chunk.shrink_to_fit();
        out.clear(); out.shrink_to_fit();
        if (pend.empty()) pend.shrink_to_fit();
        if (backlog.bytes.empty()) backlog.bytes.shrink_to_fit();
      }
    } catch (...) {
      // Sin memoria (u otra excepcion): se suelta todo lo acumulado y se cuenta. Se corta al cliente: el estado de
      // `sent` ya no es fiable y el Inspector puede reconectar.
      // appendBounded es todo o nada y chunk se vacia al pasar al backlog: cada trama se cuenta una sola vez.
      lost += countLostFrames(chunk, 0);
      lost += countLostFrames(hooksTmp, 0);  // tramas comunes (los marcadores no cuentan aqui)
      freeIndirect(hooksTmp, lost);          // y las de fuera del ring
      std::vector<uint8_t>().swap(hooksTmp);
      lost += countLostFrames(backlog.bytes, 0);
      lost += countLostFrames(pend, pendOff);
      std::vector<uint8_t>().swap(pend);
      pendOff = 0;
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
