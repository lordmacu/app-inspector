#pragma once
#include <cstddef>
#include <cstdint>
#include <vector>

namespace insp {

// Trama HOOK del claro de una operacion SSL nativa: hookId (tls.native.write / .read), objId = connId (SSL*), un valor
// BYTES recortado a maxBytes. Pura (sin globales). Fase 0 para escritura y 1 para lectura, como tls.write/tls.read.
void buildNativeTlsFrame(std::vector<uint8_t>& out, uint64_t ts, uint32_t tid, uint16_t hookId, bool outgoing,
                         uint64_t connId, const uint8_t* p, size_t n, size_t maxBytes);

// Entrega el claro al pipeline de captura de red (mismo canal y mismo adaptador del PC que tls.write/tls.read de Conscrypt).
// Seguro desde hilos arbitrarios (no JNI, no JVMTI): copia a un bufer del hilo y emit() lo encola en el ring del hilo.
// No hace nada sin captura activa o si los ganchos virtuales no estan disponibles. Nunca lanza.
// Registra el HOOK_DEF (categoria net) de tls.native.write/read en el registro del emisor, sin depender de hooksInit
// (hooks=0) ni de que el motor de ganchos los haya anunciado: el PC los necesita para clasificar las tramas como red.
// Idempotente (el Inspector se queda con la ultima definicion). Llamar una vez antes de enganchar SSL.
void nativeTlsInit() noexcept;

void nativeTlsEmit(const void* ssl, bool outgoing, const void* p, size_t n) noexcept;

}  // namespace insp
