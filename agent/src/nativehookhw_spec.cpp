#include "nativehookhw_spec.h"

#include <algorithm>

namespace insp {

std::vector<int> diffTids(const std::vector<int>& known, const std::vector<int>& current) {
  std::vector<int> out;
  for (int t : current)
    if (std::find(known.begin(), known.end(), t) == known.end()) out.push_back(t);
  return out;
}

size_t sampleRegCount(uint64_t m) {
  size_t n = 0;
  for (; m; m &= m - 1) n++;
  return n;
}

bool parseSampleRecord(const uint8_t* rec, size_t recSize, uint64_t sampleType, uint64_t regMask, ParsedSample& out) {
  if (sampleType != (kPerfSampleIp | kPerfSampleTid | kPerfSampleTime | kPerfSampleRegsUser)) return false;
  if (recSize < 32) return false;
  uint32_t tid;
  std::memcpy(&out.ip, rec, 8);
  std::memcpy(&tid, rec + 12, 4);  // rec+8 = pid
  out.tid = tid;
  std::memcpy(&out.time, rec + 16, 8);
  uint64_t abi;
  std::memcpy(&abi, rec + 24, 8);
  out.regs = nullptr;
  if (abi == 0) return true;
  if (recSize - 32 < sampleRegCount(regMask) * 8) return false;
  out.regs = reinterpret_cast<const uint64_t*>(rec + 32);
  return true;
}

uint64_t parseLostRecord(const uint8_t* body, size_t n) {
  if (n < 16) return 0;
  uint64_t lost;
  std::memcpy(&lost, body + 8, 8);
  return lost;
}

size_t regIndexInMask(uint64_t mask, unsigned reg) { return sampleRegCount(mask & ((1ULL << reg) - 1)); }

const char* hwRefusalMessage(HwRefusal why, bool watch) {
  switch (why) {
    case HwRefusal::TableFull:
      return watch ? "las 8 ranuras de hardware del agente están ocupadas: quita alguna vigilancia --hw o native-hook --hw"
                   : "las 8 ranuras de hardware del agente están ocupadas: quita algún native-hook --hw o vigilancia --hw";
    case HwRefusal::CpuWatchpoints:
      return "el CPU no tiene más watchpoints libres (~4): quita alguna vigilancia --hw o usa --poll";
    case HwRefusal::CpuBreakpoints:
      return "el CPU no tiene más breakpoints de ejecución libres (~6): quita algún native-hook --hw";
  }
  return "";
}

}  // namespace insp
