#pragma once
#include <cstddef>
#include <cstdint>
#include <vector>

namespace insp {

// Una instruccion return* del bytecode dex: donde poner el breakpoint de retorno y de que registro leer el valor.
struct ReturnSite {
  int64_t location;  // en unidades de codigo de 16 bits (el jlocation de JVMTI en ART)
  uint16_t reg;      // registro vAA (0 en return-void)
  char kind;         // 'V' return-void, 'I' return, 'J' return-wide, 'L' return-object
};

// Recorre el bytecode (los bytes de GetBytecodes: unidades de 16 bits little-endian) con la tabla de longitudes de
// instruccion, saltando los payloads packed-switch / sparse-switch / fill-array-data (0x0100/0x0200/0x0300) para no
// desalinearse. Si el codigo esta truncado o mal formado, devuelve los sitios hallados hasta ahi.
std::vector<ReturnSite> findReturns(const uint8_t* code, size_t bytes);

// true si alguna instruccion salta a `location` (goto*, if-*, destinos de packed-switch / sparse-switch). Sirve para
// saber si la location 0 (breakpoint de entrada) tambien es la cabeza de un bucle.
bool isBranchTarget(const uint8_t* code, size_t bytes, int64_t location);

}  // namespace insp
