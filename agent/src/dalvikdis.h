#pragma once
#include <cstddef>
#include <cstdint>
#include <string>

namespace insp {

// Desensamblado dalvik minimo (mnemonico + bytes crudos por instruccion), sin JNI ni constant pool. Una linea por
// instruccion: "    %04x: %-22s %s\n" (offset en unidades de 16 bits). Se corta al pasar maxOut bytes (marca de truncado).
std::string disasmDalvik(const uint8_t* code, size_t nBytes, size_t maxOut = 8u << 20);

}  // namespace insp
