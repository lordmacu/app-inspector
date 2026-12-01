#pragma once
#include <string>
#include <string_view>

namespace insp {

// Opciones del -agentpath: "uid=<n>;proc=<nombre>;trace=0|1". Claves desconocidas se ignoran.
struct Options {
  int uid = -1;  // -1 = falta o invalida: el agente no se activa
  std::string process;
  bool traceFromStart = false;
};

Options parseOptions(std::string_view s);

}  // namespace insp
