#include "sig.h"

namespace insp {

static bool isPrim(char c) {
  switch (c) { case 'Z': case 'B': case 'C': case 'S': case 'I': case 'J': case 'F': case 'D': return true; }
  return false;
}

// Lee un tipo en sig[i] y avanza i. Los arrays se reportan como Array.
static bool readType(std::string_view sig, size_t& i, JType& t) {
  if (i >= sig.size()) return false;
  bool array = false;
  while (i < sig.size() && sig[i] == '[') { array = true; i++; }
  if (i >= sig.size()) return false;
  char c = sig[i];
  if (c == 'L') {
    size_t e = sig.find(';', i);
    if (e == std::string_view::npos || e == i + 1) return false;
    i = e + 1;
    t = array ? JType::Array : JType::Object;
  } else if (isPrim(c)) {
    i++;
    t = array ? JType::Array : static_cast<JType>(c);
  } else return false;
  return true;
}

bool parseSignature(std::string_view sig, ParsedSig& out) {
  out.params.clear(); out.ret = JType::Void;
  if (sig.empty() || sig[0] != '(') return false;
  size_t i = 1;
  while (i < sig.size() && sig[i] != ')') {
    JType t;
    if (!readType(sig, i, t)) return false;
    out.params.push_back(t);
  }
  if (i >= sig.size()) return false;
  i++;  // ')'
  if (i < sig.size() && sig[i] == 'V') { out.ret = JType::Void; i++; }
  else if (!readType(sig, i, out.ret)) return false;
  return i == sig.size();
}

std::vector<int> argSlots(const ParsedSig& s, bool isStatic, int maxLocals, int argsSize) {
  std::vector<int> r;
  int slot = maxLocals - argsSize + (isStatic ? 0 : 1);
  for (JType t : s.params) {
    r.push_back(slot);
    slot += (t == JType::Long || t == JType::Double) ? 2 : 1;
  }
  return r;
}

}  // namespace insp
