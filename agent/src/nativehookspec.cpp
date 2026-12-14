#include "nativehookspec.h"

#include <cctype>

#include <algorithm>
#include <cstdio>
#include <cstring>

namespace insp {

namespace {

int hexVal(char c) {
  if (c >= '0' && c <= '9') return c - '0';
  if (c >= 'a' && c <= 'f') return c - 'a' + 10;
  if (c >= 'A' && c <= 'F') return c - 'A' + 10;
  return -1;
}

// Hex de hasta 16 digitos a u64; false si vacio, largo o con un caracter que no es hex.
bool hexU64(std::string_view s, uint64_t& v) {
  if (s.empty() || s.size() > 16) return false;
  v = 0;
  for (char c : s) {
    int d = hexVal(c);
    if (d < 0) return false;
    v = (v << 4) | static_cast<uint64_t>(d);
  }
  return true;
}

std::string_view basename(std::string_view p) {
  size_t slash = p.rfind('/');
  return slash == std::string_view::npos ? p : p.substr(slash + 1);
}

// Campo `path` de una linea de maps (tras los 5 campos: direccion perms offset dev inodo), sin " (deleted)".
std::string_view mapsPath(std::string_view line) {
  size_t i = 0;
  for (int field = 0; field < 5; field++) {
    while (i < line.size() && line[i] != ' ' && line[i] != '\t') i++;
    while (i < line.size() && (line[i] == ' ' || line[i] == '\t')) i++;
  }
  std::string_view p = line.substr(std::min(i, line.size()));
  while (!p.empty() && (p.back() == '\r' || p.back() == ' ')) p.remove_suffix(1);
  constexpr std::string_view kDel = " (deleted)";
  if (p.size() > kDel.size() && p.substr(p.size() - kDel.size()) == kDel) p.remove_suffix(kDel.size());
  return p;
}

// Parsea "lo-hi perms ...": lo, hi, si es ejecutable (perms[2] == 'x') y si es legible (perms[0] == 'r'). false si no cuadra.
bool parseRange(std::string_view l, uint64_t& lo, uint64_t& hi, bool& exec, bool* read = nullptr) {
  size_t dash = l.find('-'), sp = l.find(' ');
  if (dash == std::string_view::npos || sp == std::string_view::npos || dash > sp || sp + 1 >= l.size()) return false;
  if (!hexU64(l.substr(0, dash), lo) || !hexU64(l.substr(dash + 1, sp - dash - 1), hi)) return false;
  std::string_view perms = l.substr(sp + 1);
  exec = perms.size() >= 3 && perms[2] == 'x';
  if (read) *read = !perms.empty() && perms[0] == 'r';
  return true;
}

template <class F>
void forEachLine(std::string_view maps, F&& f) {
  size_t pos = 0;
  while (pos < maps.size()) {
    size_t eol = maps.find('\n', pos);
    if (eol == std::string_view::npos) eol = maps.size();
    f(maps.substr(pos, eol - pos));
    pos = eol + 1;
  }
}

}  // namespace

bool moduleMatches(std::string_view path, std::string_view spec) {
  if (spec.empty()) return false;
  if (spec.find('/') == std::string_view::npos) return basename(path) == spec;  // sin '/': basename exacto
  if (path.size() < spec.size() || path.substr(path.size() - spec.size()) != spec) return false;  // con '/': sufijo del path
  // que empiece en un limite ('/' o '.'): conscrypt/... casa com.android.conscrypt/..., pero no myconscrypt/...
  size_t at = path.size() - spec.size();
  return at == 0 || spec.front() == '/' || path[at - 1] == '/' || path[at - 1] == '.';
}

bool systemModulePath(std::string_view path) {
  for (std::string_view p : {"/system/", "/apex/", "/vendor/", "/product/", "/system_ext/"})
    if (path.substr(0, p.size()) == p) return true;
  return false;
}

bool moduleMatchesPrearm(std::string_view path, std::string_view spec, bool offsetLoc) {
  if (!moduleMatches(path, spec)) return false;
  return !(offsetLoc && spec.find('/') == std::string_view::npos && systemModulePath(path));
}

bool parseHexPattern(std::string_view s, std::vector<uint8_t>& out) {
  out.clear();
  std::string digits;
  for (char c : s) {
    if (c == ' ' || c == '\t') continue;
    if (hexVal(c) < 0) return false;
    digits.push_back(c);
  }
  if (digits.empty() || digits.size() % 2 != 0 || digits.size() / 2 > kNhookMaxPattern) return false;
  for (size_t i = 0; i < digits.size(); i += 2)
    out.push_back(static_cast<uint8_t>((hexVal(digits[i]) << 4) | hexVal(digits[i + 1])));
  return true;
}

bool parseDumpSpec(std::string_view s, std::vector<DumpReg>& out, std::string& err, uint8_t maxReg, uint32_t* maxEvents) {
  out.clear();
  err.clear();
  if (maxEvents) *maxEvents = 0;
  if (s.empty()) {  // sin --dump: todos los registros de argumentos, sin deref
    for (uint8_t r = 0; r <= kNhookMaxReg; r++) out.push_back({r, {}, 0});
    return true;
  }
  bool onlyOpts = true;  // si solo vinieron opciones (max=N) sin registros, se rellena x0..x7 al final
  size_t pos = 0;
  while (pos <= s.size()) {
    size_t comma = s.find(',', pos);
    std::string_view tok = s.substr(pos, (comma == std::string_view::npos ? s.size() : comma) - pos);
    pos = (comma == std::string_view::npos ? s.size() : comma) + 1;
    if (tok.size() > 4 && tok.substr(0, 4) == "max=") {  // opcion: presupuesto/ritmo de ESTE hook (no es un registro)
      uint64_t v = 0;
      for (char c : tok.substr(4)) { if (c < '0' || c > '9') { err = "max= necesita un numero (max=4096)"; return false; } v = v * 10 + (c - '0'); if (v > 0xFFFFFFFFull) v = 0xFFFFFFFFull; }  // nhookLimits acota al cap real
      if (v == 0) { err = "max= necesita un numero > 0"; return false; }
      if (maxEvents) *maxEvents = static_cast<uint32_t>(v);
      if (comma == std::string_view::npos) break;
      continue;
    }
    onlyOpts = false;
    if (tok == "ret") {  // token de captura-en-retorno (solo hw; el gating "pide hw" es del llamador)
      if (maxReg <= kNhookMaxReg) { err = "el token `ret` (captura-en-retorno) solo vale con hw"; return false; }
      out.push_back({kNhookRetReg, {}, 0});
      if (out.size() > 32) { err = "demasiados registros"; return false; }
      if (comma == std::string_view::npos) break;
      continue;
    }
    size_t colon = tok.find(':');
    std::string_view head = tok.substr(0, colon);
    auto nextArrow = [](std::string_view t, size_t from) {  // primera "->" o "=>" desde `from`
      for (size_t i = from; i + 1 < t.size(); i++) if (t[i + 1] == '>' && (t[i] == '-' || t[i] == '=')) return i;
      return std::string_view::npos;
    };
    // "+0xHEX" o "+decimal" -> v (<= INT64_MAX); lo usan el offset base y los saltos
    auto parseOff = [](std::string_view h, uint64_t& v) {
      v = 0;
      bool ok = h.size() >= 2 && h[0] == '+';
      if (ok && h.size() > 3 && h[1] == '0' && (h[2] == 'x' || h[2] == 'X')) ok = hexU64(h.substr(3), v);
      else if (ok && h.size() <= 19) { for (char c : h.substr(1)) { if (c < '0' || c > '9') { ok = false; break; } v = v * 10 + (c - '0'); } }
      else ok = false;
      return ok && v <= INT64_MAX;
    };
    size_t arrow = nextArrow(head, 0);
    std::string_view regS = head.substr(0, arrow);
    uint64_t base = 0;
    size_t plus = regS.find('+');  // REG+OFF: offset base antes de la primera flecha
    if (plus != std::string_view::npos) {
      if (!parseOff(regS.substr(plus), base)) { err = "offset base no numérico (usa x0+0xHEX o x0+decimal)"; return false; }
      if (colon == std::string_view::npos) { err = "el offset base REG+OFF necesita :bytes al final (x0+0xc10->+0:256)"; return false; }
      regS = regS.substr(0, plus);
    }
    const char* rangeMsg = maxReg > kNhookMaxReg ? "registro fuera de rango (x0..x30, sp, pc)" : "registro fuera de rango (x0..x7)";
    uint8_t reg = 0;
    if (maxReg >= 32 && (regS == "sp" || regS == "SP")) reg = 31;
    else if (maxReg >= 32 && (regS == "pc" || regS == "PC")) reg = 32;
    else {
      if (regS.size() < 2 || (regS[0] != 'x' && regS[0] != 'X')) { err = maxReg > kNhookMaxReg ? "registro inválido (usa x0..x30, sp, pc)" : "registro inválido (usa x0..x7)"; return false; }
      regS.remove_prefix(1);
      if (regS.size() > 2) { err = rangeMsg; return false; }
      unsigned v = 0;
      for (char ch : regS) { if (ch < '0' || ch > '9') { err = rangeMsg; return false; } v = v * 10 + (ch - '0'); }
      if (v > maxReg || v > 30) { err = rangeMsg; return false; }
      reg = static_cast<uint8_t>(v);
    }
    std::vector<DumpHop> hops;
    if (arrow != std::string_view::npos) {
      if (colon == std::string_view::npos) { err = "la flecha -> o => necesita :bytes al final (x0+0xc10->+0:256)"; return false; }
      std::string_view rest = head.substr(arrow);
      while (!rest.empty()) {  // rest empieza siempre en "->" o "=>"
        uint8_t w = rest[0] == '=' ? 4 : 8;
        rest.remove_prefix(2);
        size_t nx = nextArrow(rest, 0);
        std::string_view h = rest.substr(0, nx);
        rest = nx == std::string_view::npos ? std::string_view() : rest.substr(nx);
        if (h.empty()) { err = "salto vacío tras la flecha (usa ->+OFFSET)"; return false; }
        if (hops.size() >= 4) { err = "más de 4 saltos encadenados"; return false; }
        uint64_t v = 0;
        if (!parseOff(h, v)) { err = "offset de salto no numérico (usa +0xHEX o +decimal)"; return false; }
        hops.push_back({static_cast<int64_t>(v), w});
      }
    }
    uint16_t bytes = 0;
    if (colon != std::string_view::npos) {
      std::string_view bS = tok.substr(colon + 1);
      if (bS.empty() || bS.size() > 4) { err = "tamaño de deref inválido"; return false; }
      uint32_t b = 0;
      for (char c : bS) { if (c < '0' || c > '9') { err = "tamaño de deref no numérico"; return false; } b = b * 10 + (c - '0'); }
      if (b > kNhookMaxDeref) { err = "deref de más de 8192 bytes"; return false; }
      bytes = static_cast<uint16_t>(b);
    }
    if ((!hops.empty() || plus != std::string_view::npos) && bytes == 0) { err = "con saltos u offset base hace falta :bytes mayor que 0 (x2->+8:16)"; return false; }
    out.push_back({reg, std::move(hops), bytes, static_cast<int64_t>(base)});
    if (out.size() > 32) { err = "demasiados registros"; return false; }
    if (comma == std::string_view::npos) break;
  }
  if (onlyOpts) for (uint8_t r = 0; r <= kNhookMaxReg; r++) out.push_back({r, {}, 0});  // solo `max=N`: registros por defecto
  return true;
}

std::string formatDump(const std::vector<DumpReg>& spec, const std::function<bool(uint8_t, uint64_t&)>& regVal,
                       const std::function<size_t(uint64_t, uint8_t*, size_t)>& readMem) {
  constexpr size_t kMark = 12;  // reserva por deref para su marca de recorte "...+8192]" (+ "=[")
  struct Item { const DumpReg* dr; uint64_t v; std::string head; };
  std::vector<Item> items;
  size_t budget = kDumpCap, nDeref = 0;
  for (const DumpReg& dr : spec) {
    if (dr.reg == kNhookRetReg) continue;  // centinela `ret`: el valor de retorno lo añade el emisor hw, no formatDump
    uint64_t v = 0;
    if (!regVal(dr.reg, v)) continue;
    char h[32];
    std::snprintf(h, sizeof h, "x%u=0x%llx", dr.reg, static_cast<unsigned long long>(v));
    items.push_back({&dr, v, h});
    budget -= std::min(budget, items.back().head.size() + 1);
    if (dr.bytes > 0) nDeref++;
  }
  budget -= std::min(budget, nDeref * kMark);
  static const char* hexd = "0123456789abcdef";
  std::string out;
  for (Item& it : items) {
    if (!out.empty()) out.push_back(' ');
    out += it.head;
    const DumpReg& dr = *it.dr;
    if (dr.bytes == 0) continue;
    uint64_t a = it.v + static_cast<uint64_t>(dr.base);  // REG+OFF: el valor arranca en reg + base
    bool ok = true;
    for (const DumpHop& hp : dr.hops) {  // deref del valor actual (8 o 4 B, cero-extendido) y luego + OFF
      uint64_t p = 0;  // little-endian: los w bajos de p son lo leido
      if (readMem(a, reinterpret_cast<uint8_t*>(&p), hp.w) < hp.w) { ok = false; break; }
      a = p + static_cast<uint64_t>(hp.off);
    }
    // Presupuesto antes de leer: si el deref entero no cabe, solo se leen (y emiten) `keep` bytes y el resto va a la marca.
    size_t want = dr.bytes, avail = budget + kMark, keep = want;
    if (3 + 2 * want > avail) keep = (avail - kMark) / 2;  // avail >= kMark siempre
    // Lectura por trozos de pila (sin buffer grande ni thread_local: el gancho puede correr al morir el hilo).
    uint8_t chunk[256];
    size_t got = 0;
    std::string hex;
    while (ok && got < keep) {
      size_t n = std::min(sizeof chunk, keep - got);
      size_t r = readMem(a + got, chunk, n);
      for (size_t i = 0; i < r; i++) { hex.push_back(hexd[chunk[i] >> 4]); hex.push_back(hexd[chunk[i] & 0xF]); }
      got += r;
      if (r < n) break;  // lectura corta: se emite lo leido
    }
    if (got == 0 && keep > 0) { out += "=[?]"; budget += kMark - std::min<size_t>(kMark, 4); continue; }
    out += "=[";
    out += hex;
    size_t used = 3 + 2 * got;
    if (got == keep && keep < want) {
      std::string m = "...+" + std::to_string(want - keep);
      out += m;
      used += m.size();
    }
    out.push_back(']');
    budget = avail - std::min(avail, used);
  }
  return out;
}

std::string nhookDefName(int id, const std::string& desc, const std::string& dumpSpec) {
  // sin tope propio: parseDumpSpec ya acota el spec (<= 32 registros, ~4 KB) y descOf la desc (< 320); un tope aqui cortaria el
  // nombre y dejaria de ser la misma cadena que devuelve list
  std::string n = "nhook#" + std::to_string(id) + " " + desc;
  if (!dumpSpec.empty()) n += " [" + dumpSpec + "]";
  return n;
}

NhookLoc parseLoc(std::string_view loc) {
  NhookLoc r;
  if (loc.size() >= 3 && loc[0] == '+' && loc[1] == '0' && (loc[2] == 'x' || loc[2] == 'X')) {
    r.kind = NhookLocKind::ModuleOffset;
    r.ok = hexU64(loc.substr(3), r.value);
    if (!r.ok) r.err = "offset inválido";
    return r;
  }
  if (loc.size() >= 2 && loc[0] == '+') {  // "+1234" (hex implícito)
    r.kind = NhookLocKind::ModuleOffset;
    r.ok = hexU64(loc.substr(1), r.value);
    if (!r.ok) r.err = "offset inválido";
    return r;
  }
  if (loc.size() >= 2 && loc[0] == '0' && (loc[1] == 'x' || loc[1] == 'X')) {
    r.kind = NhookLocKind::Absolute;
    r.ok = hexU64(loc.substr(2), r.value);
    if (!r.ok) r.err = "dirección inválida";
    return r;
  }
  auto ident = [](std::string_view n) {  // nombre de simbolo C/C++ (mangled incluido): [A-Za-z_][A-Za-z0-9_.]*
    if (n.empty() || n.size() > 255 || !(std::isalpha(static_cast<unsigned char>(n[0])) || n[0] == '_')) return false;
    for (char c : n)
      if (!(std::isalnum(static_cast<unsigned char>(c)) || c == '_' || c == '.')) return false;
    return true;
  };
  if (loc.substr(0, 4) == "sym:") {
    r.kind = NhookLocKind::Symbol;
    r.symbol = std::string(loc.substr(4));
    r.ok = ident(r.symbol);
    if (!r.ok) r.err = "símbolo inválido";
    return r;
  }
  if (loc.substr(0, 5) == "insn:") {
    r.kind = NhookLocKind::InsnPattern;
    r.symbol = std::string(loc.substr(5));
    r.ok = r.symbol == "sha256";  // unica familia por ahora
    if (!r.ok) r.err = "familia de instrucciones desconocida (usa insn:sha256)";
    return r;
  }
  r.kind = NhookLocKind::Pattern;
  r.ok = parseHexPattern(loc, r.pattern);
  if (r.ok) return r;
  bool allHex = true;
  for (char c : loc) allHex = allHex && (hexVal(c) >= 0 || c == ' ' || c == '\t');
  if (!allHex && ident(loc)) {  // SHA256_Init; uno de solo letras hex (p. ej. "face") va con sym:
    r.kind = NhookLocKind::Symbol;
    r.symbol = std::string(loc);
    r.ok = true;
    return r;
  }
  r.err = "patrón inválido (1..64 bytes hex; un símbolo de solo letras hex va con sym:NOMBRE)";
  return r;
}

std::vector<std::pair<uint64_t, uint64_t>> execRegionsInRanges(std::string_view maps,
                                                               const std::vector<std::pair<uint64_t, uint64_t>>& ranges) {
  std::vector<std::pair<uint64_t, uint64_t>> out;
  forEachLine(maps, [&](std::string_view l) {
    uint64_t lo, hi;
    bool exec;
    if (!parseRange(l, lo, hi, exec) || !exec) return;
    for (auto [rlo, rhi] : ranges) {
      uint64_t a = lo > rlo ? lo : rlo, b = hi < rhi ? hi : rhi;
      if (a < b) out.emplace_back(a, b);
    }
  });
  return out;
}

namespace {
uint32_t wordAt(const uint8_t* b, size_t i) { uint32_t v; std::memcpy(&v, b + i * 4, 4); return v; }  // little-endian (arm64)
// Prologo de funcion: STP x29,x30,[sp,...] (offset/pre/post-index) o SUB sp,sp,#imm (asm sin frame con reserva de pila).
bool isStpFpLr(uint32_t w) {
  if ((w & 0x7FFFu) != 0x7BFDu) return false;  // Rt=29, Rn=31(sp), Rt2=30
  uint32_t top = w & 0xFFC00000u;
  return top == 0xA9000000u || top == 0xA9800000u || top == 0xA8800000u;  // STP 64b: offset / pre-index / post-index
}
bool isSubSpImm(uint32_t w) { return (w & 0xFFC00000u) == 0xD1000000u && (w & 0x3FFu) == 0x3FFu; }  // SUB sp,sp,#imm12
bool isRet(uint32_t w) { return (w & 0xFFFFFC1Fu) == 0xD65F0000u; }  // RET Rn
bool isPacPrologue(uint32_t w) { return w == 0xD503233Fu || w == 0xD503237Fu; }  // PACIASP / PACIBSP (arranque de función con PAC)
bool isIndirectBranchBR(uint32_t w) { return (w & 0xFFFFFC1Fu) == 0xD61F0000u; }  // BR Rn (PLT / veneer / jump-table)
bool isDirectB(uint32_t w) { return (w & 0xFC000000u) == 0x14000000u; }            // B imm26 (salto incondicional)
bool isBti(uint32_t w) { return (w & 0xFFFFFF1Fu) == 0xD503241Fu; }                // BTI {,c,j,jc} (HINT #32/34/36/38)
bool isBtiEntry(uint32_t w) { return isBti(w) && (w & 0x40u); }                    // bti c / bti jc (bit 6 = c): destino de CALL = inicio de función; bti j (jump-table) no
// Desplazamiento (en instrucciones, con signo) de un salto CONDICIONAL: b.cond, cbz/cbnz (imm19) o tbz/tbnz (imm14); 0 si no lo es.
int64_t condBranchOff(uint32_t w) {
  auto sx = [](uint32_t v, int bits) { return static_cast<int64_t>(static_cast<int32_t>(v << (32 - bits)) >> (32 - bits)); };
  if ((w & 0xFF000010u) == 0x54000000u || (w & 0x7E000000u) == 0x34000000u) return sx((w >> 5) & 0x7FFFFu, 19);
  if ((w & 0x7E000000u) == 0x36000000u) return sx((w >> 5) & 0x3FFFu, 14);
  return 0;
}
}  // namespace

bool isSha256Insn(uint32_t w) {
  if ((w & 0xFFE0FC00u) == 0x5E004000u) return true;  // SHA256H  Qd,Qn,Vm.4S
  if ((w & 0xFFE0FC00u) == 0x5E005000u) return true;  // SHA256H2 Qd,Qn,Vm.4S
  if ((w & 0xFFE0FC00u) == 0x5E006000u) return true;  // SHA256SU1 Vd,Vn,Vm.4S
  if ((w & 0xFFFFFC00u) == 0x5E282800u) return true;  // SHA256SU0 Vd,Vn.4S (sin Rm)
  return false;
}

std::vector<size_t> findInsnRoutine(const uint8_t* buf, size_t n, std::string_view family) {
  std::vector<size_t> out;
  if (family != "sha256" || !buf) return out;
  size_t words = n / 4;
  constexpr size_t kWindow = 16, kMinFam = 3, kMaxBack = 128;
  for (size_t i = 0; i < words;) {
    if (!isSha256Insn(wordAt(buf, i))) { i++; continue; }
    size_t end = std::min(words, i + kWindow), cnt = 0, last = i;
    for (size_t j = i; j < end; j++) if (isSha256Insn(wordAt(buf, j))) { cnt++; last = j; }
    if (cnt < kMinFam) { i++; continue; }  // ventana con muy pocas de la familia: no es el bloque
    size_t lo = i > kMaxBack ? i - kMaxBack : 0, entry = lo;  // retroceso al prologo desde la primera de la familia
    for (size_t k = i; k > lo;) {
      uint32_t w = wordAt(buf, --k);
      if (isStpFpLr(w) || isSubSpImm(w)) { entry = k; break; }
      if (isRet(w)) { entry = k + 1; break; }  // asm sin frame: la entrada es tras el RET de la rutina anterior
    }
    if (out.empty() || out.back() != entry * 4) out.push_back(entry * 4);  // dos clusters de una misma rutina → un prólogo
    i = last + 1;  // saltar el cluster para no re-detectar la misma rutina
  }
  return out;
}

bool isReturnInsn(uint32_t w) {
  if ((w & 0xFFFFFC1Fu) == 0xD65F0000u) return true;  // RET Rn (incl. RET x30)
  return w == 0xD65F0BFFu || w == 0xD65F0FFFu;         // RETAA / RETAB (retorno con autenticación de puntero)
}

std::vector<size_t> findReturns(const uint8_t* buf, size_t n, size_t entryOff, size_t cap) {
  std::vector<size_t> out;
  if (!buf || cap == 0 || (entryOff & 3u) || entryOff >= n) return out;
  size_t words = n / 4;
  // shortcut: ventana de 1024 instrucciones (4 KiB) y hasta `cap` RET por función; una función más grande o con más
  // salidas no se cubre entera (engánchala por 0xADDR del RET). Heurística de fin de función: tras ver >=1 RET, el
  // siguiente arranque de función (PACIASP/PACIBSP, STP x29,x30, o SUB sp,sp,#imm) marca la función de al lado y corta.
  constexpr size_t kMaxWords = 1024;
  size_t end = std::min(words, entryOff / 4 + kMaxWords);
  const size_t start = entryOff / 4;
  bool inProlog = true;  // el prólogo PROPIO de la entrada (bti c; paciasp; sub sp; stp x29,x30) no es "la función siguiente"
  // La función llega al menos hasta el destino más lejano de sus saltos condicionales hacia adelante: con shrink-wrapping
  // (`cbz x0, Lfast; stp x29,x30…` o `cbnz x0, Lwork; …; ret; Lwork: stp…`) el `stp` del marco va DESPUÉS del primer salto y
  // no es la función siguiente. Sin esto se cortaba ahí y la función quedaba sin RET (ret-capture no se armaba).
  size_t reach = 0;
  for (size_t i = start; i < end; i++) {
    uint32_t w = wordAt(buf, i);
    // Trampolín/veneer (PLT, thunk, tail-call): `adrp;add;br` / `ldr;br` / `b` en las primeras instrucciones. Un scan lineal
    // recogería los RET de las funciones vecinas (en bionic `recvfrom` es `adrp;add;br x17`) -> vacío; el llamador pide 0xADDR.
    // Un `br` más adentro es un switch jump-table del cuerpo: NO es veneer.
    if (i - start < 4 && isIndirectBranchBR(w)) return {};
    if (i == start && isDirectB(w)) return {};  // B target como PRIMERA instrucción = trampolín directo
    bool isProl = isPacPrologue(w) || isStpFpLr(w) || isSubSpImm(w) || isBti(w);
    if (inProlog && !isProl) inProlog = false;
    // Función siguiente: PACIASP/STP x29,x30/BTI c|jc (bti j es destino de jump-table: NO). SUB sp solo tras un RET (podría ser shrink-wrap).
    // Corta aunque no haya RET (tail-calls): si no, se recogerían los RET de la vecina.
    if (!inProlog && i > reach && (isPacPrologue(w) || isStpFpLr(w) || isBtiEntry(w) || (!out.empty() && isSubSpImm(w)))) break;
    if (int64_t off = condBranchOff(w); off > 0) reach = std::max(reach, i + static_cast<size_t>(off));
    if (isReturnInsn(w)) {
      out.push_back(i * 4);
      if (out.size() >= cap) break;
    }
  }
  return out;
}

std::vector<std::pair<uint64_t, uint64_t>> readRegionsInRanges(std::string_view maps,
                                                               const std::vector<std::pair<uint64_t, uint64_t>>& ranges) {
  std::vector<std::pair<uint64_t, uint64_t>> out;
  forEachLine(maps, [&](std::string_view l) {
    uint64_t lo, hi;
    bool exec, read = false;
    if (!parseRange(l, lo, hi, exec, &read) || !read) return;
    for (auto [rlo, rhi] : ranges) {
      uint64_t a = lo > rlo ? lo : rlo, b = hi < rhi ? hi : rhi;
      if (a < b) out.emplace_back(a, b);
    }
  });
  return out;
}

std::vector<std::pair<uint64_t, uint64_t>> goScanReads(std::vector<std::pair<uint64_t, uint64_t>> regions, uint64_t cap) {
  if (cap == 0) return {};  // sin tope no se puede trocear: evitar lecturas de longitud 0 que no avanzan (bucle infinito)
  std::sort(regions.begin(), regions.end());
  std::vector<std::pair<uint64_t, uint64_t>> out;
  for (size_t i = 0; i < regions.size();) {
    uint64_t lo = regions[i].first, end = regions[i].second;
    size_t j = i + 1;
    for (; j < regions.size() && regions[j].first == end; j++) end = regions[j].second;  // tramo contiguo (sin hueco)
    // UNA lectura por tramo (no una por VMA: eso reescaneaba el sufijo entero por cada VMA -> cuadratico). Solo se trocea si
    // el tramo pasa del tope; el .gopclntab cabe de sobra bajo 64 MiB. shortcut: troceo sin solape, un corte en la frontera
    // del tope partiria una tabla enorme; subir `cap` si alguna vez excede el tope.
    for (uint64_t pos = lo; pos < end;) {
      uint64_t len = end - pos > cap ? cap : end - pos;
      out.emplace_back(pos, len);
      pos += len;
    }
    i = j;
  }
  return out;
}

std::vector<size_t> findPattern(const uint8_t* buf, size_t n, const uint8_t* pat, size_t plen) {
  std::vector<size_t> out;
  if (plen == 0 || n < plen) return out;
  for (size_t i = 0; i + plen <= n; i++)
    if (std::memcmp(buf + i, pat, plen) == 0) out.push_back(i);
  return out;
}

std::string nhookAddrProblem(std::string_view maps, uint64_t addr, bool hw, uint64_t align) {
  char hex[20];
  std::snprintf(hex, sizeof hex, "0x%llx", static_cast<unsigned long long>(addr));
  if (align > 1 && addr % align != 0)
    return std::string("la dirección ") + hex + " no está alineada a " + std::to_string(align) +
           " bytes: cae a mitad de una instrucción y engancharla rompería la app";
  if (!rangeExecutable(maps, addr, hw ? align : kNhookPatchBytes))
    return std::string("la dirección ") + hex + (hw ? " no cae en una región ejecutable"
                                                    : " no tiene 16 bytes ejecutables seguidos (los que se reescriben)");
  return "";
}

bool rangeExecutable(std::string_view maps, uint64_t addr, uint64_t len) {
  if (len == 0 || addr + len < addr) return false;
  uint64_t end = addr + len;
  bool found = false;
  forEachLine(maps, [&](std::string_view l) {
    if (found) return;
    uint64_t lo, hi;
    bool exec;
    if (!parseRange(l, lo, hi, exec)) return;
    if (addr >= lo && end <= hi) found = exec;  // una sola region contiene todo el rango
  });
  return found;
}

}  // namespace insp
