#include <cstdio>
#include <cstring>

#include "nativemem.h"
#include "statecore.h"
#include "statenative.h"
#include "wire.h"

namespace insp {

namespace {
std::string hexOf(uint64_t v) {
  char b[24];
  std::snprintf(b, sizeof b, "0x%llx", static_cast<unsigned long long>(v));
  return b;
}
}  // namespace

std::string stateNativeLoc(const std::string& module, uint64_t value) {
  return module.empty() ? hexOf(value) : module + "+" + hexOf(value);
}

std::string stateNativeAddrProblem(std::string_view maps, uint64_t addr, uint32_t len) {
  if (len == 0 || addr % len != 0) return "la dirección " + hexOf(addr) + " no está alineada a " + std::to_string(len) + " bytes";
  if (!rangeReadable(maps, addr, len))
    return "rango no legible: " + hexOf(addr) + " no cae entero en una región mapeada con permiso de lectura";
  return "";
}

std::string stateNativePollProblem(std::string_view maps, uint64_t addr, uint32_t len) {
  if (len == 0 || len > 4096 || !rangeReadable(maps, addr, len))
    return "rango no legible: " + hexOf(addr) + " no cae entero en una región mapeada con permiso de lectura (máx. 4096 bytes)";
  return "";
}

std::string stateNativeWriter(const char* fname, uint64_t fbase, uint64_t pc) {
  if (!fname || !*fname || fbase > pc) return hexOf(pc);
  const char* s = std::strrchr(fname, '/');
  return std::string(s ? s + 1 : fname) + "+" + hexOf(pc - fbase);
}

void stateNativeHookFrame(std::vector<uint8_t>& out, uint64_t ts, uint32_t tid, uint16_t wireId, uint64_t addr,
                          const uint8_t* p, size_t n, std::string_view loc, std::string_view writer, uint8_t phase) {
  WireWriter w(out);
  w.begin(MSG_HOOK);
  w.u64(ts);
  w.u32(tid);
  w.u16(wireId);
  w.u8(phase);
  w.u64(addr);
  w.u8(3);
  if (p) w.valueBytes(p, n, n); else w.valueUnreadable();
  w.valueString(loc, kStateMaxStr);
  w.valueString(writer, kStateMaxStr);
  w.end();
}

}  // namespace insp
