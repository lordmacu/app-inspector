// Helpers compartidos del agente (reloj, lectura de memoria propia, maps, JVMTI/JNI RAII). Solo inline.
#pragma once

#include <jni.h>
#include <jvmti.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <time.h>
#include <unistd.h>

#include <cstdint>
#include <cstdio>
#include <string>

namespace insp {

inline uint64_t monoNs() {
  timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return static_cast<uint64_t>(t.tv_sec) * 1000000000ull + static_cast<uint64_t>(t.tv_nsec);
}
inline uint64_t monoMs() { return monoNs() / 1000000ull; }

inline uint32_t rd32(const uint8_t* p) { return p[0] | p[1] << 8 | p[2] << 16 | static_cast<uint32_t>(p[3]) << 24; }

// Lee n bytes de la propia memoria sin SIGSEGV (process_vm_readv devuelve error en una pagina sin mapear). Devuelve cuantos copio.
inline size_t selfReadSome(uint64_t addr, void* out, size_t n) {
  if (n == 0) return 0;
  iovec l{out, n}, r{reinterpret_cast<void*>(static_cast<uintptr_t>(addr)), n};
  ssize_t got = process_vm_readv(getpid(), &l, 1, &r, 1, 0);
  return got > 0 ? static_cast<size_t>(got) : 0;
}
// Todo o nada.
inline bool selfReadAll(uint64_t addr, void* dst, size_t n) {
  iovec l{dst, n}, r{reinterpret_cast<void*>(static_cast<uintptr_t>(addr)), n};
  return process_vm_readv(getpid(), &l, 1, &r, 1, 0) == static_cast<ssize_t>(n);
}

inline std::string readMaps() {
  std::string maps;
  if (FILE* f = fopen("/proc/self/maps", "r")) {
    char buf[8192];
    size_t n;
    while ((n = fread(buf, 1, sizeof buf, f)) > 0 && maps.size() < (8u << 20)) maps.append(buf, n);
    fclose(f);
  }
  return maps;
}

inline void dealloc(jvmtiEnv* ti, void* p) { if (p) ti->Deallocate(static_cast<unsigned char*>(p)); }

// Limpia al salir (tambien por excepcion C++) una excepcion Java que hayamos provocado nosotros.
struct ClearOwnException {
  JNIEnv* jni;
  bool own;
  ~ClearOwnException() { if (own && jni->ExceptionCheck()) jni->ExceptionClear(); }
};
struct LocalFrame {
  JNIEnv* jni;
  bool ok;
  explicit LocalFrame(JNIEnv* j, jint cap = 16) : jni(j), ok(j->PushLocalFrame(cap) == JNI_OK) {}
  ~LocalFrame() { if (ok) jni->PopLocalFrame(nullptr); }
};

}  // namespace insp
