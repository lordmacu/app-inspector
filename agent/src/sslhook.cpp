#include "sslhook.h"
#include <android/log.h>
#include <dlfcn.h>
#include <sched.h>
#include <atomic>
#include <cstdint>
#include "dobby.h"
#include "sslpreview.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "inspector", __VA_ARGS__)

namespace insp {
namespace {

constexpr size_t kPreviewCap = 256;

using SslIoFn = int (*)(void*, void*, int);
// Un solo destino por funcion: si hay varias copias de libssl se engancha la primera que se resuelva.
std::atomic<SslIoFn> gOrigRead{nullptr};
std::atomic<SslIoFn> gOrigWrite{nullptr};

// DobbyHook activa el parche y DESPUES escribe el original: un hilo puede entrar al fake antes. Espera ese instante.
SslIoFn waitOrig(std::atomic<SslIoFn>& a) {
  SslIoFn f;
  while (!(f = a.load(std::memory_order_acquire))) sched_yield();
  return f;
}

// Sin estado compartido: copia a la pila y loguea. len siempre acota la lectura de buf.
void logPlain(void* ssl, const char* dir, const void* buf, int len) {
  if (!buf || len <= 0) return;
  char pv[kPreviewCap + 1];
  sslPreview(pv, kPreviewCap, buf, static_cast<size_t>(len));
  LOGI("ssl=%p dir=%s len=%d %s", ssl, dir, len, pv);
}

int fakeWrite(void* ssl, void* buf, int num) {
  logPlain(ssl, "write", buf, num);  // el claro esta en buf ANTES del original
  return waitOrig(gOrigWrite)(ssl, buf, num);
}

int fakeRead(void* ssl, void* buf, int num) {
  int ret = waitOrig(gOrigRead)(ssl, buf, num);
  if (ret > 0 && ret <= num) logPlain(ssl, "read", buf, ret);  // el claro esta en buf AL RETORNAR, ret bytes
  return ret;
}

void* resolve(const char* sym) {
  if (void* a = dlsym(RTLD_DEFAULT, sym)) return a;  // libssl visible a la app o .so propio que exporta
  // libssl del sistema ya cargado, si el namespace del linker deja abrirlo (suele no dejar en Android 7+).
  void* h = dlopen("libssl.so", RTLD_NOW | RTLD_NOLOAD);
  return h ? dlsym(h, sym) : nullptr;
}

bool hookOne(const char* sym, void* fake, std::atomic<SslIoFn>* orig) {
  void* addr = resolve(sym);
  if (!addr) { LOGI("nativetls: %s no resuelto", sym); return false; }
  void* o = nullptr;
  int rc = DobbyHook(addr, fake, &o);
  if (rc != 0 || !o) { LOGI("nativetls: DobbyHook %s fallo rc=%d", sym, rc); return false; }
  orig->store(reinterpret_cast<SslIoFn>(o), std::memory_order_release);
  LOGI("nativetls: %s enganchado en %p", sym, addr);
  return true;
}

}  // namespace

void sslHookInstall() {
  static std::atomic<bool> done{false};
  if (done.exchange(true)) return;
  hookOne("SSL_write", reinterpret_cast<void*>(fakeWrite), &gOrigWrite);
  hookOne("SSL_read", reinterpret_cast<void*>(fakeRead), &gOrigRead);
}

}  // namespace insp
