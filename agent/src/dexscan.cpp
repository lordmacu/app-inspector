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

namespace {

uint32_t unitAt(const uint8_t* code, size_t i) { return code[2 * i] | static_cast<uint32_t>(code[2 * i + 1]) << 8; }

// Largo (en unidades) de la instruccion o payload en pc; 0 si se sale del codigo o esta mal formado.
size_t lengthAt(const uint8_t* code, size_t units, size_t pc) {
  uint32_t u = unitAt(code, pc);
  uint64_t len;
  if (u == 0x0100) {  // packed-switch-payload: ident, size, first_key(2), targets(size*2)
    if (pc + 2 > units) return 0;
    len = 4 + static_cast<uint64_t>(unitAt(code, pc + 1)) * 2;
  } else if (u == 0x0200) {  // sparse-switch-payload: ident, size, keys(size*2), targets(size*2)
    if (pc + 2 > units) return 0;
    len = 2 + static_cast<uint64_t>(unitAt(code, pc + 1)) * 4;
  } else if (u == 0x0300) {  // fill-array-data-payload: ident, width, size(u32), datos
    if (pc + 4 > units) return 0;
    uint64_t width = unitAt(code, pc + 1);
    uint64_t size = unitAt(code, pc + 2) | static_cast<uint64_t>(unitAt(code, pc + 3)) << 16;
    len = 4 + (width * size + 1) / 2;
  } else {
    len = opLen(static_cast<uint8_t>(u));
  }
  // Comparar en 64 bits antes de pasar a size_t (en ABIs de 32 bits un payload mal formado se truncaria).
  if (len == 0 || len > static_cast<uint64_t>(units - pc)) return 0;
  return static_cast<size_t>(len);
}

int32_t s32(uint32_t lo, uint32_t hi) { return static_cast<int32_t>(lo | hi << 16); }

}  // namespace

std::vector<ReturnSite> findReturns(const uint8_t* code, size_t bytes) {
  std::vector<ReturnSite> out;
  if (!code) return out;
  const size_t units = bytes / 2;
  for (size_t pc = 0; pc < units;) {
    uint32_t u = unitAt(code, pc);
    uint8_t op = static_cast<uint8_t>(u);
    bool payload = u == 0x0100 || u == 0x0200 || u == 0x0300;
    if (!payload) {
      char kind = 0;
      if (op == 0x0e || op == 0x73) kind = 'V';
      else if (op == 0x0f) kind = 'I';
      else if (op == 0x10) kind = 'J';
      else if (op == 0x11) kind = 'L';
      if (kind) out.push_back({static_cast<int64_t>(pc), static_cast<uint16_t>(kind == 'V' ? 0 : u >> 8), kind});
    }
    size_t len = lengthAt(code, units, pc);
    if (len == 0) break;
    pc += len;
  }
  return out;
}

bool isBranchTarget(const uint8_t* code, size_t bytes, int64_t location) {
  if (!code) return false;
  const size_t units = bytes / 2;
  for (size_t pc = 0; pc < units;) {
    uint32_t u = unitAt(code, pc);
    uint8_t op = static_cast<uint8_t>(u);
    size_t len = lengthAt(code, units, pc);
    if (len == 0) break;
    bool payload = u == 0x0100 || u == 0x0200 || u == 0x0300;
    int64_t base = static_cast<int64_t>(pc);
    if (!payload) {
      if (op == 0x28 && base + static_cast<int8_t>(u >> 8) == location) return true;                       // goto
      if (op == 0x29 && base + static_cast<int16_t>(unitAt(code, pc + 1)) == location) return true;          // goto/16
      if (op == 0x2a && base + s32(unitAt(code, pc + 1), unitAt(code, pc + 2)) == location) return true;     // goto/32
      if (op >= 0x32 && op <= 0x3d && base + static_cast<int16_t>(unitAt(code, pc + 1)) == location) return true;  // if-*
      if (op == 0x2b || op == 0x2c) {  // packed/sparse-switch: destinos relativos a la instruccion switch
        int64_t p = base + s32(unitAt(code, pc + 1), unitAt(code, pc + 2));
        if (p < 0 || static_cast<uint64_t>(p) + 2 > units) { pc += len; continue; }
        size_t pp = static_cast<size_t>(p);
        uint32_t ident = unitAt(code, pp), n = unitAt(code, pp + 1);
        size_t first = 0;
        if (op == 0x2b && ident == 0x0100) first = pp + 4;
        else if (op == 0x2c && ident == 0x0200) first = pp + 2 + static_cast<size_t>(n) * 2;
        if (first && first + static_cast<size_t>(n) * 2 <= units) {
          for (uint32_t i = 0; i < n; i++)
            if (base + s32(unitAt(code, first + 2 * i), unitAt(code, first + 2 * i + 1)) == location) return true;
        }
      }
    }
    pc += len;
  }
  return false;
}

}  // namespace insp
