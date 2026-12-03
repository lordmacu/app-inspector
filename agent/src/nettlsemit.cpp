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
  if (!p || n == 0 || !captureActive()) return;
  try {
    static const int ids[2] = {findVirtual(kNetTlsNativeReadName), findVirtual(kNetTlsNativeWriteName)};
    int id = ids[outgoing ? 1 : 0];
    if (id < 0 || hooksUnavailable(static_cast<uint16_t>(id))) return;
    std::vector<uint8_t>& f = hookFrameBuf();  // bufer thread_local del hilo (mismo invariante de orden que el motor)
    size_t cap = hookValueCap(currentMaxBytes(), 1, kHookRingBytes);
    buildNativeTlsFrame(f, hookNowNanos(), static_cast<uint32_t>(gettid()), static_cast<uint16_t>(id), outgoing,
                        static_cast<uint64_t>(reinterpret_cast<uintptr_t>(ssl)), static_cast<const uint8_t*>(p), n, cap);
    bool ok = emit(f.data(), f.size(), Channel::Hooks);
    if (!ok) hooksNoteDrop(static_cast<uint16_t>(id));
    static std::atomic<bool> firstOk{false}, firstDrop{false};  // diagnostico: una linea por resultado
    if (ok ? !firstOk.exchange(true) : !firstDrop.exchange(true))
      LOGI("nativetls: primer claro %s al canal de red (hookId=%d, %zu bytes)", ok ? "emitido" : "DESCARTADO", id, n);
    hookFrameDone();
  } catch (...) {
  }
}

}  // namespace insp
