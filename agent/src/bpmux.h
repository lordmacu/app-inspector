#pragma once
#include <jni.h>

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <mutex>

#include "jvmti.h"

namespace insp {

// Multiplexor de breakpoints (fase 7, Task 3): cuenta de referencias por (metodo, location). El primer oyente pone el
// breakpoint JVMTI y el ultimo lo quita, asi una regla que se va nunca le saca el breakpoint a un gancho (los ganchos
// tambien se registran aqui, aunque se siguen despachando con findArmed). El lado JVMTI se inyecta: se prueba sin VM.
enum class BpKind : uint8_t { Hook = 0, Rule = 1, Break = 2, NetServe = 3, Main = 4 /* fase 9 */ };
struct BpListener {
  BpKind kind;
  uint32_t id;
};

class BpMux {
 public:
  using SetFn = bool (*)(jmethodID, jlocation);
  using ClearFn = void (*)(jmethodID, jlocation);
  static constexpr size_t kSlots = 1 << 15;    // (metodo, location) distintos; una entrada nunca se borra
  static constexpr size_t kPerSite = 8;        // oyentes por (metodo, location)

  BpMux(SetFn set, ClearFn clear);
  ~BpMux();
  BpMux(const BpMux&) = delete;
  BpMux& operator=(const BpMux&) = delete;
  // Solo hilo servidor / VMInit / ClassPrepare (mutex propio, nunca desde un Breakpoint). SetBreakpoint con el primero.
  // false: sin lugar (tabla o sitio lleno), id >= 2^24 o SetBreakpoint fallo; no queda nada a medias.
  bool add(jmethodID m, jlocation loc, BpListener l);
  // ClearBreakpoint con el ultimo. Un oyente que no esta: no hace nada.
  void remove(jmethodID m, jlocation loc, BpListener l);
  // Callback: sin locks ni memoria (seqlock); ordenados Hook -> Rule -> Break -> ... y por id dentro de cada tipo.
  size_t listeners(jmethodID m, jlocation loc, BpListener* out, size_t max) const noexcept;

 private:
  struct Slot {
    std::atomic<jmethodID> m;
    std::atomic<int64_t> loc;
    std::atomic<uint32_t> seq;   // impar = escribiendo
    std::atomic<uint32_t> n;
    std::atomic<uint32_t> ls[kPerSite];  // kind << 24 | id (id < 2^24)
  };
  Slot* find(jmethodID m, jlocation loc, bool create) const;
  SetFn set_;
  ClearFn clear_;
  Slot* slots_;  // calloc: las paginas solo ocupan memoria al usarse
  std::mutex mu_;
};

// El del proceso (SetBreakpoint/ClearBreakpoint con el jvmtiEnv de bpmuxSetEnv; DUPLICATE cuenta como puesto).
BpMux& bpmux();
void bpmuxSetEnv(jvmtiEnv* ti);

}  // namespace insp
