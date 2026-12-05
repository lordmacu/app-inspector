#include <android/log.h>
#include <unistd.h>
#include <atomic>
#include <cstring>
#include "emitter.h"
#include "hooks.h"
#include "hooktable.h"
#include "nettls.h"
#include "wire.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "inspector", __VA_ARGS__)

namespace insp {
namespace {

int findVirtual(const char* name) {
  size_t n = 0;
  const HookSpec* t = hookTable(&n);
  for (size_t i = 0; i < n; i++)
    if ((t[i].flags & kHookVirtual) && std::strcmp(t[i].name, name) == 0) return static_cast<int>(i);
  return -1;
}

}  // namespace

void nativeTlsInit() noexcept {
  try {
    for (const char* name : {kNetTlsNativeWriteName, kNetTlsNativeReadName}) {
      int id = findVirtual(name);
      if (id < 0) { LOGI("nativetls: gancho virtual %s no esta en la tabla", name); continue; }
      std::vector<uint8_t> f;
      WireWriter w(f);
      w.begin(MSG_HOOK_DEF); w.u16(static_cast<uint16_t>(id)); w.str("net"); w.str(name); w.end();  // id de cable = indice (tabla fija)
      bool ok = emitterRegisterHookDef(f.data(), f.size());
      LOGI("nativetls: HOOK_DEF %s id=%d registrado=%d", name, id, ok);
    }
  } catch (...) {
  }
}

void nativeTlsEmit(const void* ssl, bool outgoing, const void* p, size_t n) noexcept {
  if (!p || n == 0) return;
  static std::atomic<uint64_t> gSkipped{0}, gEmitted{0}, gDropped{0};  // diagnostico: log en potencias de dos
  auto pow2 = [](uint64_t v) { return v && !(v & (v - 1)); };
  if (!nativeTlsActive()) {
    if (pow2(gSkipped.fetch_add(1, std::memory_order_relaxed) + 1)) LOGI("nativetls: claro ignorado, nativetls inactivo (ignorados=%llu)", static_cast<unsigned long long>(gSkipped.load()));
    return;
  }
  try {
    static const int ids[2] = {findVirtual(kNetTlsNativeReadName), findVirtual(kNetTlsNativeWriteName)};
    int id = ids[outgoing ? 1 : 0];
    if (id < 0 || hooksUnavailable(static_cast<uint16_t>(id))) return;
    HookFrameBusy busy;  // corre en el gancho de SSL (sin tBusy): un native-hook inline no reescribe esta trama
    std::vector<uint8_t>& f = hookFrameBuf();  // bufer thread_local del hilo (mismo invariante de orden que el motor)
    size_t cap = hookValueCap(currentMaxBytes(), 1, kHookRingBytes);
    buildNativeTlsFrame(f, hookNowNanos(), static_cast<uint32_t>(gettid()), static_cast<uint16_t>(id), outgoing,
                        static_cast<uint64_t>(reinterpret_cast<uintptr_t>(ssl)), static_cast<const uint8_t*>(p), n, cap);
    bool ok = emit(f.data(), f.size(), Channel::Hooks);
    if (!ok) hooksNoteDrop(static_cast<uint16_t>(id));
    uint64_t cnt = (ok ? gEmitted : gDropped).fetch_add(1, std::memory_order_relaxed) + 1;
    if (pow2(cnt)) LOGI("nativetls: claros emitidos=%llu descartados=%llu (hookId=%d, ultimo %zu bytes)",
                        static_cast<unsigned long long>(gEmitted.load()), static_cast<unsigned long long>(gDropped.load()), id, n);
    hookFrameDone();
  } catch (...) {
  }
}

}  // namespace insp
