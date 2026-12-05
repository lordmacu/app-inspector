#include "statewire.h"

namespace insp {

namespace {
struct Rd {
  const uint8_t* p;
  size_t n, off = 0;
  bool u8(uint8_t& v) { if (off + 1 > n) return false; v = p[off++]; return true; }
  bool u16(uint16_t& v) { if (off + 2 > n) return false; v = static_cast<uint16_t>(p[off] | p[off + 1] << 8); off += 2; return true; }
  bool u32(uint32_t& v) {
    if (off + 4 > n) return false;
    v = p[off] | p[off + 1] << 8 | p[off + 2] << 16 | static_cast<uint32_t>(p[off + 3]) << 24;
    off += 4;
    return true;
  }
  bool u64(uint64_t& v) {
    uint32_t lo, hi;
    if (!u32(lo) || !u32(hi)) return false;
    v = lo | static_cast<uint64_t>(hi) << 32;
    return true;
  }
  bool str(std::string& s, size_t max) {
    uint32_t len;
    if (!u32(len) || len > max || len > n - off) return false;
    s.assign(reinterpret_cast<const char*>(p + off), len);
    off += len;
    return true;
  }
};
constexpr size_t kMaxSig = 4096, kMaxField = 256, kMaxModule = 128;

// Nombre no calificado de la JVM (JVMS 4.2.2): no vacio, sin . ; [ / < >. Ademas sin '|' (separador del cfg) ni
// espacios o controles (el cfg va por lineas). $, _, digitos y unicode (bytes >= 0x80) valen; sin <cctype> ni locale.
bool validName(std::string_view n) {
  if (n.empty()) return false;
  for (unsigned char ch : n)
    if (ch <= ' ' || ch == 0x7f || ch == '.' || ch == ';' || ch == '[' || ch == '/' || ch == '<' || ch == '>' || ch == '|') return false;
  return true;
}
// "Lpaquete/Clase;": nombre binario en forma interna, cada tramo entre '/' es un nombre no calificado.
bool validCls(const std::string& c) {
  if (c.size() < 3 || c.size() > kMaxSig || c.front() != 'L' || c.back() != ';') return false;
  std::string_view body(c.data() + 1, c.size() - 2);
  for (size_t a = 0;;) {
    size_t b = body.find('/', a);
    if (!validName(body.substr(a, b == std::string_view::npos ? b : b - a))) return false;
    if (b == std::string_view::npos) return true;
    a = b + 1;
  }
}
bool validField(const std::string& f) { return f == "*" || (f.size() <= kMaxField && validName(f)); }

// Contenido de un STATE_WATCH bien enmarcado: "" si vale; si no, el motivo en espanol (REPLY_STATUS 6, sin cortar).
std::string badField(const StateCmd& c) {
  if (!validCls(c.cls)) return "clase inválida: se espera Lpaquete/Clase; con nombres sin . ; [ < > | ni espacios";
  if (!validField(c.field)) return "campo inválido: vacío, de más de 256 bytes o con . ; [ / < > | o espacios";
  if (c.sig.size() > kMaxSig || c.sig.find('|') != std::string::npos) return "firma inválida";
  if (c.flags > (STATE_FLAG_INITIAL | STATE_FLAG_FULL)) return "opciones de vigilancia desconocidas";
  return "";
}
std::string badNative(const StateCmd& c) {
  if (c.module.size() > kMaxModule) return "nombre de módulo de más de 128 bytes";
  if (c.kind == STATE_KIND_NATIVE_HW) {
    if (c.len != 1 && c.len != 2 && c.len != 4 && c.len != 8) return "un watchpoint de hardware vigila 1, 2, 4 u 8 bytes";
    return c.periodMs == 0 ? "" : "un watchpoint de hardware no lleva periodo";
  }
  if (c.len < 1 || c.len > 4096) return "el sondeo vigila de 1 a 4096 bytes";
  return c.periodMs >= 20 && c.periodMs <= 60000 ? "" : "el periodo del sondeo va de 20 a 60000 ms";
}
}  // namespace

bool parseStateCmd(uint8_t type, const uint8_t* p, size_t n, StateCmd& out) {
  out = StateCmd{};
  out.type = type;
  Rd r{p, n};
  if (!r.u32(out.reqId) || out.reqId == 0) return false;
  if (type == CMD_STATE_UNWATCH) return r.u16(out.watchId) && r.off == n;
  if (type == CMD_STATE_FRAMEWORKS) {
    if (!r.u8(out.on) || r.off != n) return false;
    if (out.on > 1) out.bad = "valor inválido: 0 (apagar) o 1 (encender)";
    return true;
  }
  if (type != CMD_STATE_WATCH || !r.u8(out.kind)) return false;
  // Solo cortan los largos que no cuadran; un contenido fuera de rango queda en `bad` (REPLY_STATUS 6).
  if (out.kind == STATE_KIND_NATIVE_HW || out.kind == STATE_KIND_NATIVE_POLL) {
    if (!r.str(out.module, n) || !r.u64(out.value) || !r.u32(out.len) || !r.u32(out.periodMs) || r.off != n) return false;
    out.bad = badNative(out);
    return true;
  }
  if (out.kind != STATE_KIND_FIELD) { out.known = false; return true; }  // el resto no se lee
  if (!r.str(out.cls, n) || !r.str(out.field, n) || !r.str(out.sig, n) || !r.u8(out.flags) || r.off != n) return false;
  out.bad = badField(out);
  return true;
}

bool parseWatchLine(std::string_view line, StateCmd& out) {
  out = StateCmd{};
  out.type = CMD_STATE_WATCH;
  size_t a = line.find('|'), b = a == std::string_view::npos ? a : line.find('|', a + 1);
  size_t c = b == std::string_view::npos ? b : line.find('|', b + 1);
  if (c == std::string_view::npos) return false;  // 4 columnas; la 4a (vacia o "full") lleva las opciones
  out.cls = std::string(line.substr(0, a));
  out.field = std::string(line.substr(a + 1, b - a - 1));
  out.sig = std::string(line.substr(b + 1, c - b - 1));
  std::string_view opt = line.substr(c + 1);
  if (opt == "full") out.flags |= STATE_FLAG_FULL;
  else if (!opt.empty()) return false;  // opcion desconocida en el cfg
  return badField(out).empty();
}

}  // namespace insp
