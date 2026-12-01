#pragma once
#include <string>
#include <string_view>
#include <vector>

namespace insp {

// Opciones del -agentpath: "uid=<n>;proc=<nombre>;trace=0|1[;inc=p1,p2]". Claves desconocidas se ignoran.
struct Options {
  int uid = -1;  // -1 = falta o invalida: el agente no se activa
  std::string process;
  bool traceFromStart = false;
  std::vector<std::string> include;  // prefijos con puntos desde el launch; vacio = preset "app"
};

Options parseOptions(std::string_view s);

}  // namespace insp
