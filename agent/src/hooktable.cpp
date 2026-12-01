#include "hooktable.h"

#include <iterator>
#include <string_view>
#include <utility>
#include <vector>

#include "sig.h"

namespace insp {

namespace {

// La tabla de ganchos: una sola, para todas las versiones (un metodo que no existe en esta version se anuncia como
// "(no disponible) ..." y no falla). Las tareas siguientes agregan red y eventos; por ahora solo los ganchos de prueba.
const HookSpec kHooks[] = {
    // Gancho de prueba sobre la fixture: el retorno de Steps.render es "HOLA!!!".
    {"com/lordmacu/fixture/flow/Steps", "render", "(Lcom/lordmacu/fixture/flow/Token;)Ljava/lang/String;", "prueba",
     "Steps.render", {}, {RET()}},
    // Gancho de prueba de framework (clase del boot classpath, armada en VMInit): la fixture (flow/ByteProbe) lee
    // "hola mundo" con valores conocidos. Ejercita la entrada, ARG, FIELD, THIS_ID, RET, RET_BYTES_FROM_ENTRY,
    // ARG_BYTES guardado en la entrada y el emparejamiento por profundidad (una llamada sale por excepcion).
    {"java/io/ByteArrayInputStream", "read", "([BII)I", "prueba", "ByteArrayInputStream.read",
     {THIS_ID(), ARG(2), FIELD(-1, "pos", "I")},
     {THIS_ID(), RET(), RET_BYTES_FROM_ENTRY(0, 1), ARG_BYTES(0, 1, 2)}},
    // Gancho de prueba a un metodo que no existe (en una clase ya cargada en VMInit): HOOK_DEF "(no disponible) ...".
    {"java/lang/String", "metodoQueNoExiste", "()V", "prueba", "String.metodoQueNoExiste", {}, {}},
};

#include "eventhooks.inc"

// Descriptor de un tipo de campo bien formado (una sola entrada).
bool isFieldDesc(std::string_view d) {
  std::vector<std::string> p;
  std::string r;
  return splitSignature(("(" + std::string(d) + ")V").c_str(), p, r) && p.size() == 1;
}

bool isObjectDesc(const std::string& d) { return !d.empty() && (d[0] == 'L' || d[0] == '['); }
bool isIntLike(const std::string& d) { return d == "I" || d == "S" || d == "B" || d == "C"; }

bool checkSteps(const HookSpec& h, const Extract& ex, bool isReturn, const std::vector<std::string>& params,
                const std::string& ret, std::string& why) {
  if (ex.overflow) { why = "mas de kMaxSteps pasos"; return false; }
  auto param = [&](int i) -> const std::string* {
    return i >= 0 && static_cast<size_t>(i) < params.size() ? &params[static_cast<size_t>(i)] : nullptr;
  };
  int thisIds = 0;
  for (uint8_t k = 0; k < ex.n; k++) {
    const Step& s = ex.steps[k];
    switch (s.op) {
      case StepOp::End: why = "paso vacio"; return false;
      case StepOp::Arg:
        if (!param(s.a)) { why = "ARG fuera de rango"; return false; }
        break;
      case StepOp::ArgBytes: {
        const std::string *arr = param(s.a), *off = param(s.b), *len = param(s.c);
        if (!arr || *arr != "[B") { why = "ARG_BYTES: el arreglo no es byte[]"; return false; }
        if (!off || !isIntLike(*off) || !len || !isIntLike(*len)) { why = "ARG_BYTES: offset/largo no son int"; return false; }
        break;
      }
      case StepOp::Ret:
        if (!isReturn) { why = "RET en onEntry"; return false; }
        break;
      case StepOp::RetBytesFromEntry: {
        if (!isReturn) { why = "RET_BYTES_FROM_ENTRY en onEntry"; return false; }
        if (ret != "I") { why = "RET_BYTES_FROM_ENTRY: el metodo no devuelve int"; return false; }
        const std::string *arr = param(s.a), *off = param(s.b);
        if (!arr || *arr != "[B") { why = "RET_BYTES_FROM_ENTRY: el arreglo no es byte[]"; return false; }
        if (s.b >= 0 && (!off || !isIntLike(*off))) { why = "RET_BYTES_FROM_ENTRY: el offset no es int"; return false; }  // b < 0: offset 0
        break;
      }
      case StepOp::Field: {
        if (s.a == -1) {
          // this: el metodo no puede ser estatico, pero eso solo se sabe al resolverlo (si lo es, UNREADABLE).
        } else {
          const std::string* p = param(s.a);
          if (!p || !isObjectDesc(*p)) { why = "FIELD: el argumento no es un objeto"; return false; }
        }
        if (!s.field || !*s.field) { why = "FIELD sin nombre de campo"; return false; }
        if (!s.fieldSig || !isFieldDesc(s.fieldSig)) { why = "FIELD con firma de campo mal formada"; return false; }
        break;
      }
      case StepOp::ThisId:
        if (++thisIds > 1) { why = "THIS_ID repetido"; return false; }
        break;
      case StepOp::ConstInt: case StepOp::ConstNull: break;
      case StepOp::EntryArgText: {
        if (!isReturn) { why = "ENTRY_ARG_TEXT en onEntry"; return false; }
        const std::string* p = param(s.a);
        if (!p || *p != "[Ljava/lang/Object;") { why = "ENTRY_ARG_TEXT: no es Object[]"; return false; }
        break;
      }
      case StepOp::ElapsedUs:
        if (!isReturn) { why = "ELAPSED_US en onEntry"; return false; }
        break;
      case StepOp::Outcome:
        if (!isReturn) { why = "OUTCOME en onEntry"; return false; }
        break;
      case StepOp::BufferBytes: {
        const std::string* p = param(s.a);
        if (isReturn) { why = "BUFFER_BYTES solo en onEntry"; return false; }
        if (!p || !isObjectDesc(*p)) { why = "BUFFER_BYTES: el argumento no es un objeto"; return false; }
        break;
      }
      case StepOp::IntentExtras: {
        const std::string* p = param(s.a);
        if (isReturn) { why = "INTENT_EXTRAS solo en onEntry"; return false; }
        if (!p || !isObjectDesc(*p)) { why = "INTENT_EXTRAS: el argumento no es un objeto"; return false; }
        break;
      }
    }
  }
  (void)h;
  return true;
}

}  // namespace

const HookSpec* hookTable(size_t* count) {
  // Tabla unica = ganchos de prueba/red (kHooks) + eventos (kEventHooks, eventhooks.inc); hookId = indice aqui.
  static const std::vector<HookSpec> all = [] {
    std::vector<HookSpec> v(std::begin(kHooks), std::end(kHooks));
    v.insert(v.end(), std::begin(kEventHooks), std::end(kEventHooks));
    return v;
  }();
  if (count) *count = all.size();
  return all.data();
}

bool splitSignature(const char* sig, std::vector<std::string>& params, std::string& ret) {
  params.clear();
  ret.clear();
  if (!sig) return false;
  ParsedSig parsed;
  if (!parseSignature(sig, parsed)) return false;
  std::string_view s(sig);
  size_t i = 1;  // despues de '('
  auto one = [&](std::string& out) -> bool {
    size_t start = i;
    while (i < s.size() && s[i] == '[') i++;
    if (i >= s.size()) return false;
    if (s[i] == 'L') {
      size_t semi = s.find(';', i);
      if (semi == std::string_view::npos) return false;
      i = semi + 1;
    } else {
      i++;
    }
    out.assign(s.substr(start, i - start));
    return true;
  };
  while (i < s.size() && s[i] != ')') {
    std::string p;
    if (!one(p)) return false;
    params.push_back(std::move(p));
  }
  if (i >= s.size()) return false;
  i++;  // ')'
  return one(ret) && i == s.size();
}

bool validateHook(const HookSpec& h, std::string& why) {
  if (h.virt) {  // sin metodo: solo se anuncia
    if (!h.category || !*h.category || !h.name || !*h.name) { why = "campos vacios"; return false; }
    return true;
  }
  if (!h.cls || !*h.cls || !h.method || !*h.method || !h.sig || !h.category || !*h.category || !h.name || !*h.name) {
    why = "campos vacios";
    return false;
  }
  std::string_view cls(h.cls);
  if (cls.find('.') != std::string_view::npos || cls.find(';') != std::string_view::npos || cls[0] == '[' ||
      cls.front() == '/' || cls.back() == '/') {
    why = "clase no esta en formato interno (java/lang/String)";
    return false;
  }
  std::vector<std::string> params;
  std::string ret;
  if (!splitSignature(h.sig, params, ret)) { why = "firma mal formada"; return false; }
  if (params.size() > 255) { why = "demasiados parametros"; return false; }
  return checkSteps(h, h.onEntry, false, params, ret, why) && checkSteps(h, h.onReturn, true, params, ret, why);
}

bool validateHook(const HookSpec* table, size_t i, std::string& why) {
  if (!validateHook(table[i], why)) return false;
  const HookSpec& h = table[i];
  for (size_t j = 0; j < i; j++) {
    const HookSpec& o = table[j];
    if (std::string_view(o.cls) == h.cls && std::string_view(o.method) == h.method && std::string_view(o.sig) == h.sig) {
      why = "duplicado del gancho " + std::to_string(j) + " (" + h.cls + "." + h.method + h.sig + ")";
      return false;
    }
  }
  return true;
}

}  // namespace insp
