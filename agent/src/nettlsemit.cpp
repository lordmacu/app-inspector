#include <unistd.h>
#include <cstring>
#include "emitter.h"
#include "hooks.h"
#include "hooktable.h"
#include "nettls.h"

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
    if (!emit(f.data(), f.size(), Channel::Hooks)) hooksNoteDrop(static_cast<uint16_t>(id));
    hookFrameDone();
  } catch (...) {
  }
}

}  // namespace insp
