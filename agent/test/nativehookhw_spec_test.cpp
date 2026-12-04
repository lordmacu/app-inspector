#include <cstring>
#include <string>
#include "doctest.h"
#include "nativehookhw_spec.h"

using namespace insp;

TEST_CASE("diffTids: devuelve solo los nuevos") {
  CHECK(diffTids({1, 2, 3}, {1, 2, 3}).empty());
  CHECK(diffTids({1, 2}, {1, 2, 5, 7}) == std::vector<int>{5, 7});
  CHECK(diffTids({}, {4}) == std::vector<int>{4});
  CHECK(diffTids({1, 2, 3}, {2}).empty());  // los que murieron no cuentan
}

TEST_CASE("sampleRegCount: popcount") {
  CHECK(sampleRegCount(0) == 0);
  CHECK(sampleRegCount(0x1ffffffffULL) == 33);  // bits 0..32
  CHECK(sampleRegCount(0x5) == 2);
}

namespace {
void put(std::vector<uint8_t>& b, const void* p, size_t n) {
  const uint8_t* c = static_cast<const uint8_t*>(p);
  b.insert(b.end(), c, c + n);
}
}  // namespace

TEST_CASE("parseSampleRecord: ip/tid/regs segun mascara") {
  const uint64_t type = kPerfSampleIp | kPerfSampleTid | kPerfSampleRegsUser;
  const uint64_t mask = 0b1011;  // 3 registros
  std::vector<uint8_t> b;
  uint64_t ip = 0x7000001234ULL, abi = 2;
  uint32_t pid = 100, tid = 4242;
  put(b, &ip, 8); put(b, &pid, 4); put(b, &tid, 4); put(b, &abi, 8);
  uint64_t regs[3] = {11, 22, 33};
  put(b, regs, sizeof(regs));
  alignas(8) uint64_t aligned[16];
  std::memcpy(aligned, b.data(), b.size());
  const uint8_t* rec = reinterpret_cast<const uint8_t*>(aligned);
  ParsedSample s{};
  CHECK(parseSampleRecord(rec, b.size(), type, mask, s));
  CHECK(s.ip == ip);
  CHECK(s.tid == 4242);
  REQUIRE(s.regs != nullptr);
  CHECK(s.regs[0] == 11);
  CHECK(s.regs[2] == 33);
  CHECK_FALSE(parseSampleRecord(rec, b.size() - 1, type, mask, s));  // truncado
  CHECK_FALSE(parseSampleRecord(rec, b.size(), type | (1u << 3), mask, s));  // campo no soportado
  // abi == 0: sin registros
  abi = 0;
  std::memcpy(aligned, &ip, 8);
  std::memcpy(reinterpret_cast<uint8_t*>(aligned) + 16, &abi, 8);
  CHECK(parseSampleRecord(rec, 24, type, mask, s));
  CHECK(s.regs == nullptr);
}

TEST_CASE("readRing: 3 registros, uno cruza el final") {
  const uint64_t N = 64;
  uint8_t ring[N];
  std::memset(ring, 0, N);
  // registro = header 8 bytes (type u32, misc u16, size u16) + cuerpo
  auto write = [&](uint64_t pos, uint32_t type, const std::vector<uint8_t>& body) {
    std::vector<uint8_t> r;
    uint16_t misc = 0, size = static_cast<uint16_t>(8 + body.size());
    put(r, &type, 4); put(r, &misc, 2); put(r, &size, 2);
    r.insert(r.end(), body.begin(), body.end());
    for (size_t i = 0; i < r.size(); i++) ring[(pos + i) % N] = r[i];
    return pos + r.size();
  };
  uint64_t tail = 40;  // los registros arrancan cerca del final
  uint64_t p = tail;
  p = write(p, 9, {1, 2, 3, 4, 5, 6, 7, 8});            // 16 bytes: 40..56
  p = write(p, 9, {10, 11, 12, 13, 14, 15, 16, 17});    // 56..72: cruza el final (64)
  p = write(p, 1, {20, 21, 22, 23, 24, 25, 26, 27});    // 72..88
  std::vector<std::pair<uint32_t, std::vector<uint8_t>>> got;
  uint64_t newTail = 0;
  size_t n = readRing(ring, N, tail, p, [&](uint32_t type, const uint8_t* body, size_t len) {
    got.push_back({type, std::vector<uint8_t>(body, body + len)});
  }, &newTail);
  CHECK(n == 3);
  REQUIRE(got.size() == 3);
  CHECK(got[0].second == std::vector<uint8_t>{1, 2, 3, 4, 5, 6, 7, 8});
  CHECK(got[1].second == std::vector<uint8_t>{10, 11, 12, 13, 14, 15, 16, 17});
  CHECK(got[2].first == 1);
  CHECK(got[2].second[7] == 27);
  CHECK(newTail == p);
}

TEST_CASE("parseLostRecord: u64 id, u64 lost; cuerpo corto = 0") {
  uint64_t b[2] = {7, 42};
  CHECK(parseLostRecord(reinterpret_cast<const uint8_t*>(b), 16) == 42);
  CHECK(parseLostRecord(reinterpret_cast<const uint8_t*>(b), 15) == 0);
  CHECK(kPerfRecordLost == 2);
}

TEST_CASE("regIndexInMask: posicion entre los registros pedidos (orden de bit)") {
  uint64_t mask = (1ULL << 0) | (1ULL << 5) | (1ULL << 32);
  CHECK(regIndexInMask(mask, 0) == 0);
  CHECK(regIndexInMask(mask, 5) == 1);
  CHECK(regIndexInMask(mask, 32) == 2);
  CHECK(regIndexInMask(1ULL << 32, 32) == 0);  // watch: solo el pc
}

TEST_CASE("hwRefusalMessage: cada causa dice su remedio") {
  std::string full = hwRefusalMessage(HwRefusal::TableFull, true), cpu = hwRefusalMessage(HwRefusal::CpuWatchpoints, true);
  CHECK(full.find("8 ranuras") != std::string::npos);
  CHECK(full.find("vigilancia --hw o native-hook --hw") != std::string::npos);
  CHECK(full.find("CPU") == std::string::npos);
  CHECK(cpu == "el CPU no tiene más watchpoints libres (~4): quita alguna vigilancia --hw o usa --poll");
  CHECK(std::string(hwRefusalMessage(HwRefusal::TableFull, false)).find("native-hook --hw") != std::string::npos);
  CHECK(std::string(hwRefusalMessage(HwRefusal::CpuBreakpoints, false)).find("breakpoints de ejecución") != std::string::npos);
}
