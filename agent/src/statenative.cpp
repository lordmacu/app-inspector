#include "statenative.h"

#include <android/log.h>
#include <dlfcn.h>
#include <sys/uio.h>
#include <unistd.h>

#include <array>
#include <atomic>
#include <mutex>

#include "emitter.h"
#include "hooks.h"
#include "nativehook.h"
#include "nativehookhw.h"
#include "statecore.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "inspector", __VA_ARGS__)

namespace insp {

namespace {

struct NRt { std::string loc; int hwSlot = -1; };

std::mutex gMu;  // altas y bajas (hilo servidor). Orden: gMu -> candado de nativehookhw -> agrupador; el lector no toma gMu.
StateWatchTable gTable{kStateNativeWireBase, kStateMaxNative};
// Arreglo fijo (no crece bajo el lector): stateHwHit lee `loc` sin candado. Se escribe antes de hwWatchSet y no se toca
// hasta despues de hwHookClear; los dos toman el candado con el que el lector drena, que ordena escrituras y lecturas.
std::array<NRt, kStateMaxNative> gRt;
std::atomic<int> gActive{0};

bool sink(const uint8_t* f, size_t n) { return stateEmitHooks(f, n); }

}  // namespace

bool stateNativeActive() { return gActive.load(std::memory_order_acquire) > 0; }

StateReply stateNativeWatch(const StateCmd& c) {
  if (c.kind != STATE_KIND_NATIVE_HW) return {2, 0, "el sondeo de región todavía no está disponible en este agente"};  // Task 22
  uint64_t addr = c.value;
  if (!c.module.empty()) {
    uint64_t base = nativeModuleBase(c.module);
    if (!base) return {3, 0, "el módulo " + c.module + " no está cargado"};
    addr = base + c.value;
  }
  std::string why = stateNativeAddrProblem(nativeSelfMaps(), addr, c.len);
  if (!why.empty()) return {6, 0, why};

  std::lock_guard<std::mutex> g(gMu);
  uint16_t id = 0;
  StateWatchTable::Add a = gTable.add({c.module, std::to_string(c.value), "hw" + std::to_string(c.len)}, id);
  if (a == StateWatchTable::Add::Full) return {5, 0, "tope de " + std::to_string(kStateMaxNative) + " vigilancias nativas"};
  if (a == StateWatchTable::Add::Existing) return stateReplyOk(id, false);
  NRt& rt = gRt[id - kStateNativeWireBase];
  rt.loc = stateNativeLoc(c.module, c.value);
  std::vector<uint8_t> f;
  stateHookDefFrame(f, id, rt.loc);  // antes de armar: un HOOK nunca llega sin su definicion
  if (!emitterRegisterHookDef(f.data(), f.size())) {
    gTable.remove(id);
    return {4, 0, "no se pudo registrar la vigilancia (registro de definiciones lleno)"};
  }
  std::string err;
  rt.hwSlot = hwWatchSet(addr, static_cast<uint8_t>(c.len), id, rt.loc, err);
  if (rt.hwSlot < 0) { gTable.remove(id); return {4, 0, err}; }
  gActive.fetch_add(1, std::memory_order_acq_rel);
  LOGI("estado: vigilancia 0x%x %s instalada (watchpoint de %u B en 0x%llx)", id, rt.loc.c_str(), c.len,
       static_cast<unsigned long long>(addr));
  return stateReplyOk(id, false);
}

StateReply stateNativeUnwatch(uint16_t watchId) {
  std::lock_guard<std::mutex> g(gMu);
  if (!gTable.active(watchId)) return stateReplyNoWatch();
  NRt& rt = gRt[watchId - kStateNativeWireBase];
  hwHookClear(rt.hwSlot);  // al volver, el lector ya no esta ni entrara en stateHwHit con este id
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
    if (!stateCoalescer().offer(wireId, addr, now, f, sink)) countDropped(Channel::Hooks);
  } catch (...) {
  }
}

}  // namespace insp
