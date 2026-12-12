#include "mapscloak.h"

#include <android/log.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <unistd.h>
#include <stdio.h>
#include <string.h>
#include <sys/syscall.h>
#include <linux/memfd.h>
#include <stdarg.h>
#include <atomic>
#include <mutex>
#include <string>

#include "dobby.h"
#include "dobbylock.h"
#include "elfgot.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "inspector", __VA_ARGS__)

namespace insp {
namespace {

using FopenFn = FILE* (*)(const char*, const char*);
using OpenFn = int (*)(const char*, int, ...);
using OpenatFn = int (*)(int, const char*, int, ...);
using SyscallFn = long (*)(long, ...);
std::atomic<FopenFn> gOrigFopen{nullptr};
std::atomic<OpenFn> gOrigOpen{nullptr};
std::atomic<OpenatFn> gOrigOpenat{nullptr};
std::atomic<SyscallFn> gOrigSyscall{nullptr};

// Subcadenas (en el pathname de una linea de maps) cuyas lineas se ocultan. libopenjdkjvmti es la firma JVMTI que el
// anti-tamper (libranger (anti-tamper que lee /proc/self/maps)) busca al escanear /proc/self/maps; los nombres del agente
// se filtran por si acaso (el .so stageado y un nombre viejo).
bool lineHidden(const char* s, size_t len) {
  static const char* pats[] = {"libopenjdkjvmti", "libnative_metrics", "libinspector"};
  for (const char* p : pats) {
    if (memmem(s, len, p, strlen(p))) return true;
  }
  return false;
}

// Solo rutas */maps del PROPIO proceso (self, thread-self, o /proc/<nuestro-pid>/...): no tocar maps de otros procesos.
bool isSelfMapsPath(const char* path) {
  if (!path || strncmp(path, "/proc/", 6) != 0) return false;
  size_t n = strlen(path);
  if (n < 5 || strcmp(path + n - 5, "/maps") != 0) return false;
  if (strncmp(path, "/proc/self/", 11) == 0) return true;
  if (strncmp(path, "/proc/thread-self/", 18) == 0) return true;
  char pfx[32];
  int l = snprintf(pfx, sizeof pfx, "/proc/%d/", getpid());
  return l > 0 && strncmp(path, pfx, static_cast<size_t>(l)) == 0;
}

// Lee el maps real por SYSCALL CRUDO (no por open/fopen, que estan/pueden estar enganchados) y escribe en un memfd una
// copia sin las lineas ocultas. Devuelve el fd del memfd (posicionado al inicio), o -1 (fail-open).
int makeFilteredMaps() {
  int rf = static_cast<int>(syscall(SYS_openat, AT_FDCWD, "/proc/self/maps", O_RDONLY | O_CLOEXEC, 0));
  if (rf < 0) return -1;
  std::string all;
  try {
    all.reserve(1 << 16);
    char buf[8192];
    ssize_t k;
    while ((k = read(rf, buf, sizeof buf)) > 0) all.append(buf, static_cast<size_t>(k));
  } catch (...) {
    close(rf);
    return -1;
  }
  close(rf);
  int mf = static_cast<int>(syscall(SYS_memfd_create, "maps", MFD_CLOEXEC));
  if (mf < 0) return -1;
  size_t i = 0;
  while (i < all.size()) {
    size_t e = all.find('\n', i);
    size_t end = (e == std::string::npos) ? all.size() : e + 1;
    if (!lineHidden(all.data() + i, end - i)) {
      if (write(mf, all.data() + i, end - i) < 0) { close(mf); return -1; }
    }
    i = end;
  }
  if (lseek(mf, 0, SEEK_SET) < 0) { close(mf); return -1; }
  return mf;
}

FILE* fakeFopen(const char* path, const char* mode) {
  if (isSelfMapsPath(path)) {
    int mf = makeFilteredMaps();
    LOGI("mapscloak: INTERCEPT fopen %s -> memfd=%d", path, mf);
    if (mf >= 0) {
      FILE* f = fdopen(mf, "r");
      if (f) return f;
      close(mf);
    }
  }
  FopenFn orig = gOrigFopen.load(std::memory_order_acquire);
  return orig ? orig(path, mode) : nullptr;
}

// GOT-fake de open(path, flags[, mode]) scoped a libranger: una lectura cruda de un maps del proceso devuelve el memfd
// filtrado; lo demas pasa al open real (resuelto por dlsym, no por el slot).
int fakeOpen(const char* path, int flags, ...) {
  if (isSelfMapsPath(path)) {
    int mf = makeFilteredMaps();
    if (mf >= 0) return mf;
  }
  int mode = 0;
  if (flags & O_CREAT) { va_list ap; va_start(ap, flags); mode = va_arg(ap, int); va_end(ap); }
  OpenFn orig = gOrigOpen.load(std::memory_order_acquire);
  return orig ? orig(path, flags, mode) : -1;
}

// GOT-fake de openat(dirfd, path, flags[, mode]) scoped a libranger.
int fakeOpenat(int dirfd, const char* path, int flags, ...) {
  if (isSelfMapsPath(path)) {
    int mf = makeFilteredMaps();
    if (mf >= 0) return mf;
  }
  int mode = 0;
  if (flags & O_CREAT) { va_list ap; va_start(ap, flags); mode = va_arg(ap, int); va_end(ap); }
  OpenatFn orig = gOrigOpenat.load(std::memory_order_acquire);
  return orig ? orig(dirfd, path, flags, mode) : -1;
}

// GOT-fake de syscall(num, ...) scoped a libranger: solo intercepta openat sobre un maps del proceso; cualquier otra
// syscall se reenvia tal cual (hasta 6 args; syscall ignora los sobrantes). Asi libranger no ve libopenjdkjvmti aunque
// lea maps por syscall crudo en vez de open/fopen.
long fakeSyscall(long num, long a1, long a2, long a3, long a4, long a5, long a6) {
  if (num == SYS_openat && isSelfMapsPath(reinterpret_cast<const char*>(a2))) {
    int mf = makeFilteredMaps();
    if (mf >= 0) return mf;
  }
#ifdef SYS_open
  if (num == SYS_open && isSelfMapsPath(reinterpret_cast<const char*>(a1))) {
    int mf = makeFilteredMaps();
    if (mf >= 0) return mf;
  }
#endif
  SyscallFn orig = gOrigSyscall.load(std::memory_order_acquire);
  return orig ? orig(num, a1, a2, a3, a4, a5, a6) : -1;
}

}  // namespace

void mapsCloakInstall() {
  static std::once_flag once;
  std::call_once(once, [] {
    // Solo fopen: libranger lee /proc/self/maps por fop()+fgets (importa fopen, NO openat). Se engancha fopen (funcion
    // grande, trampolin seguro) y NO open/openat (stubs de syscall diminutos: Dobby no puede relocar y recursa -> crash).
    void* addr = dlsym(RTLD_DEFAULT, "fopen");
    if (!addr) { LOGI("mapscloak: fopen no resuelto"); return; }
    void* o = nullptr;
    int rc;
    { std::lock_guard<std::mutex> dl(dobbyMutex()); rc = DobbyHook(addr, reinterpret_cast<void*>(fakeFopen), &o); }
    if (rc != 0 || !o) { LOGI("mapscloak: DobbyHook fopen fallo rc=%d", rc); return; }
    gOrigFopen.store(reinterpret_cast<FopenFn>(o), std::memory_order_release);
    LOGI("mapscloak: fopen enganchado, /proc/self/maps filtrado");
  });
}

bool mapsCloakTry(const char* module) {
  if (!module || !*module) return true;
  static std::mutex mu;
  std::lock_guard<std::mutex> g(mu);
  static bool done = false;
  if (done) return true;
  // Originales por dlsym (libc real), no por el slot que vamos a reescribir.
  if (!gOrigOpen.load()) gOrigOpen.store(reinterpret_cast<OpenFn>(dlsym(RTLD_DEFAULT, "open")), std::memory_order_release);
  if (!gOrigOpenat.load()) gOrigOpenat.store(reinterpret_cast<OpenatFn>(dlsym(RTLD_DEFAULT, "openat")), std::memory_order_release);
  if (!gOrigSyscall.load()) gOrigSyscall.store(reinterpret_cast<SyscallFn>(dlsym(RTLD_DEFAULT, "syscall")), std::memory_order_release);
  int no = elfGotHook(module, "open", reinterpret_cast<void*>(fakeOpen));
  int noa = elfGotHook(module, "openat", reinterpret_cast<void*>(fakeOpenat));
  int noa64 = elfGotHook(module, "openat64", reinterpret_cast<void*>(fakeOpenat));
  int ns = elfGotHook(module, "syscall", reinterpret_cast<void*>(fakeSyscall));
  if (no > 0 || noa > 0 || noa64 > 0 || ns > 0) {
    done = true;  // el modulo ya esta mapeado y reescrito: no reintentar
    char m[128];
    snprintf(m, sizeof m, "mapsCloakTry GOT %s open=%d openat=%d openat64=%d syscall=%d", module, no, noa, noa64, ns);
    LOGI("mapscloak: %s", m);
  }
  return done;
}

}  // namespace insp
