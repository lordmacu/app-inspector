#pragma once
#include <atomic>
#include <cstdint>

namespace insp {

// Tope de eventos por ventana de un segundo (sin JNI, para poder probarlo): take() devuelve true mientras queden
// cupos en la ventana vigente; al pasar 1 s desde su inicio la ventana se reinicia. Sin locks (carreras toleradas: el
// tope es aproximado, nunca deja pasar mas del doble).
class RateWindow {
 public:
  explicit constexpr RateWindow(int perSecond = 100) : limit_(perSecond) {}
  bool take(uint64_t nowNanos);
  int limit() const { return limit_; }
  void setLimit(int perSecond) { limit_ = perSecond; }  // solo antes de publicar el objeto

 private:
  int limit_;
  std::atomic<uint64_t> start_{0};
  std::atomic<int> count_{0};
};

}  // namespace insp
