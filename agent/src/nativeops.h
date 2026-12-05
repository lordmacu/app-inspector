#pragma once
#include "memwire.h"

namespace insp {
// Hilo inspector-mem: MODULES (0x99) y NATIVE_READ (0x9A, c.handle = direccion, c.max = largo). Solo lectura.
void nativeModules(const MemCmd& c);
void nativeRead(const MemCmd& c);
// NATIVE_FIND (0x9B): c.pattern = patron, c.classSig = modulo ("" = todo), c.max = tope de hits. Escaneo acotado (bytes y tiempo).
void nativeFind(const MemCmd& c);
class MemReply;
void nativeFindInto(const MemCmd& c, MemReply& rep, uint64_t maxBytes = 512ull << 20);  // cuerpo de nativeFind con la respuesta inyectable (tests)
}  // namespace insp
