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

// live: la definicion ya esta registrada; hasta entonces el sondeo y el lector de perf no emiten (un HOOK nunca llega sin su
// definicion y una alta fallida no deja una definicion huerfana). defReg: ya se registro (el registro solo crece).
struct NRt { std::string loc; int hwSlot = -1; bool poll = false; bool defReg = false; std::atomic<bool> live{false}; };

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
using Clock = PollClock;
std::mutex gPollMu;
std::condition_variable gPollCv;
std::vector<NativePoll> gPolls;
bool gPollThread = false;  // bajo gPollMu

bool selfRead(uint64_t addr, uint8_t* out, uint32_t len) {
  iovec l{out, len}, r{reinterpret_cast<void*>(static_cast<uintptr_t>(addr)), len};
  return process_vm_readv(getpid(), &l, 1, &r, 1, 0) == static_cast<ssize_t>(len);
}

void pollOne(NativePoll& p) {
  if (!gRt[p.id - kStateNativeWireBase].live.load(std::memory_order_acquire)) return;  // sin leer: la lectura base no se pierde
  PollStep st = stateNativePollStep(p, selfRead);
  if (st == PollStep::Warn) LOGI("estado: región 0x%llx ya no legible", static_cast<unsigned long long>(p.addr));
  if (st != PollStep::Base && st != PollStep::Change) return;
  uint64_t now = hookNowNanos();
  std::vector<uint8_t> f;
  // base (fase 0): fija el "antes" para que el primer cambio real traiga su diff. Escritor "" = no se conoce.
  stateNativeHookFrame(f, now, static_cast<uint32_t>(gettid()), p.id, p.addr, p.last.data(), p.last.size(),
                       gRt[p.id - kStateNativeWireBase].loc, "", st == PollStep::Base ? 0 : 1);
  if (!stateCoalescer().offer(p.id, p.addr, now, f, sink)) countDropped(Channel::Hooks, DropWhy::HotCap);
}

void pollLoop() {
  pthread_setname_np(pthread_self(), "insp-statepoll");
  std::unique_lock<std::mutex> lk(gPollMu);
  for (;;) {
    auto next = stateNativePollRound(gPolls, Clock::now(), pollOne);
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
  NativePoll np;
  np.id = id; np.addr = addr; np.len = c.len; np.periodMs = ms; np.due = Clock::now();
  gPolls.push_back(std::move(np));
  gPollCv.notify_one();
  return {};
}

void pollKick(uint16_t id) {  // la vigilancia acaba de quedar viva: la lectura base ya, no al cumplirse el periodo
  std::lock_guard<std::mutex> g(gPollMu);
  for (NativePoll& p : gPolls) if (p.id == id) p.due = Clock::now();
  gPollCv.notify_one();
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
      for (NativePoll& p : gPolls)
        if (p.id == id) stateNativePollRetime(p, std::max<uint32_t>(c.periodMs ? c.periodMs : 100, 20), Clock::now());
      gPollCv.notify_one();  // el hilo puede estar durmiendo hasta el vencimiento anterior
    }
    return stateReplyOk(id, false);
  }
  NRt& rt = gRt[id - kStateNativeWireBase];
  rt.loc = stateNativeLoc(c.module, c.value);
  rt.poll = poll;
  // Primero se arma (sin emitir: live = false): si falla, no queda ninguna definicion registrada y el id se devuelve.
  NativeAddOps ops;
  ops.arm = [&]() -> std::string {
    if (poll) { StateReply pr = pollStart(id, addr, c); return pr.status ? (pr.msg.empty() ? "error" : pr.msg) : ""; }
    std::string err;
    rt.hwSlot = hwWatchSet(addr, static_cast<uint8_t>(c.len), id, rt.loc, err);
    return rt.hwSlot < 0 ? (err.empty() ? "error" : err) : "";
  };
  ops.registerDef = [&] {
    std::vector<uint8_t> f;
    stateHookDefFrame(f, id, rt.loc);
    return emitterRegisterHookDef(f.data(), f.size());
  };
  ops.disarm = [&] { if (poll) pollStop(id); else hwHookClear(rt.hwSlot); rt.hwSlot = -1; };
  ops.undo = [&] { undo(a, id); };
  ops.activate = [&] {
    rt.live.store(true, std::memory_order_release);
    if (poll) pollKick(id);
    gActive.fetch_add(1, std::memory_order_acq_rel);
  };
  StateReply sr = stateNativeAddSequence(rt.defReg, ops);
  if (sr.status != 0) return sr;
  LOGI("estado: vigilancia 0x%x %s instalada (%s de %u B en 0x%llx)", id, rt.loc.c_str(), poll ? "sondeo" : "watchpoint", c.len,
       static_cast<unsigned long long>(addr));
  return stateReplyOk(id, false);
}

StateReply stateNativeUnwatch(uint16_t watchId) {
  std::lock_guard<std::mutex> g(gMu);
  if (!gTable.active(watchId)) return stateReplyNoWatch();
  NRt& rt = gRt[watchId - kStateNativeWireBase];
  rt.live.store(false, std::memory_order_release);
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
  if (!gRt[wireId - kStateNativeWireBase].live.load(std::memory_order_acquire)) return;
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
