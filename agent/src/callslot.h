#pragma once
#include <cstdint>
#include <mutex>

namespace insp {

// Una llamada a la vez (fase 9, Task 4). Puro, con el reloj inyectado (el llamador pasa ms monotonicos). Coordina el
// hilo inspector-call (ejecuta) con inspector-callwd (vigia): el vigia marca el vencimiento una sola vez y responde
// status 12; el resultado que llega despues se descarta (LateDiscard). Mientras una llamada sigue en curso -aunque ya
// haya vencido- tryBegin devuelve false (status 1 ocupado): no se arranca otra hasta que finish() la cierra.
class CallSlot {
 public:
  bool tryBegin(uint32_t reqId, uint64_t deadlineMs) {
    std::lock_guard<std::mutex> g(mu_);
    if (state_ != Idle) return false;
    state_ = Running;
    reqId_ = reqId;
    deadline_ = deadlineMs;
    return true;
  }

  // Vigia: true (una sola vez) cuando la llamada en curso ya vencio; deja el casillero "vencido" pero ocupado.
  bool expireIfDue(uint64_t nowMs, uint32_t& reqId) {
    std::lock_guard<std::mutex> g(mu_);
    if (state_ != Running || nowMs < deadline_) return false;
    state_ = Expired;
    reqId = reqId_;
    return true;
  }

  enum class Finish : uint8_t { Reply, LateDiscard };
  // Cierra la llamada reqId: Reply si llego a tiempo; LateDiscard si el vigia ya respondio status 12.
  Finish finish(uint32_t reqId) {
    std::lock_guard<std::mutex> g(mu_);
    // reqId ajeno (llamada vencida y ya reemplazada): no responde ni toca el casillero de la otra.
    if (state_ == Idle || reqId != reqId_) return Finish::LateDiscard;
    Finish r = (state_ == Expired) ? Finish::LateDiscard : Finish::Reply;
    state_ = Idle;
    return r;
  }

 private:
  enum State : uint8_t { Idle, Running, Expired };
  std::mutex mu_;
  State state_ = Idle;
  uint32_t reqId_ = 0;
  uint64_t deadline_ = 0;
};

}  // namespace insp
