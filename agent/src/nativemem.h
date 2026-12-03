#pragma once
#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

#include "wire.h"

namespace insp {

constexpr uint32_t kNativeReadMax = 64 * 1024;

// Puro: true solo si TODO [addr, addr+len) cae dentro de UNA region de /proc/self/maps con permiso 'r'.
// len 0, desbordamiento de addr+len o rango que cruza dos regiones (aunque sean contiguas) = false.
bool rangeReadable(std::string_view maps, uint64_t addr, uint64_t len);

struct NativeModule {
  std::string name, path;
  uint64_t base, size;
};

// Tramas completas MSG_MODULES / MSG_NATIVE_BYTES. La lista se corta para caber en maxFrame.
void writeModules(WireWriter&, uint32_t reqId, const std::vector<NativeModule>&, size_t maxFrame);
void writeNativeBytes(WireWriter&, uint32_t reqId, uint64_t addr, const uint8_t* p, size_t n);

}  // namespace insp
