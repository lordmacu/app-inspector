#pragma once
#include "memwire.h"

namespace insp {
// Hilo inspector-mem: MODULES (0x99) y NATIVE_READ (0x9A, c.handle = direccion, c.max = largo). Solo lectura.
void nativeModules(const MemCmd& c);
void nativeRead(const MemCmd& c);
}  // namespace insp
