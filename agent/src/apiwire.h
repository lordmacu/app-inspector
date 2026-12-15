#pragma once
#include <cstddef>
#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

#include "ivwire.h"
#include "wire.h"

namespace insp {

// Protocolo de la API (fase 9, Task 1). Parte pura: parsers de CALL (0x97) y CLASS_METHODS (0x98), escritores de
// CALL_RESULT (0x16) y METHODS (0x17). Los argumentos usan el `ivalue` de la fase 7 (ivwire.h). 0x96 / 0x15 (GET) reservados.
constexpr size_t kMaxApiCommand = 64 * 1024, kMaxApiName = 4096, kMaxApiArgs = 32;
constexpr uint32_t kMaxCallTimeoutMs = 60000;
constexpr size_t kApiReplyMaxBytes = 64 * 1024;  // = kReplyMaxBytes de emitter.h: emitterReply descarta tramas mayores
// ApiCmd.flags de CALL: bit 1 en el hilo principal, bit 2 estatico, bit 8 fijar el objeto devuelto (pin). De CLASS_METHODS: bit 1 con heredados.
enum : uint8_t { API_ON_MAIN = 1, API_STATIC = 2, API_NEW_INST = 4, API_PIN = 8, API_OBSERVE = 16, API_CONSTRUCT = 32, API_INHERITED = 1 };

struct ApiCmd {
  uint8_t type;
  uint32_t reqId;
  uint8_t flags = 0;
  std::string classSig, method, sig;
  uint64_t handle = 0;
  uint32_t timeoutMs = 0;
  std::vector<IValue> args;
  uint64_t gen = 0;  // emitterClientGen() al recibirlo (lo pone server.cpp, como MemCmd.gen)
};

// p/n = payload (sin el byte de tipo). false: mal formado, reqId 0, bytes sobrantes, > 32 args, cadena > 4096 bytes o UTF-8
// invalido (las de nombre tampoco admiten NUL), flags con bits de mas, timeout > 60000 ms o un ivalue invalido.
// CALL: u32 reqId, u8 flags, str classSig, str method, str sig, u64 handle, u32 timeoutMs, u8 n, ivalue x n.
// CLASS_METHODS: u32 reqId, str classSig, u8 flags.
bool parseApiCmd(uint8_t type, const uint8_t* p, size_t n, ApiCmd& out);
inline bool isApiCommand(uint8_t type) { return type == CMD_CALL || type == CMD_CLASS_METHODS; }
// Tope del payload; server.cpp compara len - 1 con esto antes de leer el cuerpo.
size_t maxApiCommandBytes(uint8_t type);

// UTF-8 estricto (sin sobrelargos ni sustitutos; con noNul tampoco U+0000).
bool validUtf8(std::string_view s, bool noNul);

struct MethodOut { std::string cls, name, sig; uint32_t mods; };

// Cabecera de CALL_RESULT (sin end()): luego el value (WireWriter::value*), str excClase, str excMensaje y end().
void writeCallResultHead(WireWriter&, uint32_t reqId, uint8_t status, uint64_t durNs, uint64_t handle);
// Trama METHODS completa. Deja fuera lo que no cabe en `maxFrame` bytes (o en u16) y entonces un status 0 sale como 5
// (truncado); devuelve cuantos escribio.
size_t writeMethods(WireWriter&, uint32_t reqId, uint8_t status, const std::vector<MethodOut>& m, size_t maxFrame = kApiReplyMaxBytes);

}  // namespace insp
