#include "ivstate.h"

namespace insp {

namespace {
IvPart gParts[static_cast<size_t>(IvPartKind::Count)];
size_t countOf(IvPartKind k) {
  const IvPart& p = gParts[static_cast<size_t>(k)];
  return p.count ? p.count() : 0;
}
}  // namespace

void ivRegisterPart(IvPartKind kind, IvPart part) { gParts[static_cast<size_t>(kind)] = part; }

void ivClearAll(jvmtiEnv* ti, uint8_t reason) {
  for (const IvPart& p : gParts) {  // el orden del enum: Parked (reanudar) va ultimo
    if (!p.clear) continue;
    try { p.clear(ti, reason); } catch (...) {}
  }
}

IvSnapshot ivSnapshot() {
  return IvSnapshot{countOf(IvPartKind::Rules), countOf(IvPartKind::Breakpoints), countOf(IvPartKind::NetRules),
                    countOf(IvPartKind::Parked), countOf(IvPartKind::Alpn) > 0};
}

#ifdef INSPECTOR_TESTING
void ivResetPartsForTest() {
  for (IvPart& p : gParts) p = IvPart{};
}
#endif

}  // namespace insp
