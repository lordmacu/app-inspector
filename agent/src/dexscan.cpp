#include "dexscan.h"

namespace insp {

namespace {

// Largo en unidades de codigo de cada opcode (formato dex). Incluye los opcodes "quick" de ART 7-11 (0xe3-0xf2) y
// 0x73 return-void-no-barrier, que pueden aparecer en dex quickened de esas versiones.
uint8_t opLen(uint8_t op) {
  if (op <= 0x01) return 1;                    // nop, move
  if (op == 0x02 || op == 0x05 || op == 0x08) return 2;  // move*/from16 (22x)
  if (op == 0x03 || op == 0x06 || op == 0x09) return 3;  // move*/16 (32x)
  if (op <= 0x12) return 1;                    // move-wide/object, move-result*, return*, const/4
  switch (op) {
    case 0x13: case 0x15: case 0x16: case 0x19: case 0x1a: case 0x1c: case 0x1f: case 0x20: case 0x22: case 0x23:
      return 2;
    case 0x14: case 0x17: case 0x1b: case 0x24: case 0x25: case 0x26: case 0x2a: case 0x2b: case 0x2c:
      return 3;
    case 0x18: return 5;                       // const-wide (51l)
    case 0x1d: case 0x1e: case 0x21: case 0x27: case 0x28: return 1;
    case 0x29: return 2;                       // goto/16
    default: break;
  }
  if (op <= 0x3d) return 2;                    // cmp*, if-*
  if (op <= 0x43) return 1;                    // sin uso
  if (op <= 0x6d) return 2;                    // aget/aput, iget/iput, sget/sput
  if (op <= 0x72) return 3;                    // invoke-*
  if (op == 0x73) return 1;                    // return-void-no-barrier (o sin uso)
  if (op <= 0x78) return 3;                    // invoke-*/range
  if (op <= 0x7a) return 1;                    // sin uso
  if (op <= 0x8f) return 1;                    // unop (12x)
  if (op <= 0xaf) return 2;                    // binop (23x)
  if (op <= 0xcf) return 1;                    // binop/2addr (12x)
  if (op <= 0xe2) return 2;                    // binop/lit16, binop/lit8
  if (op <= 0xe8) return 2;                    // iget/iput-quick (22c)
  if (op <= 0xea) return 3;                    // invoke-virtual-quick(/range)
  if (op <= 0xf2) return 2;                    // iput/iget-*-quick
  if (op <= 0xf9) return 1;                    // sin uso
  if (op <= 0xfb) return 4;                    // invoke-polymorphic(/range)
  if (op <= 0xfd) return 3;                    // invoke-custom(/range)
  return 2;                                    // const-method-handle, const-method-type
}

}  // namespace

std::vector<ReturnSite> findReturns(const uint8_t* code, size_t bytes) {
  std::vector<ReturnSite> out;
  if (!code) return out;
  const size_t units = bytes / 2;
  auto at = [&](size_t i) -> uint32_t { return code[2 * i] | static_cast<uint32_t>(code[2 * i + 1]) << 8; };
  for (size_t pc = 0; pc < units;) {
    uint32_t u = at(pc);
    uint8_t op = static_cast<uint8_t>(u);
    size_t len;
    if (u == 0x0100) {  // packed-switch-payload: ident, size, first_key(2), targets(size*2)
      if (pc + 2 > units) break;
      len = 4 + static_cast<size_t>(at(pc + 1)) * 2;
    } else if (u == 0x0200) {  // sparse-switch-payload: ident, size, keys(size*2), targets(size*2)
      if (pc + 2 > units) break;
      len = 2 + static_cast<size_t>(at(pc + 1)) * 4;
    } else if (u == 0x0300) {  // fill-array-data-payload: ident, width, size(u32), datos
      if (pc + 4 > units) break;
      uint64_t width = at(pc + 1);
      uint64_t size = at(pc + 2) | static_cast<uint64_t>(at(pc + 3)) << 16;
      len = static_cast<size_t>(4 + (width * size + 1) / 2);
    } else {
      len = opLen(op);
      char kind = 0;
      if (op == 0x0e || op == 0x73) kind = 'V';
      else if (op == 0x0f) kind = 'I';
      else if (op == 0x10) kind = 'J';
      else if (op == 0x11) kind = 'L';
      if (kind) out.push_back({static_cast<int64_t>(pc), static_cast<uint16_t>(kind == 'V' ? 0 : u >> 8), kind});
    }
    if (len == 0 || pc + len > units) break;
    pc += len;
  }
  return out;
}

}  // namespace insp
