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
enum class ParkOrder : uint8_t { None, Continue, StepInto, StepOver, StepOut, Inspect, SetLocal, ResumeAll, Hold, ForceReturn };
enum class ResumeReason : uint8_t { Order = 0, Timeout = 1, ClearAll = 2, Disconnected = 3 };

constexpr uint32_t kHoldCapMs = 300000;   // tope duro de una pausa que se renueva (5 min)

class ParkSlot {
 public:
  explicit ParkSlot(uint32_t pollMs = 100) : pollMs_(pollMs) {}   // pollMs: espera del bucle (los tests usan 1)

  void enter();                                                   // marca el casillero "en pausa"
  // Hilo servidor. false si el casillero no esta en pausa. Inspect/SetLocal se encolan (copia de *c) y se atienden en el hilo
  // en pausa, que sigue en pausa; ForceReturn tambien se encola y se sirve en el hilo en pausa, pero ademas sale del bucle
  // (se reanuda tras forzar el retorno); el resto es una orden de salida. Con una orden de salida ya
  // puesta, Inspect/SetLocal/ForceReturn devuelven false (el servidor contesta status 7). ResumeAll NO va por aqui: false; usar postResumeAll.
  bool post(ParkOrder o, const IvCmd* c = nullptr);
  // Hold: renueva el plazo (vuelve a contar desde ahora, con tope duro max(timeoutMs, kHoldCapMs) desde el inicio); no sale. false si no esta en pausa.
  bool postResumeAll(ResumeReason why);                           // ClearAll (2) o Disconnected (3)
  // Bucle del hilo en pausa: espera de a pollMs; atiende Inspect/SetLocal con `serve` en el propio hilo; sale con el motivo.
  // nowMs: reloj en ms, MONOTONICO (steady_clock; con otro, un salto hacia atras rompe el vencimiento). every1s: una vez por
  // cada segundo cumplido. timeoutMs == 0 vence al instante: el cableado traduce "0 = por defecto" (20 s principal / 120 s otros,
  // topes 60 / 600 s) ANTES de llamar.
  // reject (opcional): al vencer la pausa, recibe cada Inspect/SetLocal ya aceptado por post() que no se llego a atender, para
  // que el servidor conteste status 7 (si no, ese reqId queda sin respuesta). Se llama en el hilo en pausa, antes de volver.
  ResumeReason run(uint32_t timeoutMs, const std::function<void(const IvCmd&)>& serve, const std::function<uint64_t()>& nowMs,
                   const std::function<void()>& every1s, const std::function<void(const IvCmd&)>& reject = nullptr);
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
  bool renew_ = false;
};

// TODO(fase7-T4): el registro parkId -> ParkSlot* necesita su propio lock (el servidor hace post con el lock tomado), borrar
// la entrada ANTES de destruir el casillero (vive en la pila del hilo en pausa) y no reusar un parkId viejo.
// Tope de hilos en pausa a la vez (4) y ids de pausa correlativos (desde 1). false = tope (IV_EVENT 6).
constexpr int kMaxParked = 4;
bool parkTryAcquire(uint32_t& parkId);
void parkRelease();                 // al salir de la pausa (o si IV_PARKED no se pudo armar)
int parkActive();
#ifdef INSPECTOR_TESTING
void parkResetForTest();
#endif

}  // namespace insp
