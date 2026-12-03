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
  if (sampleType != (kPerfSampleIp | kPerfSampleTid | kPerfSampleRegsUser)) return false;
  if (recSize < 24) return false;
  uint32_t tid;
  std::memcpy(&out.ip, rec, 8);
  std::memcpy(&tid, rec + 12, 4);  // rec+8 = pid
  out.tid = tid;
  uint64_t abi;
  std::memcpy(&abi, rec + 16, 8);
  out.regs = nullptr;
  if (abi == 0) return true;
  if (recSize - 24 < sampleRegCount(regMask) * 8) return false;
  out.regs = reinterpret_cast<const uint64_t*>(rec + 24);
  return true;
}

}  // namespace insp
