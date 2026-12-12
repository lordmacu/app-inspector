#include "park.h"

#include <atomic>
#include <chrono>

namespace insp {

void ParkSlot::enter() {
  std::lock_guard<std::mutex> g(m_);
  in_ = true; exitOrder_ = ParkOrder::None; cmds_.clear(); renew_ = false;
}

bool ParkSlot::parked() const { std::lock_guard<std::mutex> g(m_); return in_; }

bool ParkSlot::post(ParkOrder o, const IvCmd* c) {
  std::lock_guard<std::mutex> g(m_);
  if (!in_ || o == ParkOrder::None || o == ParkOrder::ResumeAll) return false;   // ResumeAll: solo postResumeAll(why)
  if (o == ParkOrder::Hold) { renew_ = true; cv_.notify_all(); return true; }
  if (o == ParkOrder::Inspect || o == ParkOrder::SetLocal || o == ParkOrder::ForceReturn) {
    if (!c || exitOrder_ != ParkOrder::None) return false;   // ya hay orden de salida: el servidor contesta status 7
    cmds_.push_back(*c);
    // ForceReturn se sirve en el hilo en pausa (como SetLocal) y ADEMAS sale del bucle: marca la salida ya, pero el bucle
    // atiende cmds_ antes de mirar exitOrder_, asi que el force-return se ejecuta primero y recien despues se reanuda.
    if (o == ParkOrder::ForceReturn) { exitOrder_ = o; exitReason_ = ResumeReason::Order; }
  } else if (exitOrder_ == ParkOrder::None) {   // la primera orden de salida gana
    exitOrder_ = o;
    exitReason_ = ResumeReason::Order;
  }
  cv_.notify_all();
  return true;
}

bool ParkSlot::postResumeAll(ResumeReason why) {
  std::lock_guard<std::mutex> g(m_);
  if (!in_) return false;
  if (exitOrder_ == ParkOrder::None) { exitOrder_ = ParkOrder::ResumeAll; exitReason_ = why; }
  cv_.notify_all();
  return true;
}

ResumeReason ParkSlot::run(uint32_t timeoutMs, const std::function<void(const IvCmd&)>& serve,
                           const std::function<uint64_t()>& nowMs, const std::function<void()>& every1s,
                           const std::function<void(const IvCmd&)>& reject) {
  std::unique_lock<std::mutex> lk(m_);
  in_ = true;
  uint64_t start = nowMs(), lastTick = start;
  const uint64_t hardStart = start, hardCap = timeoutMs > kHoldCapMs ? timeoutMs : kHoldCapMs;
  ResumeReason why;
  for (;;) {
    uint64_t now = nowMs();
    // El vencimiento se mira antes de atender: un torrente de Inspect no puede alargar la pausa.
    if (renew_) { renew_ = false; start = now; }
    if (exitOrder_ == ParkOrder::None && (now - start >= timeoutMs || now - hardStart >= hardCap)) { why = ResumeReason::Timeout; mode_ = ParkOrder::Continue; break; }
    if (!cmds_.empty()) {   // Inspect/SetLocal primero: siguen en pausa
      IvCmd c = std::move(cmds_.front());
      cmds_.pop_front();
      lk.unlock();
      serve(c);
      lk.lock();
      continue;
    }
    if (exitOrder_ != ParkOrder::None) {
      why = exitReason_;
      mode_ = (exitOrder_ == ParkOrder::StepInto || exitOrder_ == ParkOrder::StepOver || exitOrder_ == ParkOrder::StepOut)
                  ? exitOrder_ : ParkOrder::Continue;
      break;
    }
    if (now - lastTick >= 1000) {
      lastTick += 1000;
      lk.unlock();
      every1s();
      lk.lock();
      continue;
    }
    cv_.wait_for(lk, std::chrono::milliseconds(pollMs_));
  }
  std::deque<IvCmd> dropped;
  dropped.swap(cmds_);   // lo que quedo sin atender (solo si vencio la pausa)
  in_ = false; exitOrder_ = ParkOrder::None;
  if (reject && !dropped.empty()) {
    lk.unlock();
    for (const IvCmd& c : dropped) reject(c);
  }
  return why;
}

ParkOrder ParkSlot::resumeMode() const { std::lock_guard<std::mutex> g(m_); return mode_; }

namespace {
std::atomic<int> gActive{0};
std::atomic<uint32_t> gNextId{1};
}  // namespace

bool parkTryAcquire(uint32_t& parkId) {
  int cur = gActive.load();
  do {
    if (cur >= kMaxParked) return false;
  } while (!gActive.compare_exchange_weak(cur, cur + 1));
  parkId = gNextId.fetch_add(1);
  return true;
}
void parkRelease() { int cur = gActive.load(); while (cur > 0 && !gActive.compare_exchange_weak(cur, cur - 1)) {} }
int parkActive() { return gActive.load(); }
#ifdef INSPECTOR_TESTING
void parkResetForTest() { gActive = 0; gNextId = 1; }
#endif

}  // namespace insp
