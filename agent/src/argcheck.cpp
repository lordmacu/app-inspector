#include "argcheck.h"

namespace insp {

namespace {

// kind de ivalue que cuadra EXACTO con un parametro primitivo.
uint8_t primKind(JType t) {
  switch (t) {
    case JType::Bool: return IV_BOOL;
    case JType::Byte: return IV_BYTE;
    case JType::Char: return IV_CHAR;
    case JType::Short: return IV_SHORT;
    case JType::Int: return IV_INT;
    case JType::Long: return IV_LONG;
    case JType::Float: return IV_FLOAT;
    case JType::Double: return IV_DOUBLE;
    default: return 0;  // no primitivo
  }
}

const char* kindName(uint8_t k) {
  switch (k) {
    case IV_NULL: return "null"; case IV_INT: return "int"; case IV_LONG: return "long"; case IV_FLOAT: return "float";
    case IV_DOUBLE: return "double"; case IV_BOOL: return "boolean"; case IV_CHAR: return "char"; case IV_BYTE: return "byte";
    case IV_SHORT: return "short"; case IV_STRING: return "String"; case IV_HANDLE: return "handle"; case IV_BOXED: return "boxed";
    case IV_BYTES: return "byte[]"; case IV_INTS: return "int[]"; case IV_LONGS: return "long[]"; case IV_STRINGS: return "String[]";
    default: return "?";
  }
}

const char* typeName(JType t) {
  switch (t) {
    case JType::Bool: return "boolean"; case JType::Byte: return "byte"; case JType::Char: return "char";
    case JType::Short: return "short"; case JType::Int: return "int"; case JType::Long: return "long";
    case JType::Float: return "float"; case JType::Double: return "double"; case JType::Object: return "objeto";
    case JType::Array: return "arreglo"; default: return "?";
  }
}

}  // namespace

bool argsMatch(const ParsedSig& sig, const std::vector<IValue>& args, std::string& err) {
  if (args.size() != sig.params.size()) {
    err = "la firma espera " + std::to_string(sig.params.size()) + " argumento(s) y llegaron " + std::to_string(args.size());
    return false;
  }
  for (size_t i = 0; i < args.size(); i++) {
    JType t = sig.params[i];
    uint8_t want = primKind(t);
    if (want) {  // parametro primitivo: el kind tiene que ser ese mismo
      if (args[i].kind != want) {
        err = "argumento " + std::to_string(i) + ": la firma espera " + typeName(t) + " y llego " + kindName(args[i].kind);
        return false;
      }
    } else {  // objeto o arreglo: null / String / handle / boxed (el tipo real se verifica en vivo)
      uint8_t k = args[i].kind;
      if (k != IV_NULL && k != IV_STRING && k != IV_HANDLE && k != IV_BOXED && !(k >= IV_BYTES && k <= IV_STRINGS && t == JType::Array)) {
        err = "argumento " + std::to_string(i) + ": la firma espera un objeto y llego " + kindName(k);
        return false;
      }
    }
  }
  return true;
}

}  // namespace insp
