#pragma once
#include <cstddef>

namespace insp {

// Copia a out (>= cap+1 bytes) los primeros min(len, cap) bytes de in: imprimibles ASCII tal cual, el resto como '.'.
// Termina en NUL y devuelve cuantos caracteres escribio. Pura, sin memoria dinamica (corre dentro de ganchos nativos).
size_t sslPreview(char* out, size_t cap, const void* in, size_t len);

}  // namespace insp
