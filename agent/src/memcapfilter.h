#pragma once
#include <cstddef>

namespace insp {

// Heuristica GENERICA (no atada a ninguna app): true si el buffer arranca como un mensaje HTTP/1.x en claro, sea
// peticion ("GET /... HTTP/1.1") o respuesta ("HTTP/1.1 200"). Mira solo el inicio. Puro. Sirve para quedarse con los
// buffers que un cliente HTTP movio por memcpy/memmove y descartar el ruido.
bool looksLikeHttp(const char* p, size_t n);

// Para un buffer que ya paso looksLikeHttp: true si es una peticion (saliente), false si es una respuesta (entrante).
bool httpOutgoing(const char* p, size_t n);

}  // namespace insp
