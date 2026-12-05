#pragma once
#include <cstddef>
#include <cstdint>
#include <string>
#include <string_view>

#include "wire.h"

namespace insp {

// Estado en vivo (ver docs/protocol.md "Estado en vivo"): comandos 0x9F-0xA1.
enum : uint8_t { STATE_KIND_FIELD = 0, STATE_KIND_NATIVE_HW = 1, STATE_KIND_NATIVE_POLL = 2 };
enum : uint8_t { STATE_FLAG_INITIAL = 1, STATE_FLAG_FULL = 2 };  // FULL: valor sin el recorte de 4096 (hasta kStateFullMax)
constexpr uint16_t kStateWireBase = 0x7000;
constexpr size_t kStateMaxWatches = 256;
constexpr uint16_t kStateNativeWireBase = 0x7100;
constexpr size_t kStateMaxNative = 32;

struct StateCmd {
  uint8_t type = 0;
  uint32_t reqId = 0;
  uint8_t kind = 0;
  bool known = true;  // false: tipo que este agente no conoce (se contesta REPLY_STATUS 2)
  std::string cls, field, sig;  // tipo 0: "Lx/Y;", nombre o "*", descriptor o ""
  uint8_t flags = 0;
  std::string module;  // tipos 1/2: "" = `value` es una direccion absoluta
  uint64_t value = 0;  // tipos 1/2: offset en el modulo o direccion
  uint32_t len = 0, periodMs = 0;  // tipos 1/2
  uint16_t watchId = 0;  // STATE_UNWATCH
  uint8_t on = 0;        // STATE_FRAMEWORKS: 0 | 1
  std::string bad;       // trama bien enmarcada con contenido invalido: motivo en espanol (REPLY_STATUS 6, no corta)
};

// false = trama mal formada (largos que no cuadran, reqId 0): el servidor corta la conexion. Contenido invalido
// (nombre, largo, periodo, flags) = true con `bad`: el servidor contesta REPLY_STATUS 6 y sigue.
bool parseStateCmd(uint8_t type, const uint8_t* p, size_t n, StateCmd& out);

// Linea `watch` del cfg: "Lx/Y;|campo|firma|" (campo "*" = todos; firma "" = cualquiera); la 4a columna, vacia o "full",
// lleva las opciones del cfg (STATE_FLAG_FULL). Sin reqId.
bool parseWatchLine(std::string_view line, StateCmd& out);

}  // namespace insp
