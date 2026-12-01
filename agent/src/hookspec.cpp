#include "hookspec.h"

#include <algorithm>
#include <cstring>
#include <deque>
#include <mutex>
#include <set>
#include <vector>

namespace insp {

namespace {

// Almacen de cadenas internadas: nunca se libera (el motor guarda los punteros para toda la vida del proceso). Acotado
// a gStoreCap bytes (cadenas + NUL): 256 ganchos x 7 cadenas caben de sobra.
std::mutex& gStoreMu = *new std::mutex;
std::set<std::string, std::less<>>& gStore = *new std::set<std::string, std::less<>>;
size_t gStoreBytes = 0;
size_t gStoreCap = kHookStoreCap;

// Interna todas las cadenas *ps[0..n) o ninguna: false si las nuevas no caben.
bool internAll(const char** ps[], size_t n) {
  std::lock_guard<std::mutex> lock(gStoreMu);
  size_t need = 0;
  for (size_t i = 0; i < n; i++)
    if (gStore.find(std::string_view(*ps[i])) == gStore.end()) need += std::strlen(*ps[i]) + 1;  // repetidas: cota holgada
  if (need > gStoreCap - std::min(gStoreBytes, gStoreCap)) return false;
  for (size_t i = 0; i < n; i++) {
    auto it = gStore.find(std::string_view(*ps[i]));
    if (it == gStore.end()) {
      it = gStore.emplace(*ps[i]).first;
      gStoreBytes += it->size() + 1;
    }
    *ps[i] = it->c_str();
  }
  return true;
}

std::vector<std::string_view> split(std::string_view s, char sep) {
  std::vector<std::string_view> out;
  for (;;) {
    size_t p = s.find(sep);
    out.push_back(s.substr(0, p));
    if (p == std::string_view::npos) return out;
    s.remove_prefix(p + 1);
  }
}

bool lower(char c) { return c >= 'a' && c <= 'z'; }
bool digit(char c) { return c >= '0' && c <= '9'; }
bool identStart(char c) { return lower(c) || (c >= 'A' && c <= 'Z') || c == '_' || c == '$'; }
bool identPart(char c) { return identStart(c) || digit(c); }

// Cuerpo de un descriptor de clase "L...;": segmentos no vacios separados por '/', sin ; | . [ espacio ni coma.
bool classBody(std::string_view b) {
  if (b.empty() || b.front() == '/' || b.back() == '/' || b.find("//") != std::string_view::npos) return false;
  for (char c : b)
    if (c == ';' || c == '|' || c == '.' || c == '[' || c == ' ' || c == ',') return false;
  return true;
}

// Descriptor de un tipo (campo o parametro): [* y luego primitivo o L...;
bool isType(std::string_view t) {
  while (!t.empty() && t.front() == '[') t.remove_prefix(1);
  if (t.size() == 1) return std::string_view("BCDFIJSZ").find(t[0]) != std::string_view::npos;
  return t.size() >= 3 && t.front() == 'L' && t.back() == ';' && classBody(t.substr(1, t.size() - 2));
}

bool isMethodName(std::string_view m) {
  if (m == "<init>" || m == "<clinit>") return true;
  if (m.empty() || !identStart(m[0])) return false;
  for (char c : m.substr(1))
    if (!identPart(c) && c != '-') return false;  // '-' en nombres Kotlin (getX-impl)
  return true;
}

bool isCategory(std::string_view s) {
  if (s.empty() || !lower(s[0])) return false;
  for (char c : s)
    if (!lower(c) && !digit(c) && c != '_') return false;
  return true;
}

bool isHookName(std::string_view s) {
  if (s.empty() || !lower(s[0])) return false;
  for (char c : s)
    if (!lower(c) && !digit(c) && c != '_' && c != '.') return false;
  return true;
}

// "argN" sin ceros a la izquierda -> N (o -1).
int argIndex(std::string_view o) {
  if (o.size() < 4 || o.size() > 6 || o.substr(0, 3) != "arg") return -1;
  std::string_view d = o.substr(3);
  if (d.size() > 1 && d[0] == '0') return -1;
  int n = 0;
  for (char c : d) {
    if (!digit(c)) return -1;
    n = n * 10 + (c - '0');
  }
  return n;
}

// Las cadenas de la ruta quedan en `tmp` (direcciones estables) hasta que la linea entera valida; recien ahi se internan.
bool entryStep(std::string_view s, size_t nParams, HookTemp& tmp, Step& out, std::string& err) {
  if (s == "this") { out = THIS(); return true; }
  if (s == "id") { out = THIS_ID(); return true; }
  std::vector<std::string_view> parts = split(s, '.');
  int origin = -1;
  if (parts[0] != "this") {
    origin = argIndex(parts[0]);
    if (origin < 0) { err = "paso de entrada desconocido: " + std::string(s); return false; }
    if (static_cast<size_t>(origin) >= nParams || origin > 127) { err = std::string(parts[0]) + " fuera de rango"; return false; }
    if (parts.size() == 1) { out = ARG(origin); return true; }
  }
  if (parts.size() < 2 || parts.size() > 4) { err = "ruta de campos con 1 a 3 saltos: " + std::string(s); return false; }
  std::string path;
  std::string_view type;
  for (size_t i = 1; i < parts.size(); i++) {
    std::string_view hop = parts[i];
    size_t colon = hop.find(':');
    std::string_view name = hop.substr(0, colon);
    if (colon == std::string_view::npos || name.empty() || !identStart(name[0])) { err = "salto mal formado: " + std::string(hop); return false; }
    for (char c : name)
      if (!identPart(c)) { err = "nombre de campo invalido: " + std::string(name); return false; }
    type = hop.substr(colon + 1);
    if (!isType(type)) { err = "tipo de campo invalido: " + std::string(type); return false; }  // intermedios: solo se validan
    if (!path.empty()) path += '.';
    path.append(name);
  }
  tmp.emplace_back(std::move(path));
  const char* p = tmp.back().c_str();
  tmp.emplace_back(type);
  out = FIELD(origin, p, tmp.back().c_str());
  return true;
}

}  // namespace

bool parseHookLineTemp(std::string_view line, HookSpec& out, HookTemp& tmp, std::string& err) {
  for (char c : line)  // NUL cortaria las cadenas internadas; ningun control vale en la gramatica
    if (static_cast<unsigned char>(c) < 0x20) { err = "caracter de control en la linea"; return false; }
  std::vector<std::string_view> f = split(line, '|');
  if (f.size() != 7) { err = "se esperan 7 campos separados por |"; return false; }
  std::string_view cls = f[0];
  if (cls.size() < 3 || cls.front() != 'L' || cls.back() != ';' || !classBody(cls.substr(1, cls.size() - 2))) {
    err = "clase mal formada (se espera Lpaquete/Clase;)";
    return false;
  }
  if (!isMethodName(f[1])) { err = "nombre de metodo invalido"; return false; }
  if (!isCategory(f[3])) { err = "categoria invalida ([a-z][a-z0-9_]*)"; return false; }
  if (!isHookName(f[4])) { err = "nombre invalido ([a-z][a-z0-9_.]*)"; return false; }
  std::string sig(f[2]);
  std::vector<std::string> params;
  std::string ret;
  if (!splitSignature(sig.c_str(), params, ret)) { err = "firma mal formada"; return false; }
  for (const std::string& p : params)
    if (!isType(p)) { err = "firma mal formada"; return false; }
  if (ret != "V" && !isType(ret)) { err = "firma mal formada"; return false; }

  tmp.clear();
  for (std::string_view v : {cls.substr(1, cls.size() - 2), f[1], f[3], f[4]}) tmp.emplace_back(v);
  tmp.push_back(std::move(sig));
  HookSpec h{tmp[0].c_str(), tmp[1].c_str(), tmp[4].c_str(), tmp[2].c_str(), tmp[3].c_str(), {}, {}};
  // `id` no agrega valor (fija el objId): repetido en una fase cuenta para el tope de 8 pero se guarda una vez.
  auto add = [](Extract& ex, const Step& st) {
    if (st.op != StepOp::ThisId || !ex.has(StepOp::ThisId)) ex.steps[ex.n++] = st;
  };
  Step st;
  if (!f[5].empty()) {
    std::vector<std::string_view> steps = split(f[5], ',');
    if (steps.size() > kMaxSteps) { err = "mas de 8 pasos de entrada"; return false; }
    for (std::string_view s : steps) {
      if (!entryStep(s, params.size(), tmp, st, err)) return false;
      add(h.onEntry, st);
    }
  }
  if (!f[6].empty()) {
    std::vector<std::string_view> steps = split(f[6], ',');
    if (steps.size() > kMaxSteps) { err = "mas de 8 pasos de retorno"; return false; }
    for (std::string_view s : steps) {
      if (s == "ret") st = RET();
      else if (s == "id") st = THIS_ID();
      else { err = "en el retorno solo ret e id: " + std::string(s); return false; }
      add(h.onReturn, st);
    }
  }
  if (!validateHook(h, err)) return false;
  out = h;
  return true;
}

bool internHook(HookSpec& h, std::string& err) {
  HookSpec c = h;
  const char** ps[5 + 2 * kMaxSteps] = {&c.cls, &c.method, &c.sig, &c.category, &c.name};
  size_t n = 5;
  for (uint8_t i = 0; i < c.onEntry.n; i++)
    if (c.onEntry.steps[i].field) { ps[n++] = &c.onEntry.steps[i].field; ps[n++] = &c.onEntry.steps[i].fieldSig; }
  if (!internAll(ps, n)) { err = "almacén de ganchos lleno"; return false; }
  h = c;
  return true;
}

bool parseHookLine(std::string_view line, HookSpec& out, std::string& err) {
  HookTemp tmp;
  HookSpec h{};
  // Valida: recien ahora al almacen (una linea rechazada no deja nada en el).
  if (!parseHookLineTemp(line, h, tmp, err) || !internHook(h, err)) return false;
  out = h;
  return true;
}

size_t hookStoreBytes() {
  std::lock_guard<std::mutex> lock(gStoreMu);
  return gStoreBytes;
}

#ifdef INSPECTOR_TESTING
void hookStoreSetCapForTest(size_t cap) {
  std::lock_guard<std::mutex> lock(gStoreMu);
  gStoreCap = cap;
}
#endif

}  // namespace insp
