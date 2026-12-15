#include "dalvikdis.h"

#include <cstdio>

namespace insp {

namespace {

// Largo en unidades por opcode: misma tabla que dexscan.cpp (alli es privada; duplicada para no tocarla).
uint8_t opLen(uint8_t op) {
  if (op <= 0x01) return 1;
  if (op == 0x02 || op == 0x05 || op == 0x08) return 2;
  if (op == 0x03 || op == 0x06 || op == 0x09) return 3;
  if (op <= 0x12) return 1;
  switch (op) {
    case 0x13: case 0x15: case 0x16: case 0x19: case 0x1a: case 0x1c: case 0x1f: case 0x20: case 0x22: case 0x23: return 2;
    case 0x14: case 0x17: case 0x1b: case 0x24: case 0x25: case 0x26: case 0x2a: case 0x2b: case 0x2c: return 3;
    case 0x18: return 5;
    case 0x1d: case 0x1e: case 0x21: case 0x27: case 0x28: return 1;
    case 0x29: return 2;
    default: break;
  }
  if (op <= 0x3d) return 2;
  if (op <= 0x43) return 1;
  if (op <= 0x6d) return 2;
  if (op <= 0x72) return 3;
  if (op == 0x73) return 1;
  if (op <= 0x78) return 3;
  if (op <= 0x7a) return 1;
  if (op <= 0x8f) return 1;
  if (op <= 0xaf) return 2;
  if (op <= 0xcf) return 1;
  if (op <= 0xe2) return 2;
  if (op <= 0xe8) return 2;
  if (op <= 0xea) return 3;
  if (op <= 0xf2) return 2;
  if (op <= 0xf9) return 1;
  if (op <= 0xfb) return 4;
  if (op <= 0xfd) return 3;
  return 2;
}

uint32_t unitAt(const uint8_t* c, size_t i) { return c[2 * i] | static_cast<uint32_t>(c[2 * i + 1]) << 8; }

size_t lengthAt(const uint8_t* c, size_t units, size_t pc) {
  uint32_t u = unitAt(c, pc);
  uint64_t len;
  if (u == 0x0100) { if (pc + 2 > units) return 0; len = 4 + static_cast<uint64_t>(unitAt(c, pc + 1)) * 2; }
  else if (u == 0x0200) { if (pc + 2 > units) return 0; len = 2 + static_cast<uint64_t>(unitAt(c, pc + 1)) * 4; }
  else if (u == 0x0300) {
    if (pc + 4 > units) return 0;
    uint64_t width = unitAt(c, pc + 1), size = unitAt(c, pc + 2) | static_cast<uint64_t>(unitAt(c, pc + 3)) << 16;
    len = 4 + (width * size + 1) / 2;
  } else len = opLen(static_cast<uint8_t>(u));
  if (len == 0 || len > static_cast<uint64_t>(units - pc)) return 0;
  return static_cast<size_t>(len);
}

const char* const kLow[0x90] = {
  "nop", "move", "move/from16", "move/16", "move-wide", "move-wide/from16", "move-wide/16", "move-object", "move-object/from16", "move-object/16",
  "move-result", "move-result-wide", "move-result-object", "move-exception", "return-void", "return", "return-wide", "return-object",
  "const/4", "const/16", "const", "const/high16", "const-wide/16", "const-wide/32", "const-wide", "const-wide/high16",
  "const-string", "const-string/jumbo", "const-class", "monitor-enter", "monitor-exit", "check-cast", "instance-of", "array-length",
  "new-instance", "new-array", "filled-new-array", "filled-new-array/range", "fill-array-data", "throw", "goto", "goto/16", "goto/32",
  "packed-switch", "sparse-switch", "cmpl-float", "cmpg-float", "cmpl-double", "cmpg-double", "cmp-long",
  "if-eq", "if-ne", "if-lt", "if-ge", "if-gt", "if-le", "if-eqz", "if-nez", "if-ltz", "if-gez", "if-gtz", "if-lez",
  "??", "??", "??", "??", "??", "??",
  "aget", "aget-wide", "aget-object", "aget-boolean", "aget-byte", "aget-char", "aget-short",
  "aput", "aput-wide", "aput-object", "aput-boolean", "aput-byte", "aput-char", "aput-short",
  "iget", "iget-wide", "iget-object", "iget-boolean", "iget-byte", "iget-char", "iget-short",
  "iput", "iput-wide", "iput-object", "iput-boolean", "iput-byte", "iput-char", "iput-short",
  "sget", "sget-wide", "sget-object", "sget-boolean", "sget-byte", "sget-char", "sget-short",
  "sput", "sput-wide", "sput-object", "sput-boolean", "sput-byte", "sput-char", "sput-short",
  "invoke-virtual", "invoke-super", "invoke-direct", "invoke-static", "invoke-interface", "return-void-no-barrier",
  "invoke-virtual/range", "invoke-super/range", "invoke-direct/range", "invoke-static/range", "invoke-interface/range", "??", "??",
  "neg-int", "not-int", "neg-long", "not-long", "neg-float", "neg-double", "int-to-long", "int-to-float", "int-to-double",
  "long-to-int", "long-to-float", "long-to-double", "float-to-int", "float-to-long", "float-to-double", "double-to-int",
  "double-to-long", "double-to-float", "int-to-byte", "int-to-char", "int-to-short"};
// 0x90..0xaf; 0xb0..0xcf = los mismos con "/2addr"
const char* const kArith[0x20] = {
  "add-int", "sub-int", "mul-int", "div-int", "rem-int", "and-int", "or-int", "xor-int", "shl-int", "shr-int", "ushr-int",
  "add-long", "sub-long", "mul-long", "div-long", "rem-long", "and-long", "or-long", "xor-long", "shl-long", "shr-long", "ushr-long",
  "add-float", "sub-float", "mul-float", "div-float", "rem-float", "add-double", "sub-double", "mul-double", "div-double", "rem-double"};
const char* const kHigh[0x13] = {  // 0xd0..0xe2
  "add-int/lit16", "rsub-int", "mul-int/lit16", "div-int/lit16", "rem-int/lit16", "and-int/lit16", "or-int/lit16", "xor-int/lit16",
  "add-int/lit8", "rsub-int/lit8", "mul-int/lit8", "div-int/lit8", "rem-int/lit8", "and-int/lit8", "or-int/lit8", "xor-int/lit8",
  "shl-int/lit8", "shr-int/lit8", "ushr-int/lit8"};

std::string mnemonic(uint8_t op) {
  if (op < 0x90) return kLow[op];
  if (op < 0xb0) return kArith[op - 0x90];
  if (op < 0xd0) return std::string(kArith[op - 0xb0]) + "/2addr";
  if (op <= 0xe2) return kHigh[op - 0xd0];
  switch (op) {
    case 0xfa: return "invoke-polymorphic";
    case 0xfb: return "invoke-polymorphic/range";
    case 0xfc: return "invoke-custom";
    case 0xfd: return "invoke-custom/range";
    case 0xfe: return "const-method-handle";
    case 0xff: return "const-method-type";
    default: return "??";
  }
}

}  // namespace

std::string disasmDalvik(const uint8_t* code, size_t nBytes, size_t maxOut) {
  std::string out;
  if (!code) return out;
  const size_t units = nBytes / 2;
  for (size_t pc = 0; pc < units;) {
    if (out.size() >= maxOut) { out += "    ; ... truncado\n"; break; }
    uint32_t u = unitAt(code, pc);
    size_t len = lengthAt(code, units, pc);
    const char* pay = u == 0x0100 ? "packed-switch-payload" : u == 0x0200 ? "sparse-switch-payload" : u == 0x0300 ? "fill-array-data-payload" : nullptr;
    std::string mn = pay ? pay : mnemonic(static_cast<uint8_t>(u));
    char head[48];
    snprintf(head, sizeof head, "    %04zx: %-22s ", pc, mn.c_str());
    out += head;
    size_t show = len ? len : units - pc;  // mal formado: el resto en crudo y se corta
    if (pay && show > 8) show = 8;
    for (size_t i = 0; i < show; i++) {
      char b[8];
      snprintf(b, sizeof b, i ? " %02x%02x" : "%02x%02x", code[2 * (pc + i)], code[2 * (pc + i) + 1]);
      out += b;
    }
    if (pay && len > 8) out += " ...";
    if (!len) { out += "  ; instruccion mal formada: fin\n"; break; }
    out += '\n';
    pc += len;
  }
  return out;
}

}  // namespace insp
