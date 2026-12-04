#include "statenative.h"

#include <android/log.h>
#include <dlfcn.h>
#include <sys/uio.h>
#include <unistd.h>

#include <array>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <mutex>
#include <thread>
#include <pthread.h>

#include "emitter.h"
#include "hooks.h"
#include "nativehook.h"
#include "nativehookhw.h"
#include "statecore.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "inspector", __VA_ARGS__)

namespace insp {

namespace {

struct NRt { std::string loc; int hwSlot = -1; bool poll = false; };

std::mutex gMu;  // altas y bajas (hilo servidor). Orden: gMu -> candado de nativehookhw -> agrupador; el lector no toma gMu.
StateWatchTable gTable{kStateNativeWireBase, kStateMaxNative};
// Deshace un alta fallida: un id nuevo que nunca emitio se devuelve; uno reactivado (ya emitio) solo se desactiva.
void undo(StateWatchTable::Add a, uint16_t id) { if (a == StateWatchTable::Add::Added) gTable.drop(id); else gTable.remove(id); }
// Arreglo fijo (no crece bajo el lector): stateHwHit lee `loc` sin candado. Se escribe antes de hwWatchSet y no se toca
// hasta despues de hwHookClear; los dos toman el candado con el que el lector drena, que ordena escrituras y lecturas.
std::array<NRt, kStateMaxNative> gRt;
std::atomic<int> gActive{0};

bool sink(const uint8_t* f, size_t n) { return stateEmitHooks(f, n); }

// ---- Sondeo de regiones: un solo hilo para todas. Orden de candados: gMu -> gPollMu -> agrupador (el hilo solo toma gPollMu).
using Clock = std::chrono::steady_clock;
struct Poll {
  uint16_t id; uint64_t addr; uint32_t len, periodMs; Clock::time_point due;
  std::vector<uint8_t> last; bool have = false, warned = false; int fails = 0;
};
std::mutex gPollMu;
std::condition_variable gPollCv;
std::vector<Poll> gPolls;
bool gPollThread = false;  // bajo gPollMu

void pollOne(Poll& p) {
  std::vector<uint8_t> cur(p.len);
  iovec l{cur.data(), p.len}, r{reinterpret_cast<void*>(static_cast<uintptr_t>(p.addr)), p.len};
  if (process_vm_readv(getpid(), &l, 1, &r, 1, 0) != static_cast<ssize_t>(p.len)) {  // incompleta: se salta
    if (++p.fails == 50 && !p.warned) {
      p.warned = true;
      LOGI("estado: región 0x%llx ya no legible", static_cast<unsigned long long>(p.addr));
    }
    return;
  }
  p.fails = 0;
  p.warned = false;
  bool base = !p.have;
  if (!base && cur == p.last) return;
  p.have = true;
  p.last = cur;
  uint64_t now = hookNowNanos();
  std::vector<uint8_t> f;
  // base (fase 0): fija el "antes" para que el primer cambio real traiga su diff. Escritor "" = no se conoce.
  stateNativeHookFrame(f, now, static_cast<uint32_t>(gettid()), p.id, p.addr, cur.data(), cur.size(),
                       gRt[p.id - kStateNativeWireBase].loc, "", base ? 0 : 1);
  if (!stateCoalescer().offer(p.id, p.addr, now, f, sink)) countDropped(Channel::Hooks, DropWhy::HotCap);
}

void pollLoop() {
  pthread_setname_np(pthread_self(), "insp-statepoll");
  std::unique_lock<std::mutex> lk(gPollMu);
  for (;;) {
    auto next = Clock::time_point::max();
    for (Poll& p : gPolls) {
      if (p.due <= Clock::now()) { pollOne(p); p.due = Clock::now() + std::chrono::milliseconds(p.periodMs); }
      next = std::min(next, p.due);
    }
    if (gPolls.empty()) gPollCv.wait(lk);
    else gPollCv.wait_until(lk, std::max(next, Clock::now() + std::chrono::milliseconds(5)));
  }
}

StateReply pollStart(uint16_t id, uint64_t addr, const StateCmd& c) {
  uint32_t ms = std::max<uint32_t>(c.periodMs ? c.periodMs : 100, 20);
  std::lock_guard<std::mutex> g(gPollMu);
  if (!gPollThread) {
    try { std::thread(pollLoop).detach(); } catch (...) { return {4, 0, "no se pudo crear el hilo de sondeo"}; }
    gPollThread = true;
  }
  gPolls.push_back({id, addr, c.len, ms, Clock::now(), {}});
  gPollCv.notify_one();
  return {};
}

void pollStop(uint16_t id) {
  std::lock_guard<std::mutex> g(gPollMu);
  for (size_t i = 0; i < gPolls.size(); i++)
    if (gPolls[i].id == id) { gPolls.erase(gPolls.begin() + i); break; }
}

}  // namespace

bool stateNativeActive() { return gActive.load(std::memory_order_acquire) > 0; }

StateReply stateNativeWatch(const StateCmd& c) {
  const bool poll = c.kind == STATE_KIND_NATIVE_POLL;
  uint64_t addr = c.value;
  if (!c.module.empty()) {
    uint64_t base = nativeModuleBase(c.module);
    if (!base) return {3, 0, "el módulo " + c.module + " no está cargado"};
    addr = base + c.value;
  }
  std::string why = poll ? stateNativePollProblem(nativeSelfMaps(), addr, c.len) : stateNativeAddrProblem(nativeSelfMaps(), addr, c.len);
  if (!why.empty()) return {6, 0, why};

  std::lock_guard<std::mutex> g(gMu);
  uint16_t id = 0;
  StateWatchTable::Add a = gTable.add({c.module, std::to_string(c.value), (poll ? "poll" : "hw") + std::to_string(c.len)}, id);
  if (a == StateWatchTable::Add::Full) return {5, 0, "tope de " + std::to_string(kStateMaxNative) + " vigilancias nativas"};
  if (a == StateWatchTable::Add::Existing) {
    if (poll) {  // misma region: solo cambia el periodo
      std::lock_guard<std::mutex> pg(gPollMu);
      for (Poll& p : gPolls) if (p.id == id) p.periodMs = std::max<uint32_t>(c.periodMs ? c.periodMs : 100, 20);
    }
    return stateReplyOk(id, false);
  }
  NRt& rt = gRt[id - kStateNativeWireBase];
  rt.loc = stateNativeLoc(c.module, c.value);
  std::vector<uint8_t> f;
  stateHookDefFrame(f, id, rt.loc);  // antes de armar: un HOOK nunca llega sin su definicion
  if (!emitterRegisterHookDef(f.data(), f.size())) {
    undo(a, id);
    return {4, 0, "no se pudo registrar la vigilancia (registro de definiciones lleno)"};
  }
  rt.poll = poll;
  if (poll) {
    StateReply pr = pollStart(id, addr, c);
    if (pr.status != 0) { undo(a, id); return pr; }
  } else {
    std::string err;
    rt.hwSlot = hwWatchSet(addr, static_cast<uint8_t>(c.len), id, rt.loc, err);
    if (rt.hwSlot < 0) { undo(a, id); return {4, 0, err}; }
  }
  gActive.fetch_add(1, std::memory_order_acq_rel);
  LOGI("estado: vigilancia 0x%x %s instalada (%s de %u B en 0x%llx)", id, rt.loc.c_str(), poll ? "sondeo" : "watchpoint", c.len,
       static_cast<unsigned long long>(addr));
  return stateReplyOk(id, false);
}

StateReply stateNativeUnwatch(uint16_t watchId) {
  std::lock_guard<std::mutex> g(gMu);
  if (!gTable.active(watchId)) return stateReplyNoWatch();
  NRt& rt = gRt[watchId - kStateNativeWireBase];
  if (rt.poll) pollStop(watchId); else hwHookClear(rt.hwSlot);  // al volver, el lector ya no esta ni entrara en stateHwHit con este id
  rt.hwSlot = -1;
  stateCoalescer().flushWatch(watchId, sink);
  gTable.remove(watchId);
  gActive.fetch_sub(1, std::memory_order_acq_rel);
  LOGI("estado: vigilancia 0x%x %s quitada", watchId, rt.loc.c_str());
  return {0, watchId, "quitada"};
}

void stateHwHit(uint16_t wireId, uint64_t addr, uint8_t len, uint32_t tid, uint64_t pc) {
  if (wireId < kStateNativeWireBase || size_t(wireId - kStateNativeWireBase) >= kStateMaxNative || len > 8) return;
  try {
    // Se lee al drenar, no en la escritura: si hubo varias seguidas puede verse una posterior (el valor final es exacto).
    uint8_t v[8];
    iovec l{v, len}, r{reinterpret_cast<void*>(static_cast<uintptr_t>(addr)), len};
    bool ok = process_vm_readv(getpid(), &l, 1, &r, 1, 0) == static_cast<ssize_t>(len);
    Dl_info di{};
    bool named = dladdr(reinterpret_cast<void*>(static_cast<uintptr_t>(pc)), &di) != 0;
    std::string writer = stateNativeWriter(named ? di.dli_fname : nullptr, named ? reinterpret_cast<uintptr_t>(di.dli_fbase) : 0, pc);
    uint64_t now = hookNowNanos();
    std::vector<uint8_t> f;
    stateNativeHookFrame(f, now, tid, wireId, addr, ok ? v : nullptr, len, gRt[wireId - kStateNativeWireBase].loc, writer);
    if (!stateCoalescer().offer(wireId, addr, now, f, sink)) countDropped(Channel::Hooks, DropWhy::HotCap);
  } catch (...) {
  }
}

}  // namespace insp
