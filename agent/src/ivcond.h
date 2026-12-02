#pragma once
#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

#include "ivwire.h"

namespace insp {

// Condiciones de puntos de parada y reglas de valores (fase 7, Task 3). Puro: se parsea una vez al dar de alta y se evalua
// en el callback sin asignar memoria ni ejecutar codigo de la app.
//   <origen> (==|!=) <literal>
//   origen  = argN | this.<campo>:<tipo>[.<campo>:<tipo>...] | argN.<campo>:<tipo>[...]   (1..3 saltos; tipo = descriptor JNI)
//   literal = entero (int o long) | true | false | null | "texto" (escapes \" \\ \n \t)
// Casos compartidos con Kotlin (intervene/ConditionText.kt): agent/test/data/conditions.txt. Texto vacio = sin condicion.
// El cableado con los pasos del motor (Step THIS()/ARG(n)/FIELD(...)) y la lectura real los hace ivrules/ivbreak.
struct CondField { std::string name, sig; };
struct CondOrigin {
  bool isThis = false;
  int argIndex = 0;                 // si !isThis
  std::vector<CondField> path;      // 0..3 saltos (this siempre lleva >= 1)
};

struct Cond {
  bool empty = true;
  CondOrigin origin;
  bool neq = false;
  IValue literal;   // IV_NULL, IV_INT/IV_LONG, IV_BOOL o IV_STRING
};

bool parseCond(std::string_view text, Cond& out, std::string& err);

// Lo leido del origen con los pasos de la fase 3 (tipo + datos).
struct ReadValue {
  enum Kind : uint8_t { Unreadable, Null, Int, Long, Float, Double, Bool, Char, Byte, Short, String, Object };
  Kind kind = Unreadable;
  int64_t i = 0;     // Int, Long, Bool, Char, Byte, Short
  double d = 0;      // Float, Double
  std::string s;     // String
};

enum class Tri : uint8_t { False, True, Unknown };   // Unknown (ilegible o tipos que no se comparan) cuenta como no cumplida
Tri evalCond(const Cond&, const ReadValue& actual);  // condicion vacia -> True

}  // namespace insp
