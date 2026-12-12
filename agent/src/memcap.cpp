#include "memcap.h"

#include <android/log.h>
#include <dlfcn.h>
#include <unistd.h>
#include <atomic>
#include <mutex>
#include <cstdint>
#include <string>

#include "elfgot.h"
#include "memcaphook.h"
#include "emitter.h"
#include "hooks.h"
#include "hooktable.h"
#include "memcapfilter.h"
#include "wire.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "inspector", __VA_ARGS__)

namespace insp {
namespace {

// Id de cable propio (fuera de la tabla fija y de kNativeHookWireBase=0x6000): el recorder lo rutea por el HOOK_DEF que
// registramos, no por la tabla. Categoria "memcap" (no "net"): se guarda como evento suelto, visible en `events` y
// buscable con `find-value`; no pasa por el reensamblador de `net` (que descartaria estos fragmentos de memcpy).
constexpr uint16_t kMemCapWireId = 0x5000;

using MemcpyFn = void* (*)(void*, const void*, size_t);
using ChkFn = void* (*)(void*, const void*, size_t, size_t);

std::atomic<MemcpyFn> gOrigCpy{nullptr};
std::atomic<MemcpyFn> gOrigMove{nullptr};
std::atomic<ChkFn> gOrigChk{nullptr};

void registerDef() {
  try {
    std::vector<uint8_t> f;
    WireWriter w(f);
    w.begin(MSG_HOOK_DEF);
    w.u16(kMemCapWireId);
    w.str("memcap");
    w.str("copy");
    w.end();
    bool ok = emitterRegisterHookDef(f.data(), f.size());
    LOGI("memcap: HOOK_DEF registrado=%d", ok);
  } catch (...) {
  }
}

// Un buffer que paso el filtro HTTP/JSON sale como evento `memcap` (un valor STRING con los bytes), que `events` muestra
// y `find-value` indexa. No reensambla: cada memcpy casado es un evento suelto.
void cap(const void* s, size_t n) {
  static thread_local bool tIn;  // la emision usa libc por dentro; no reentrar en el gancho del propio modulo
  if (tIn || !s || n < 16 || n > (1u << 20)) return;
  if (!nativeTlsActive()) return;  // agente inactivo / sin cliente: ni filtra ni emite
  const char* p = static_cast<const char*>(s);
  if (!looksLikeHttp(p, n)) return;
  if (looksLikeP2P(p, n)) return;  // control P2P (la "reproduccion"): ruido que ahogaba el ring; se suelta en origen
  tIn = true;
  try {
    HookFrameBusy busy;  // un native-hook inline sobre memcpy/malloc no reescribe la trama a medio armar
    std::vector<uint8_t>& f = hookFrameBuf();
    WireWriter w(f);
    w.begin(MSG_HOOK);
    w.u64(hookNowNanos());
    w.u32(static_cast<uint32_t>(gettid()));
    w.u16(kMemCapWireId);
    w.u8(httpOutgoing(p, n) ? 0 : 1);          // fase = direccion: 0 peticion (saliente), 1 respuesta (entrante)
    w.u64(0);                                  // sin objId
    w.u8(1);                                   // un valor
    // 16 KB (acotado al ring): un cuerpo HTTP/JSON (variantes, URL resuelta) entra entero; el cap normal de hooks (512) lo cortaba.
    size_t cap = hookValueCap(16 * 1024, 1, kHookRingBytes);
    w.valueString(std::string_view(p, n), cap);
    w.end();
    if (!emit(f.data(), f.size(), Channel::Hooks)) hooksNoteDrop(kMemCapWireId);
    hookFrameDone();
  } catch (...) {
  }
  tIn = false;
}

void* myCpy(void* d, const void* s, size_t n) { cap(s, n); return gOrigCpy.load(std::memory_order_acquire)(d, s, n); }
void* myMove(void* d, const void* s, size_t n) { cap(s, n); return gOrigMove.load(std::memory_order_acquire)(d, s, n); }
void* myChk(void* d, const void* s, size_t n, size_t dl) { cap(s, n); return gOrigChk.load(std::memory_order_acquire)(d, s, n, dl); }

// Resuelve el original con dlsym (la libc real, sin depender del binding perezoso del slot) y reescribe el GOT del
// modulo para que apunte a `fake`. Una sola vez por simbolo. Devuelve true si quedo enganchado.
template <typename Fn>
bool hookOne(const char* mod, const char* sym, void* fake, std::atomic<Fn>& orig, bool& done) {
  return gotHookOnce<Fn>(done, orig, [&] { return reinterpret_cast<Fn>(dlsym(RTLD_DEFAULT, sym)); }, [&] {
    int n = elfGotHook(mod, sym, fake);
    if (n <= 0) LOGI("memcap: %s no importado por %s (o no mapeado aun)", sym, mod);
    else LOGI("memcap: %s enganchado por GOT en %s (%d slot/s)", sym, mod, n);
    return n;
  });
}

}  // namespace

bool memCapTry(const char* module) {
  if (!module || !*module) return true;
  static std::once_flag defs;
  std::call_once(defs, [] { registerDef(); });  // registra el HOOK_DEF de memcap (categoria propia, no net)
  static std::mutex mu;  // escaneo fuera de los fakes
  std::lock_guard<std::mutex> g(mu);
  static bool doneCpy, doneMove, doneChk;  // bajo `mu`
  bool a = hookOne<MemcpyFn>(module, "memcpy", reinterpret_cast<void*>(myCpy), gOrigCpy, doneCpy);
  bool b = hookOne<MemcpyFn>(module, "memmove", reinterpret_cast<void*>(myMove), gOrigMove, doneMove);
  hookOne<ChkFn>(module, "__memcpy_chk", reinterpret_cast<void*>(myChk), gOrigChk, doneChk);  // opcional: no todos lo importan
  return a && b;
}

}  // namespace insp
