#include "sslhook.h"
#include <android/log.h>
#include <dlfcn.h>
#include <sched.h>
#include <atomic>
#include <mutex>
#include <cstdint>
#include <cstring>
#include "dobby.h"
#include "dobbylock.h"
#include "elfsym.h"
#include "nettls.h"
#include "sslpreview.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "inspector", __VA_ARGS__)

namespace insp {
namespace {

constexpr size_t kPreviewCap = 256;

using SslIoFn = int (*)(void*, void*, int);
// Un solo destino por funcion: si hay varias copias de libssl se engancha la primera que se resuelva.
std::atomic<SslIoFn> gOrigRead{nullptr};
std::atomic<SslIoFn> gOrigWrite{nullptr};
// Ruta de la lib enganchada de cada uno: se escribe ANTES del store release de su gOrig* (quien lo ve no nulo la lee entera).
char gReadPath[256];
char gWritePath[256];

// DobbyHook activa el parche y DESPUES escribe el original: un hilo puede entrar al fake antes. Espera ese instante.
SslIoFn waitOrig(std::atomic<SslIoFn>& a) {
  SslIoFn f;
  while (!(f = a.load(std::memory_order_acquire))) sched_yield();
  return f;
}

// Sin estado compartido: copia a la pila y loguea. len siempre acota la lectura de buf.
void logPlain(void* ssl, const char* dir, const void* buf, int len) {
  if (!buf || len <= 0) return;
  nativeTlsEmit(ssl, dir[0] == 'w', buf, static_cast<size_t>(len));  // pipeline de red (no-op sin captura)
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

// Una sola vez por simbolo: busca en los libssl*/libcrypto* ya mapeados (tabla .dynsym en memoria, ignora el namespace
// del linker, p. ej. /apex/com.android.conscrypt/lib64/libssl.so). Primera copia que lo exporte.
bool hookOne(const char* sym, void* fake, std::atomic<SslIoFn>* orig, char* hookedPath) {
  if (orig->load(std::memory_order_acquire)) return true;
  char path[256];
  void* addr = elfFindLoaded("libssl", sym, path);
  if (!addr) addr = elfFindLoaded("libcrypto", sym, path);
  if (!addr) return false;  // aun no cargada: se reintenta tras la proxima carga de librerias
  void* o = nullptr;
  int rc;
  { std::lock_guard<std::mutex> dl(dobbyMutex()); rc = DobbyHook(addr, fake, &o); }
  if (rc != 0 || !o) { LOGI("nativetls: DobbyHook %s fallo rc=%d (%s)", sym, rc, path); return false; }
  std::strcpy(hookedPath, path);  // elfFindLoaded la deja terminada en NUL (<= 255)
  orig->store(reinterpret_cast<SslIoFn>(o), std::memory_order_release);
  LOGI("nativetls: %s enganchado en %s @%p", sym, path, addr);
  return true;
}

}  // namespace

bool sslHookTry() {
  static std::once_flag defs;
  std::call_once(defs, [] { nativeTlsInit(); });
  static std::mutex mu;  // escaneo y VMInit pueden coincidir; fuera de los hooks
  std::lock_guard<std::mutex> g(mu);
  bool w = hookOne("SSL_write", reinterpret_cast<void*>(fakeWrite), &gOrigWrite, gWritePath);
  bool r = hookOne("SSL_read", reinterpret_cast<void*>(fakeRead), &gOrigRead, gReadPath);
  return w && r;
}

bool sslHookCoversConscrypt() {
  static std::atomic<int> st{0};  // 0 sin decidir, 1 si, 2 no
  int s = st.load(std::memory_order_acquire);
  if (s) return s == 1;
  if (!gOrigRead.load(std::memory_order_acquire) || !gOrigWrite.load(std::memory_order_acquire)) return false;  // aun no
  char jc[256];
  if (!elfFindLoaded("libjavacrypto", "JNI_OnLoad", jc)) return false;  // Conscrypt de plataforma aun sin cargar: luego
  bool yes = sameLibDir(jc, gReadPath) && sameLibDir(jc, gWritePath);
  LOGI("nativetls: libssl %s %s la Conscrypt de plataforma (%s): sus tls.* %s", gReadPath, yes ? "es el de" : "NO es el de",
       jc, yes ? "no se emiten (duplicarian tls.native.*)" : "se emiten");
  st.store(yes ? 1 : 2, std::memory_order_release);
  return yes;
}

}  // namespace insp
