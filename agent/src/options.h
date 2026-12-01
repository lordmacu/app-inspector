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
  // Prefijos con puntos desde el launch; vacio = preset "app". El daemon solo recibe include: el filtro de arranque
  // es include + exclusiones del preset (gana el prefijo mas largo); los exclude del usuario llegan al conectar
  // el Inspector, con CMD_FILTERS (ver docs/protocol.md).
  std::vector<std::string> include;
};

Options parseOptions(std::string_view s);

}  // namespace insp
