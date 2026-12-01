#pragma once
#include <string>
#include <string_view>
#include <vector>

namespace insp {

// Opciones del -agentpath: "uid=<n>;proc=<nombre>;trace=0|1[;exc=0|1|2][;inc=p1,p2]". Claves desconocidas se ignoran.
struct Options {
  int uid = -1;  // -1 = falta o invalida: el agente no se activa
  std::string process;
  bool traceFromStart = false;
  // Eventos de excepciones (events.cpp): 0 = ninguno, 1 = solo exception.throw, 2 = throw + catch. Opcion `exc=`.
  // Por defecto 1: el benchmark (bench-exceptions.ps1, 100k throw/catch) midio exc=2 en 2.4x el tiempo de exc=1 (ver informe).
  int exc = 1;
  // Prefijos con puntos desde el launch; vacio = preset "app". El daemon solo recibe include: el filtro de arranque
  // es include + exclusiones del preset (gana el prefijo mas largo); los exclude del usuario llegan al conectar
  // el Inspector, con CMD_FILTERS (ver docs/protocol.md).
  std::vector<std::string> include;
};

Options parseOptions(std::string_view s);

}  // namespace insp
