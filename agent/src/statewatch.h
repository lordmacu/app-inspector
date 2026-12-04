#pragma once
#include <cstddef>
#include <cstdint>

namespace insp {

// UNICO sumidero de tramas HOOK de estado terminadas: lo usan el lado JVMTI, los contenedores y las vigilancias nativas
// (via StateCoalescer). Emite por el canal de ganchos (con backlog sin cliente). false = descartada.
bool stateEmitHooks(const uint8_t* frame, size_t n);

// Solo pruebas: reemplaza el destino de stateEmitHooks (nullptr = el emisor real).
void stateSetEmitHooksForTest(bool (*fn)(const uint8_t*, size_t));

}  // namespace insp
