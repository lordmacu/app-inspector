#include "golang_symtab.h"

#include <algorithm>
#include <cstring>

namespace insp {

namespace {

// Lecturas acotadas al buffer (host little-endian: arm64/x86_64). false si se saldrian.
bool rdU32(const uint8_t* d, size_t n, size_t off, uint32_t& v) {
  if (off + 4 > n) return false;
  std::memcpy(&v, d + off, 4);
  return true;
}
bool rdU64(const uint8_t* d, size_t n, size_t off, uint64_t& v) {
  if (off + 8 > n) return false;
  std::memcpy(&v, d + off, 8);
  return true;
}
bool rdStr(const uint8_t* d, size_t n, size_t off, std::string& s) {
  if (off >= n) return false;
  size_t e = off;
  while (e < n && d[e] != 0) e++;
  if (e >= n) return false;  // sin terminador dentro del buffer: corrupto
  s.assign(reinterpret_cast<const char*>(d + off), e - off);
  return true;
}

enum class Ver { V116, V118 };  // V116: functab de uintptr, _func.entry absoluto (1.16/1.17). V118: functab de u32 + textStart (1.18+).

bool magicVer(uint32_t m, Ver& v) {
  if (m == 0xfffffffaU) { v = Ver::V116; return true; }
  if (m == 0xfffffff0U || m == 0xfffffff1U) { v = Ver::V118; return true; }
  return false;  // 0xfffffffb (<= 1.15) y desconocidos
}

bool validHeader(const uint8_t* d, size_t n, size_t off, Ver& v) {
  uint32_t m;
  if (!rdU32(d, n, off, m) || !magicVer(m, v)) return false;
  if (off + 8 > n) return false;
  if (d[off + 4] != 0 || d[off + 5] != 0) return false;        // pad
  if (d[off + 6] != 1 && d[off + 6] != 2 && d[off + 6] != 4) return false;  // minLC (quantum)
  return d[off + 7] == 8;                                        // ptrSize: solo 64 bits
}

}  // namespace

GoPcln goParsePclntab(const uint8_t* d, size_t n) {
  GoPcln t;
  if (!d) return t;
  Ver ver;
  if (!validHeader(d, n, 0, ver)) return t;

  // Campos de 8 B tras los 8 de cabecera: nfunc, nfiles, [textStart (V118)], funcnameOff, cuOff, filetabOff, pctabOff, pclnOff.
  auto field = [&](int i, uint64_t& v) { return rdU64(d, n, 8 + static_cast<size_t>(i) * 8, v); };
  uint64_t nfunc = 0, nfiles = 0, textStart = 0, funcnameOff = 0, pclnOff = 0;
  int fi = 0;
  if (!field(fi++, nfunc) || !field(fi++, nfiles)) return t;
  (void)nfiles;
  if (ver == Ver::V118 && !field(fi++, textStart)) return t;
  if (!field(fi++, funcnameOff)) return t;
  fi += 3;  // cuOffset, filetabOffset, pctabOffset: no hacen falta para el nombre
  if (!field(fi++, pclnOff)) return t;
  if (nfunc == 0 || nfunc > n / 8) return t;  // cota de cordura

  const size_t stride = (ver == Ver::V118) ? 8 : 16;  // tamano de una entrada del functab
  // Acotar el functab (nfunc entradas + centinela) ANTES de la primera lectura: pclnOff viene del header sin validar y
  // puede ser disparatado (candidato posterior malformado); si no, la 1ª lectura del bucle leeria fuera (el off+4>n de rdU32
  // DA LA VUELTA con un offset enorme). Comparaciones por resta/division, nunca sumando offsets que puedan desbordar.
  if (pclnOff > n) return t;
  if (nfunc + 1 > (n - static_cast<size_t>(pclnOff)) / stride) return t;  // nfunc+1 = entradas + centinela
  std::vector<GoSym> funcs;
  funcs.reserve(static_cast<size_t>(nfunc));
  for (uint64_t i = 0; i < nfunc; i++) {
    size_t e = static_cast<size_t>(pclnOff) + static_cast<size_t>(i) * stride;
    uint64_t entry = 0, funcoff = 0;
    if (ver == Ver::V118) {
      uint32_t eo = 0, fo = 0;
      if (!rdU32(d, n, e, eo) || !rdU32(d, n, e + 4, fo)) return t;
      entry = textStart + eo;
      funcoff = fo;
    } else {
      if (!rdU64(d, n, e, entry) || !rdU64(d, n, e + 8, funcoff)) return t;
    }
    // _func en pclnOff+funcoff (funcoff es relativo a la SUBTABLA de funciones, no al inicio del pclntab; cf. debug/gosym
    // funcData): entry/entryOff (ptrSize en V116, u32 en V118), luego nameOff (int32). Acotar funcoff (de 64 bits en V116,
    // puede venir corrupto) y el ancho completo del campo nameOff al buffer ANTES de formar el offset, para no desbordar.
    if (pclnOff > n || funcoff > n) return t;
    size_t fieldW = (ver == Ver::V118 ? 4u : 8u);
    size_t nameAt = static_cast<size_t>(pclnOff) + static_cast<size_t>(funcoff) + fieldW;
    if (nameAt < static_cast<size_t>(funcoff) || nameAt + 4 > n) return t;  // nameAt < funcoff: desbordamiento
    uint32_t nameOff = 0;
    if (!rdU32(d, n, nameAt, nameOff)) return t;
    std::string name;
    if (!rdStr(d, n, static_cast<size_t>(funcnameOff) + nameOff, name)) return t;
    funcs.push_back({entry, std::move(name)});
  }
  // Centinela (entrada nfunc): fin del .text.
  {
    size_t e = static_cast<size_t>(pclnOff) + static_cast<size_t>(nfunc) * stride;
    if (ver == Ver::V118) {
      uint32_t eo = 0;
      if (rdU32(d, n, e, eo)) t.textEnd = textStart + eo;
    } else {
      uint64_t en = 0;
      if (rdU64(d, n, e, en)) t.textEnd = en;
    }
  }

  std::sort(funcs.begin(), funcs.end(), [](const GoSym& a, const GoSym& b) { return a.entry < b.entry; });
  if (t.textEnd <= funcs.back().entry) t.textEnd = funcs.back().entry + 1;  // centinela ausente/incoherente
  t.funcs = std::move(funcs);
  t.ok = true;
  return t;
}

std::string goFuncAt(const GoPcln& t, uint64_t pc) {
  if (!t.ok || t.funcs.empty() || pc < t.funcs.front().entry || pc >= t.textEnd) return "";
  // mayor entry <= pc
  size_t lo = 0, hi = t.funcs.size();
  while (lo + 1 < hi) {
    size_t mid = (lo + hi) / 2;
    if (t.funcs[mid].entry <= pc) lo = mid;
    else hi = mid;
  }
  return t.funcs[lo].name;
}

size_t goFindPclntab(const uint8_t* d, size_t n) {
  if (!d) return SIZE_MAX;
  for (size_t off = 0; off + 8 <= n; off += 8) {  // el pclntab va alineado a ptrSize
    Ver v;
    if (validHeader(d, n, off, v)) return off;
  }
  return SIZE_MAX;
}

GoPcln goScanPclntab(const uint8_t* d, size_t n, size_t* truncatedAt) {
  GoPcln t;
  if (truncatedAt) *truncatedAt = SIZE_MAX;
  if (!d) return t;
  for (size_t base = 0; base + 8 <= n;) {
    size_t off = goFindPclntab(d + base, n - base);
    if (off == SIZE_MAX) break;
    size_t at = base + off;
    t = goParsePclntab(d + at, n - at);
    if (t.ok) return t;
    if (truncatedAt) *truncatedAt = at;  // cabecera valida que no parseo: posible corte por el final; se queda la ultima
    base = at + 8;  // candidato fallido: reanudar en el siguiente alineado, no abandonar el buffer
  }
  return t;  // !ok
}

}  // namespace insp
