#pragma once
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <string>
#include <unordered_set>
#include <vector>
#include "sig.h"

namespace insp {

// Ring por hilo (malloc, sin cero-inicializar). Una trama mas grande no cabe y se descarta (contada).
constexpr size_t kRingBytes = 128 * 1024;
// Backlog sin cliente: tramas completas hasta esta cota; las que no caben se cuentan como descartadas.
constexpr size_t kBacklogBytes = 32u << 20;

// Datos fijos de un metodo que pasa el filtro. Inmutable una vez publicado y nunca se libera:
// su direccion es la `key` de METHOD_DEF/ENTER/EXIT.
struct MethodInfo {
  std::string cls, name, sig;
  ParsedSig parsed;
  bool sigOk = false;
  std::vector<int> slots;  // vacio si no se pudieron calcular (nativo, abstracto, firma rara)
};

inline uint64_t methodKey(const MethodInfo* m) { return static_cast<uint64_t>(reinterpret_cast<uintptr_t>(m)); }

// Productores (callbacks de la app): copia la trama al ring del hilo. Nunca bloquea, aloca con malloc comprobado
// y no lanza; si no cabe o no hay ring, la descarta y la cuenta.
bool emit(const uint8_t* frame, size_t n) noexcept;

// Cuenta un evento perdido fuera de los rings (p. ej. cache de metodos saturada); viaja en DROPPED.
void countDropped() noexcept;

// true cuando el hilo ya corrio sus destructores thread_local (ART puede ejecutar Java despues, al desadjuntarlo):
// los callbacks no deben tocar ningun thread_local con destructor.
bool threadExiting() noexcept;

// Construye (si falta) el thread_local del ring de este hilo sin reclamar ring. Ver el invariante en agent.cpp
// (frameBuf): se llama justo despues de construir cualquier thread_local con destructor que usen los callbacks.
void touchThreadRing() noexcept;

// Cuerpo del hilo emisor: drena los rings cada 20 ms; sin cliente acumula un backlog acotado (kBacklogBytes);
// con cliente manda HELLO, el backlog y luego en vivo. Inserta METHOD_DEF antes del primer uso de cada key por
// conexion. Envia sin timeout y sin el lock del cliente: mientras el cliente no lee, no drena (los rings descartan
// y cuentan). Lo que no llega a enviarse se cuenta en DROPPED. Nunca deja escapar una excepcion.
void emitterLoop(uint32_t pid, std::string process, const std::atomic<bool>* captureOn);

// Servidor: el cliente autenticado pasa a recibir la salida / deja de recibirla (el servidor cierra el fd despues;
// el emisor usa su propio dup, asi que el numero de fd nunca se reutiliza bajo sus pies).
void emitterAttach(int fd);
void emitterDetach(int fd);

// --- Piezas internas expuestas para los tests ---

// Copia tramas completas de src a out; antes del primer ENTER/EXIT de cada key escribe su METHOD_DEF.
void appendWithDefs(std::vector<uint8_t>& out, const std::vector<uint8_t>& src, std::unordered_set<uint64_t>& sent);
// Agrega tramas completas al backlog mientras quepan en `cap`; devuelve cuantas no cupieron.
uint64_t appendBounded(std::vector<uint8_t>& backlog, const std::vector<uint8_t>& src, size_t cap = kBacklogBytes);
// Tramas de eventos (todo salvo HELLO, METHOD_DEF y DROPPED) que no llegaron completas: terminan despues de sentBytes.
uint64_t countLostFrames(const std::vector<uint8_t>& b, size_t sentBytes);

}  // namespace insp
