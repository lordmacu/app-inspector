#include "nativehookhw.h"

#include <android/log.h>
#include <dirent.h>
#include <linux/hw_breakpoint.h>
#include <linux/perf_event.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <deque>
#include <map>
#include <mutex>
#include <thread>

#include "emitter.h"
#include "hooks.h"
#include "nativehook.h"
#include "nativehookspec.h"
#include "nativehookhw_spec.h"
#include "ratelimit.h"
#include "statenative.h"
#include "wire.h"
#include "util.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "inspector", __VA_ARGS__)

namespace insp {

namespace {

constexpr uint64_t kPcBit = 1ULL << 32;  // x0..x30 = bits 0..30, sp = 31, pc = 32
constexpr uint64_t kSampleType = kPerfSampleIp | kPerfSampleTid | kPerfSampleTime | kPerfSampleRegsUser;
constexpr size_t kDataPages = 8;  // potencia de 2
constexpr int kRescanMs = 250;  // shortcut: hilos nuevos se enganchan con hasta 250 ms de retraso; si hace falta instantaneo, enganchar pthread_create

struct ThreadBp {
  int tid;
  int fd;
  void* mm;
  size_t mmLen;
  uint64_t addr = 0;   // direccion de ESTE breakpoint (en captura-en-retorno un hilo tiene varios: entrada + cada RET)
  uint8_t role = 0;    // 0 = normal / punto de ENTRADA (captura-en-retorno); 1 = punto de RETORNO
};

struct Slot {
  bool used = false;
  bool watch = false;  // watchpoint de escritura (vigilancia de estado) en vez de breakpoint de ejecucion
  uint8_t len = 4;     // watch: 1, 2, 4 u 8 bytes
  uint64_t addr = 0;   // normal/watch: la direccion; captura-en-retorno: la ENTRADA (para la desc del evento)
  uint64_t regMask = kPcBit;  // solo los registros que hacen falta: el pc (watch) o los del volcado del gancho
  uint16_t wireId = 0;
  std::vector<DumpReg> dump;
  std::string desc;
  std::atomic<uint64_t> hits{0};
  TokenBucket gate;  // tope de tasa por ranura (como el path inline): un gancho caliente (p. ej. recvfrom del live P2P) inunda
  std::vector<ThreadBp> threads;
  std::vector<int> failed;  // tids cuyo perf_event_open fallo (ENOSPC/EACCES...): no se reintentan cada rescaneo mientras vivan
  // Captura-en-retorno (SSL_read y cía.): el claro esta en el buffer AL RETORNAR y el largo es w0. Un bp de ENTRADA guarda
  // los registros del volcado por hilo; un bp en cada RET lee w0, derefea el buffer guardado AHORA (lo lee el hilo lector de
  // perf tras seguir el hilo -> best-effort, puede ver memoria ya pisada) y emite. Cada RET se empareja por PERF_SAMPLE_TIME
  // con la entrada previa más reciente (cola de 8 por hilo: takeEntryFor en nativehookhw_spec.h).
  bool retCap = false;
  std::vector<uint64_t> retAddrs;
  std::map<int, std::deque<EntryRec>> entrySaved;  // tid -> ENTRADAS pendientes (time + registros en orden de regMask), acotado
  uint64_t dropsPending = 0, lastDropNoteNs = 0;  // descartes aún no avisados en el flujo nhook (ver noteDrops)
};

Slot gSlots[kNhookSlots];
std::mutex gMu;  // protege ranuras y su lista de hilos; el lector lo toma al drenar
std::atomic<int> gInstalled{0};
int gWakeFd = -1;
std::atomic<int> gReaderTid{0};
bool gReaderStarted = false;
struct WatchHit { uint16_t wireId; uint64_t addr; uint8_t len; uint32_t tid; uint64_t pc; };
std::vector<WatchHit> gWatchHits;  // hilo lector, bajo gMu: muestras de watchpoints de esta vuelta
// En arm64 la muestra se publica ANTES de que la escritura se ejecute (el kernel la hace en un paso aparte): leer al
// drenar daba el valor anterior. shortcut: se espera 2 ms por vuelta antes de leer; un escritor desalojado mas tiempo
// puede verse con el valor anterior (decodificar el store desde los registros si hiciera falta exacto).
constexpr useconds_t kWatchSettleUs = 2000;

long perfOpen(perf_event_attr* a, pid_t tid) { return syscall(__NR_perf_event_open, a, tid, -1, -1, PERF_FLAG_FD_CLOEXEC); }

std::vector<int> listTids() {
  std::vector<int> t;
  if (DIR* d = opendir("/proc/self/task")) {
    while (dirent* e = readdir(d))
      if (e->d_name[0] >= '0' && e->d_name[0] <= '9') t.push_back(atoi(e->d_name));
    closedir(d);
  }
  return t;
}

void closeBp(ThreadBp& t);  // definido más abajo; lo usa openAllForTid para el rollback

// Abre un bp + ring para un tid en `addr` con el `role` dado. errno queda en el fallo.
bool openBpAt(Slot& s, int tid, uint64_t addr, uint8_t role) {
  perf_event_attr attr;
  std::memset(&attr, 0, sizeof attr);
  attr.size = sizeof attr;
  attr.type = PERF_TYPE_BREAKPOINT;
  attr.bp_type = s.watch ? HW_BREAKPOINT_W : HW_BREAKPOINT_X;
  attr.bp_addr = addr;
  attr.bp_len = s.watch ? s.len : HW_BREAKPOINT_LEN_4;  // HW_BREAKPOINT_LEN_n == n
  attr.sample_period = 1;
  attr.sample_type = kSampleType;
  attr.sample_regs_user = s.regMask;
  attr.wakeup_events = 1;
  attr.disabled = 1;
  attr.use_clockid = 1;  // samples en CLOCK_MONOTONIC = el reloj de hookNowNanos(): la compuerta de tasa juzga por hora real del evento
  attr.clockid = CLOCK_MONOTONIC;
  attr.exclude_kernel = 1;
  attr.exclude_hv = 1;
  int fd = static_cast<int>(perfOpen(&attr, tid));
  if (fd < 0) return false;
  size_t len = (1 + kDataPages) * static_cast<size_t>(getpagesize());
  void* mm = mmap(nullptr, len, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
  if (mm == MAP_FAILED) { int e = errno; close(fd); errno = e; return false; }
  ioctl(fd, PERF_EVENT_IOC_RESET, 0);
  ioctl(fd, PERF_EVENT_IOC_ENABLE, 0);
  s.threads.push_back({tid, fd, mm, len, addr, role});
  return true;
}

// Abre TODOS los bp que un hilo necesita para esta ranura: uno en la direccion normal, o (captura-en-retorno) uno en la
// ENTRADA mas uno en cada RET. All-or-nothing por hilo: si falla alguno se cierran los que abrio y vuelve false (errno del fallo).
bool openAllForTid(Slot& s, int tid) {
  size_t before = s.threads.size();
  auto rollback = [&](int e) { while (s.threads.size() > before) { closeBp(s.threads.back()); s.threads.pop_back(); } errno = e; return false; };
  if (!s.retCap) return openBpAt(s, tid, s.addr, 0);
  if (!openBpAt(s, tid, s.addr, 0)) return rollback(errno);  // s.addr = entrada
  for (uint64_t ra : s.retAddrs)
    if (!openBpAt(s, tid, ra, 1)) return rollback(errno);
  return true;
}

void closeBp(ThreadBp& t) {
  ioctl(t.fd, PERF_EVENT_IOC_DISABLE, 0);
  munmap(t.mm, t.mmLen);
  close(t.fd);
}

void wake() {
  if (gWakeFd >= 0) { uint64_t one = 1; (void)!write(gWakeFd, &one, sizeof one); }
}


// Emite un evento `nhook` con el texto de volcado `dump` (ya formateado), tid y direccion dados. Mismo marco que emitHit.
void emitDumpFrame(Slot& s, uint32_t tid, uint64_t addr, const std::string& dump) {
  LOGI("nhook-hw#%u %s: %s", static_cast<unsigned>((s.wireId - kNativeHookWireBase) % kNhookSlots), s.desc.c_str(), dump.c_str());
  HookFrameBusy busy;  // hilo lector de perf: un native-hook inline sobre malloc/memcpy no reescribe esta trama
  std::vector<uint8_t>& f = hookFrameBuf();
  WireWriter w(f);
  w.begin(MSG_HOOK);
  w.u64(hookNowNanos());
  w.u32(tid);
  w.u16(s.wireId);
  w.u8(0);
  w.u64(addr);
  w.u8(1);
  w.valueString(dump, kDumpCap);
  w.end();
  if (!emit(f.data(), f.size(), Channel::Hooks)) hooksNoteDrop(s.wireId);
  hookFrameDone();
}

// Descartes (tope de tasa o ring perdido): además de contarlos, los avisa EN el flujo nhook con un evento "dropped=N" para que
// reconstruct (tls/udp/hmac) marque el resultado incompleto. El primero sale ya; luego como mucho uno por segundo.
void noteDrops(Slot& s, uint64_t n, uint64_t nowNs, DropWhy why) {
  for (uint64_t i = 0; i < std::min<uint64_t>(n, 65536); i++) countDropped(Channel::Hooks, why);
  if (s.watch) return;  // las vigilancias no van por el flujo nhook
  s.dropsPending += n;
  if (s.lastDropNoteNs != 0 && nowNs - s.lastDropNoteNs < 1000000000ull) return;
  s.lastDropNoteNs = nowNs ? nowNs : 1;
  emitDumpFrame(s, 0, s.addr, "dropped=" + std::to_string(s.dropsPending));
  s.dropsPending = 0;
}

// El primer disparo que SÍ pasa tras una ráfaga avisa lo acumulado (sin esto, lo descartado dentro del segundo siguiente al
// último aviso solo salía si había OTRO descarte: una ráfaga de 500 se informaba como "dropped=1"). Va antes del disparo.
void flushDrops(Slot& s, uint64_t nowNs) {
  if (s.dropsPending == 0) return;
  s.lastDropNoteNs = nowNs ? nowNs : 1;
  emitDumpFrame(s, 0, s.addr, "dropped=" + std::to_string(s.dropsPending));
  s.dropsPending = 0;
}

// Mismo formato que nativehook.cpp::emitHit; los registros vienen del sample (regs[0..32]).
void emitSample(Slot& s, const ParsedSample& ps) {
  if (s.watch) {  // sin la compuerta de native-hook: la vigilancia no depende de que haya ganchos
    s.hits.fetch_add(1, std::memory_order_relaxed);
    gWatchHits.push_back({s.wireId, s.addr, s.len, ps.tid, ps.ip});
    return;
  }
  if (!nativeHookActive() || !ps.regs) return;
  s.hits.fetch_add(1, std::memory_order_relaxed);
  if (!s.gate.take(ps.time)) { noteDrops(s, 1, ps.time, DropWhy::HotCap); return; }  // tope de tasa: tira el exceso (un gancho inundado) antes del deref caro
  flushDrops(s, ps.time);
  try {
    std::string dump = formatDump(
        s.dump,
        [&](uint8_t r, uint64_t& v) {
          if (r > 32) return false;
          v = ps.regs[regIndexInMask(s.regMask, r)];
          return true;
        },
        selfReadSome);
    emitDumpFrame(s, ps.tid, s.addr, dump);
  } catch (...) {
  }
}

// Captura-en-retorno: en el punto de ENTRADA guarda los registros del volcado de este hilo (se leen a la salida).
void saveEntry(Slot& s, const ParsedSample& ps) {
  if (!nativeHookActive() || !ps.regs) return;
  unsigned n = __builtin_popcountll(s.regMask);
  pushEntry(s.entrySaved[ps.tid], ps.time, std::vector<uint64_t>(ps.regs, ps.regs + n));  // copia (en orden de regMask) para el RET de este hilo
}

// Captura-en-retorno: en un punto de RETORNO lee w0 (= valor devuelto = largo real), derefea el buffer con los registros
// GUARDADOS en la entrada (leidos AHORA) y emite "x..=.. ret=0x<w0>". El recorte por w0 lo hace reconstructTls en el cliente.
void emitReturn(Slot& s, const ParsedSample& ps) {
  if (!nativeHookActive() || !ps.regs) return;
  auto it = s.entrySaved.find(ps.tid);
  if (it == s.entrySaved.end()) return;  // RET sin entrada vista (bp de entrada perdido / reentrada): no inventar
  EntryRec ent;
  if (!takeEntryFor(it->second, ps.time, ent)) return;  // ninguna entrada anterior a este RET: no inventar
  const std::vector<uint64_t>& saved = ent.regs;
  uint64_t ret = ps.regs[regIndexInMask(s.regMask, 0)];  // w0 al retornar
  s.hits.fetch_add(1, std::memory_order_relaxed);
  if (!s.gate.take(ps.time)) { noteDrops(s, 1, ps.time, DropWhy::HotCap); return; }  // tope de tasa (la entrada ya se consumio)
  flushDrops(s, ps.time);
  try {
    std::string dump = formatDump(
        s.dump,
        [&](uint8_t r, uint64_t& v) {
          if (r > 32 || !((s.regMask >> r) & 1u)) return false;
          v = saved[regIndexInMask(s.regMask, r)];  // valor de la ENTRADA
          return true;
        },
        selfReadSome);
    char rt[24];
    std::snprintf(rt, sizeof rt, " ret=0x%llx", static_cast<unsigned long long>(ret));
    if (dump.size() + std::strlen(rt) <= kDumpCap) dump += rt;
    emitDumpFrame(s, ps.tid, s.addr, dump);  // s.addr = entrada (direccion estable del evento)
  } catch (...) {
  }
}

// Muestras que el kernel perdio (ring lleno): cuentan como descartadas de ganchos. shortcut: tope de 64 Ki por registro.
void noteLost(Slot& s, uint64_t lost) {
  if (!s.watch && !nativeHookActive()) return;
  noteDrops(s, lost, hookNowNanos(), DropWhy::Other);
}

uint64_t ringHead(const ThreadBp& t) { return __atomic_load_n(&static_cast<perf_event_mmap_page*>(t.mm)->data_head, __ATOMIC_ACQUIRE); }

// [headSnap]: leer solo hasta esa marca (captura-en-retorno, ver drainSlot); null = hasta el head actual.
void drain(Slot& s, ThreadBp& t, const uint64_t* headSnap = nullptr) {
  auto* meta = static_cast<perf_event_mmap_page*>(t.mm);
  const uint8_t* data = static_cast<const uint8_t*>(t.mm) + getpagesize();
  const uint64_t dsz = static_cast<uint64_t>(kDataPages) * getpagesize();
  uint64_t head = headSnap ? *headSnap : ringHead(t);
  uint64_t tail = meta->data_tail;
  if (head - tail > dsz) tail = head;  // el kernel piso datos sin leer: se descarta
  uint64_t nt = tail;
  readRing(data, dsz, tail, head,
           [&](uint32_t type, const uint8_t* body, size_t n) {
             ParsedSample ps;
             if (type == PERF_RECORD_SAMPLE && parseSampleRecord(body, n, kSampleType, s.regMask, ps)) {
               if (!s.retCap) emitSample(s, ps);
               else if (t.role == 0) saveEntry(s, ps);  // punto de entrada: guarda los registros de este hilo
               else emitReturn(s, ps);                   // punto de RETORNO: lee w0 y emite con lo guardado
             } else if (type == kPerfRecordLost) {
               noteLost(s, parseLostRecord(body, n));
             }
           },
           &nt);
  __atomic_store_n(&meta->data_tail, nt, __ATOMIC_RELEASE);
}

// Rescaneo: anade bp a hilos nuevos y suelta los muertos. Llamar con gMu tomado.
void rescan(Slot& s, const std::vector<int>& cur) {
  std::vector<int> known;
  for (auto& t : s.threads) known.push_back(t.tid);
  // Los que fallaron cuentan como conocidos (si no, se reintentan cada 250 ms para siempre); se olvidan al morir el hilo.
  s.failed.erase(std::remove_if(s.failed.begin(), s.failed.end(),
                                [&](int t) { return std::find(cur.begin(), cur.end(), t) == cur.end(); }),
                 s.failed.end());
  known.insert(known.end(), s.failed.begin(), s.failed.end());
  for (int tid : diffTids(known, cur))
    if (tid != gReaderTid.load() && !openAllForTid(s, tid)) s.failed.push_back(tid);  // uno, o (captura-en-retorno) entrada + RETs
  for (size_t i = 0; i < s.threads.size();) {
    if (std::find(cur.begin(), cur.end(), s.threads[i].tid) == cur.end()) {
      int dead = s.threads[i].tid;
      drain(s, s.threads[i]);
      closeBp(s.threads[i]);
      s.threads.erase(s.threads.begin() + i);
      if (s.retCap) s.entrySaved.erase(dead);  // hilo muerto: suelta su estado de entrada pendiente
    } else {
      i++;
    }
  }
}

// Captura-en-retorno: cada RET se empareja con la entrada más reciente ANTERIOR de su hilo. Si un ring de RET se leía antes
// que la entrada de esa misma llamada (escrita entre las dos lecturas), la RET se tiraba y la entrada quedaba vieja en la
// cola; en una carrera posterior otra RET la tomaba = largo de una llamada con el BUFFER de otra (claro equivocado, sin
// aviso). Orden: marca hasta dónde leer cada ring de RET, vacía TODAS las entradas y recién ahí los RET hasta esa marca:
// la entrada se escribe antes que su RET, así que toda RET procesada ya tiene su entrada en la cola.
void drainSlot(Slot& s) {
  if (!s.retCap) { for (auto& t : s.threads) drain(s, t); return; }
  std::vector<uint64_t> snap(s.threads.size());
  for (size_t i = 0; i < s.threads.size(); i++) if (s.threads[i].role != 0) snap[i] = ringHead(s.threads[i]);
  for (auto& t : s.threads) if (t.role == 0) drain(s, t);
  for (size_t i = 0; i < s.threads.size(); i++) if (s.threads[i].role != 0) drain(s, s.threads[i], &snap[i]);
}

void readerLoop() {
  gReaderTid.store(static_cast<int>(gettid()));
  for (;;) {
    std::vector<pollfd> pfds;
    pfds.push_back({gWakeFd, POLLIN, 0});
    {
      std::lock_guard<std::mutex> g(gMu);
      for (auto& s : gSlots)
        if (s.used) for (auto& t : s.threads) pfds.push_back({t.fd, POLLIN, 0});
    }
    poll(pfds.data(), pfds.size(), kRescanMs);
    if (pfds[0].revents & POLLIN) { uint64_t v; (void)!read(gWakeFd, &v, sizeof v); }
    std::vector<int> cur = listTids();
    std::lock_guard<std::mutex> g(gMu);
    for (auto& s : gSlots) {
      if (!s.used) continue;
      drainSlot(s);
      rescan(s, cur);
    }
    if (!gWatchHits.empty()) {  // aun bajo gMu: despues de hwHookClear no sale ningun stateHwHit de esa ranura
      usleep(kWatchSettleUs);
      for (const WatchHit& h : gWatchHits) stateHwHit(h.wireId, h.addr, h.len, h.tid, h.pc);
      gWatchHits.clear();
    }
  }
}

int setSlot(uint64_t addr, bool watch, uint8_t len, const std::vector<DumpReg>& dump, uint16_t wireId, const std::string& desc,
            std::string& err, const std::vector<uint64_t>& retAddrs = {}, uint32_t maxEvents = 0) {
  std::lock_guard<std::mutex> g(gMu);
  int slot = -1;
  for (int i = 0; i < static_cast<int>(kNhookSlots); i++) {
    if (gSlots[i].used && gSlots[i].addr == addr) { err = "esa dirección ya tiene un breakpoint de hardware (#" + std::to_string(i) + ")"; return -1; }
    if (!gSlots[i].used && slot < 0) slot = i;
  }
  if (slot < 0) { err = hwRefusalMessage(HwRefusal::TableFull, watch); return -1; }
  if (gWakeFd < 0) gWakeFd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
  if (gWakeFd < 0) { err = std::string("eventfd falló: ") + strerror(errno); return -1; }
  Slot& s = gSlots[slot];
  s.watch = watch;
  s.len = len;
  s.addr = addr;
  s.retCap = !retAddrs.empty();
  s.retAddrs = retAddrs;
  s.entrySaved.clear();
  s.regMask = kPcBit;
  if (s.retCap) s.regMask |= 1ULL;  // x0 siempre: es el valor devuelto que se lee en el RET
  for (const DumpReg& d : dump) if (d.reg <= 32) s.regMask |= 1ULL << d.reg;
  s.wireId = wireId;
  s.dump = dump;
  s.desc = desc;
  s.hits.store(0, std::memory_order_relaxed);
  s.dropsPending = s.lastDropNoteNs = 0;
  if (!watch) { uint64_t b; uint32_t ps, bu; nhookLimits(maxEvents, b, ps, bu); s.gate.reset(ps, bu); }  // cubeta llena; re-arm rápido no arrastra deuda (como inline)
  s.threads.clear();
  s.failed.clear();
  int ok = 0, lastErr = 0;
  for (int tid : listTids()) {
    if (tid == gReaderTid.load()) continue;
    if (openAllForTid(s, tid)) ok++; else { lastErr = errno; s.failed.push_back(tid); }
  }
  if (ok == 0 && watch && (lastErr == ENOSPC || lastErr == EBUSY)) { err = hwRefusalMessage(HwRefusal::CpuWatchpoints, true); return -1; }
  if (ok == 0 && watch && (lastErr == EACCES || lastErr == EPERM)) {
    err = "perf_event_open denegado: activa perf (el Inspector lo pide solo; si sigue, tools/start-daemon.ps1 -Force)";
    return -1;
  }
  if (ok == 0) {
    err = std::string("perf_event_open falló: ") + strerror(lastErr);
    if (lastErr == EACCES || lastErr == EPERM)
      err += " (comprueba /proc/sys/kernel/perf_event_paranoid: debe ser -1 [o <=1 con permisos]; SELinux también puede bloquear perf_event_open)";
    else if (lastErr == ENOSPC)
      err = hwRefusalMessage(HwRefusal::CpuBreakpoints, false);
    else if (lastErr == ENOENT || lastErr == EOPNOTSUPP)
      err += " (el kernel/CPU no soporta breakpoints de hardware)";
    return -1;
  }
  s.used = true;
  if (!watch) gInstalled.fetch_add(1, std::memory_order_acq_rel);  // compuerta de native-hook: los watchpoints no cuentan
  if (!gReaderStarted) { gReaderStarted = true; std::thread(readerLoop).detach(); }
  wake();
  LOGI("nhook-hw#%d enganchado %s%s (%d hilos)", slot, watch ? "watchpoint " : "", desc.c_str(), ok);
  return slot;
}

}  // namespace

int hwHookSet(uint64_t addr, const std::vector<DumpReg>& dump, uint16_t wireId, const std::string& desc, std::string& err,
              uint32_t maxEvents) {
  return setSlot(addr, false, 4, dump, wireId, desc, err, {}, maxEvents);
}

int hwHookSetReturn(uint64_t entryAddr, const std::vector<uint64_t>& retAddrs, const std::vector<DumpReg>& dump,
                    uint16_t wireId, const std::string& desc, std::string& err, uint32_t maxEvents) {
  if (retAddrs.empty()) { err = "captura-en-retorno sin ningún RET"; return -1; }
  if (retAddrs.size() > kMaxRetHooks) { err = std::to_string(retAddrs.size()) + " RET + entrada > banco de breakpoints (máx " + std::to_string(kMaxRetHooks) + " RET); engancha un RET concreto por 0xADDR"; return -1; }  // el llamador ya lo valida
  return setSlot(entryAddr, false, 4, dump, wireId, desc, err, retAddrs, maxEvents);
}

int hwWatchSet(uint64_t addr, uint8_t len, uint16_t wireId, const std::string& desc, std::string& err) {
  return setSlot(addr, true, len, {}, wireId, desc, err);
}

bool hwHookClear(int slot) {
  std::lock_guard<std::mutex> g(gMu);
  if (slot < 0 || slot >= static_cast<int>(kNhookSlots) || !gSlots[slot].used) return false;
  Slot& s = gSlots[slot];
  for (auto& t : s.threads) closeBp(t);
  s.threads.clear();
  s.entrySaved.clear();
  s.retAddrs.clear();
  s.retCap = false;
  s.used = false;
  if (!s.watch) gInstalled.fetch_sub(1, std::memory_order_acq_rel);
  wake();
  LOGI("nhook-hw#%d: desenganchado (%s)", slot, s.desc.c_str());
  return true;
}

void hwHookList(std::vector<HwHookInfo>& out) {
  std::lock_guard<std::mutex> g(gMu);
  for (int i = 0; i < static_cast<int>(kNhookSlots); i++) {
    Slot& s = gSlots[i];
    if (s.used) out.push_back({i, s.addr, s.wireId, s.desc, s.dump, s.hits.load(std::memory_order_relaxed), s.threads.size()});
  }
}

size_t hwHookInstalled() noexcept { return static_cast<size_t>(gInstalled.load(std::memory_order_acquire)); }

}  // namespace insp
