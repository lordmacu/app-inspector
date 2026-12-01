#include "budget.h"

namespace insp {

bool RateWindow::take(uint64_t now) {
  uint64_t start = start_.load(std::memory_order_relaxed);
  if (static_cast<int64_t>(now - start) >= 1000000000ll && start_.compare_exchange_strong(start, now)) count_.store(0, std::memory_order_relaxed);
  return count_.fetch_add(1, std::memory_order_relaxed) < limit_;
}

}  // namespace insp
