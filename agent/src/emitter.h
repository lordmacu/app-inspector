#pragma once
#include <atomic>
#include <cstdint>
#include <string>
#include <vector>
#include "sig.h"

namespace insp {

// Datos fijos de un metodo que pasa el filtro. Inmutable una vez publicado y nunca se libera:
// su direccion es la `key` de METHOD_DEF/ENTER/EXIT.
struct MethodInfo {
  std::string cls, name, sig;
  ParsedSig parsed;
  bool sigOk = false;
  std::vector<int> slots;  // vacio si no se pudieron calcular (nativo, abstracto, firma rara)
};

inline uint64_t methodKey(const MethodInfo* m) { return static_cast<uint64_t>(reinterpret_cast<uintptr_t>(m)); }

// Productores (callbacks de la app): copia la trama al ring del hilo. Nunca bloquea; si no cabe, la descarta y la cuenta.
bool emit(const uint8_t* frame, size_t n);

// Cuenta un evento perdido fuera de los rings (p. ej. cache de metodos saturada); viaja en DROPPED.
void countDropped();

// true cuando el hilo ya corrio sus destructores thread_local (ART puede ejecutar Java despues, al desadjuntarlo):
// los callbacks no deben tocar ningun thread_local con destructor.
bool threadExiting();

// Cuerpo del hilo emisor: drena los rings cada 20 ms; sin cliente acumula un backlog acotado (32 MiB);
// con cliente manda HELLO, el backlog y luego en vivo. Inserta METHOD_DEF antes del primer uso de cada key por conexion.
void emitterLoop(uint32_t pid, std::string process, const std::atomic<bool>* captureOn);

// Servidor: el cliente autenticado pasa a recibir la salida / deja de recibirla (el servidor cierra el fd despues).
void emitterAttach(int fd);
void emitterDetach(int fd);

}  // namespace insp
