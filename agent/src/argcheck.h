#pragma once
#include <string>
#include <vector>

#include "ivwire.h"
#include "sig.h"

namespace insp {

// Comprueba los argumentos `ivalue` contra la firma del metodo (fase 9, Task 4). Puro, sin JNI. Los primitivos tienen
// que cuadrar exacto (un long donde va un int se rechaza). Para un parametro de objeto (o arreglo) se acepta null,
// String, un handle o un boxed; el tipo real recien se valida en vivo con IsInstanceOf en inspector-call. false con el
// motivo en `err` (en espanol) si la cantidad no coincide o algun argumento no sirve para su parametro.
bool argsMatch(const ParsedSig& sig, const std::vector<IValue>& args, std::string& err);

}  // namespace insp
