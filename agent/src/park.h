#pragma once
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <functional>
#include <mutex>

#include "ivwire.h"

namespace insp {

// Casillero de un hilo en pausa (fase 7, Task 4). Puro: sin JVMTI; el reloj, la atencion de ordenes y el "cada segundo"
// se inyectan. Una instancia por hilo en pausa (tope 4, ver parkTryAcquire). El hilo en pausa llama enter() ANTES de mandar
// IV_PARKED (asi un Resume que llegue enseguida no se pierde) y despues run().
enum class ParkOrder : uint8_t { None, Continue, StepInto, StepOver, StepOut, Inspect, SetLocal, ResumeAll };
enum class ResumeReason : uint8_t { Order = 0, Timeout = 1, ClearAll = 2, Disconnected = 3 };

class ParkSlot {
 public:
  explicit ParkSlot(uint32_t pollMs = 100) : pollMs_(pollMs) {}   // pollMs: espera del bucle (los tests usan 1)

  void enter();                                                   // marca el casillero "en pausa"
  // Hilo servidor. false si el casillero no esta en pausa. Inspect/SetLocal se encolan (copia de *c) y se atienden en el hilo
  // en pausa, que sigue en pausa; el resto es una orden de salida (ResumeAll = motivo Disconnected).
  bool post(ParkOrder o, const IvCmd* c = nullptr);
  bool postResumeAll(ResumeReason why);                           // ClearAll (2) o Disconnected (3)
  // Bucle del hilo en pausa: espera de a pollMs; atiende Inspect/SetLocal con `serve` en el propio hilo; sale con el motivo.
  // nowMs: reloj en ms. every1s: una vez por cada segundo cumplido.
  ResumeReason run(uint32_t timeoutMs, const std::function<void(const IvCmd&)>& serve, const std::function<uint64_t()>& nowMs,
                   const std::function<void()>& every1s);
  ParkOrder resumeMode() const;                                   // Continue / Step* tras salir de run
  bool parked() const;

 private:
  mutable std::mutex m_;
  std::condition_variable cv_;
  uint32_t pollMs_;
  bool in_ = false;
  ParkOrder exitOrder_ = ParkOrder::None;
  ResumeReason exitReason_ = ResumeReason::Order;
  ParkOrder mode_ = ParkOrder::Continue;
  std::deque<IvCmd> cmds_;
};

// Tope de hilos en pausa a la vez (4) y ids de pausa correlativos (desde 1). false = tope (IV_EVENT 6).
constexpr int kMaxParked = 4;
bool parkTryAcquire(uint32_t& parkId);
void parkRelease();                 // al salir de la pausa (o si IV_PARKED no se pudo armar)
int parkActive();
#ifdef INSPECTOR_TESTING
void parkResetForTest();
#endif

}  // namespace insp
