#include "ivcond.h"

namespace insp {
namespace {

std::string_view trim(std::string_view s) {
  while (!s.empty() && (s.front() == ' ' || s.front() == '\t')) s.remove_prefix(1);
  while (!s.empty() && (s.back() == ' ' || s.back() == '\t')) s.remove_suffix(1);
  return s;
}
bool isDigit(char c) { return c >= '0' && c <= '9'; }
bool isIdent(std::string_view s) {
  if (s.empty() || isDigit(s[0])) return false;
  for (char c : s) if (!(c == '_' || c == '$' || isDigit(c) || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'))) return false;
  return true;
}
// Descriptor JNI de un campo: [*(primitivo | Lnombre;).
bool validType(std::string_view t, bool* isObject) {
  size_t i = 0;
  while (i < t.size() && t[i] == '[') i++;
  if (i > 255 || i >= t.size()) return false;
  bool arr = i > 0;
  if (t[i] == 'L') {
    size_t semi = t.find(';', i);
    if (semi != t.size() - 1 || semi == i + 1) return false;
    for (size_t k = i + 1; k < semi; k++) if (t[k] == '.' || t[k] == '[' || t[k] == ';') return false;
    *isObject = true;
    return true;
  }
  if (i + 1 != t.size() || std::string_view("ZBCSIJFD").find(t[i]) == std::string_view::npos) return false;
  *isObject = arr;
  return true;
}

bool parseOrigin(std::string_view o, CondOrigin& out, std::string& err) {
  std::vector<std::string_view> seg;
  for (size_t from = 0;;) {
    size_t dot = o.find('.', from);
    seg.push_back(o.substr(from, dot == std::string_view::npos ? std::string_view::npos : dot - from));
    if (dot == std::string_view::npos) break;
    from = dot + 1;
  }
  std::string_view head = seg[0];
  if (head == "this") out.isThis = true;
  else if (head.size() >= 4 && head.substr(0, 3) == "arg") {
    std::string_view n = head.substr(3);
    if (n.size() > 3) { err = "argumento inválido"; return false; }
    int v = 0;
    for (char c : n) { if (!isDigit(c)) { err = "argumento inválido"; return false; } v = v * 10 + (c - '0'); }
    if (v > 254) { err = "argumento inválido"; return false; }
    out.argIndex = v;
  } else { err = "origen inválido (argN o this.campo:tipo)"; return false; }
  size_t hops = seg.size() - 1;
  if (hops > 3 || (out.isThis && hops == 0)) { err = "ruta de campos inválida (1 a 3 saltos)"; return false; }
  for (size_t k = 1; k < seg.size(); k++) {
    size_t colon = seg[k].find(':');
    if (colon == std::string_view::npos) { err = "falta :tipo en el campo"; return false; }
    std::string_view name = seg[k].substr(0, colon), type = seg[k].substr(colon + 1);
    bool obj = false;
    if (!isIdent(name) || !validType(type, &obj)) { err = "campo o tipo inválido"; return false; }
    if (k + 1 < seg.size() && type[0] != 'L') { err = "un salto intermedio debe ser un objeto"; return false; }
    out.path.push_back({std::string(name), std::string(type)});
  }
  return true;
}

bool parseLiteral(std::string_view l, IValue& out, std::string& err) {
  if (l == "null") { out.kind = IV_NULL; return true; }
  if (l == "true" || l == "false") { out.kind = IV_BOOL; out.i = l == "true"; return true; }
  if (l.size() >= 2 && l.front() == '"') {
    if (l.back() != '"') { err = "texto sin cerrar"; return false; }
    std::string s;
    for (size_t k = 1; k + 1 < l.size(); k++) {
      char c = l[k];
      if (c == '"') { err = "comilla sin escapar"; return false; }
      if (c == '\\') {
        if (k + 2 >= l.size()) { err = "escape incompleto"; return false; }   // la barra no puede ser lo ultimo del texto
        char e = l[++k];
        if (e == '"' || e == '\\') s += e;
        else if (e == 'n') s += '\n';
        else if (e == 't') s += '\t';
        else { err = "escape no soportado"; return false; }
      } else s += c;
    }
    out.kind = IV_STRING; out.s = std::move(s);
    return true;
  }
  size_t k = (!l.empty() && l[0] == '-') ? 1 : 0;
  if (k >= l.size() || l.size() - k > 19) { err = "literal inválido"; return false; }
  uint64_t mag = 0;
  for (size_t j = k; j < l.size(); j++) {
    if (!isDigit(l[j])) { err = "literal inválido"; return false; }
    uint64_t d = (uint64_t)(l[j] - '0');
    if (mag > (UINT64_MAX - d) / 10) { err = "número fuera de rango"; return false; }
    mag = mag * 10 + d;
  }
  bool neg = k == 1;
  if (mag > (neg ? (uint64_t)INT64_MAX + 1 : (uint64_t)INT64_MAX)) { err = "número fuera de rango"; return false; }
  int64_t v = neg ? (int64_t)(0 - mag) : (int64_t)mag;
  out.i = v;
  out.kind = (v >= INT32_MIN && v <= INT32_MAX) ? IV_INT : IV_LONG;
  return true;
}

}  // namespace

bool parseCond(std::string_view text, Cond& out, std::string& err) {
  Cond c;
  text = trim(text);
  if (!text.empty()) {
    size_t op = text.find_first_of("=!");
    if (op == std::string_view::npos || op + 1 >= text.size() || text[op + 1] != '=') { err = "falta == o !="; return false; }
    c.neq = text[op] == '!';
    std::string_view origin = trim(text.substr(0, op)), lit = trim(text.substr(op + 2));
    if (origin.empty()) { err = "falta el origen"; return false; }
    if (lit.empty()) { err = "falta el literal"; return false; }
    if (!parseOrigin(origin, c.origin, err) || !parseLiteral(lit, c.literal, err)) return false;
    c.empty = false;
  }
  out = std::move(c);
  return true;
}

Tri evalCond(const Cond& c, const ReadValue& a) {
  if (c.empty) return Tri::True;
  using K = ReadValue::Kind;
  const IValue& L = c.literal;
  Tri r = Tri::Unknown;
  auto isInt = [&] { return a.kind == K::Int || a.kind == K::Long || a.kind == K::Short || a.kind == K::Byte || a.kind == K::Char; };
  if (a.kind == K::Unreadable) return Tri::Unknown;
  switch (L.kind) {
    case IV_NULL:
      if (a.kind == K::Null) r = Tri::True;
      else if (a.kind == K::Object || a.kind == K::String) r = Tri::False;
      break;
    case IV_BOOL:
      if (a.kind == K::Bool) r = (a.i != 0) == (L.i != 0) ? Tri::True : Tri::False;
      break;
    case IV_INT: case IV_LONG:
      if (isInt()) r = a.i == L.i ? Tri::True : Tri::False;
      else if (a.kind == K::Float || a.kind == K::Double) r = a.d == (double)L.i ? Tri::True : Tri::False;
      break;
    case IV_STRING:
      if (a.kind == K::String) r = a.s == L.s ? Tri::True : Tri::False;
      else if (a.kind == K::Null) r = Tri::False;
      break;
    default: break;
  }
  if (r == Tri::Unknown || !c.neq) return r;
  return r == Tri::True ? Tri::False : Tri::True;
}

}  // namespace insp
