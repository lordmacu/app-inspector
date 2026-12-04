#pragma once
#include <cstddef>
#include <cstdint>
#include <string>
#include <string_view>

#include "wire.h"

namespace insp {

// Estado en vivo (ver docs/protocol.md "Estado en vivo"): comandos 0x9F-0xA1.
enum : uint8_t { STATE_KIND_FIELD = 0 };  // la fase 3 agrega 1 (hw) y 2 (sondeo)
enum : uint8_t { STATE_FLAG_INITIAL = 1 };
constexpr uint16_t kStateWireBase = 0x7000;
constexpr size_t kStateMaxWatches = 256;

struct StateCmd {
  uint8_t type = 0;
  uint32_t reqId = 0;
  uint8_t kind = 0;
  bool known = true;  // false: tipo que este agente no conoce (se contesta REPLY_STATUS 2)
  std::string cls, field, sig;  // tipo 0: "Lx/Y;", nombre o "*", descriptor o ""
  uint8_t flags = 0;
  uint16_t watchId = 0;  // STATE_UNWATCH
  uint8_t on = 0;        // STATE_FRAMEWORKS: 0 | 1
};

// false = trama mal formada (reqId 0 incluido): el servidor corta la conexion.
bool parseStateCmd(uint8_t type, const uint8_t* p, size_t n, StateCmd& out);

// Linea `watch` del cfg: "Lx/Y;|campo|firma|" (campo "*" = todos; firma "" = cualquiera). Sin reqId; flags 0.
bool parseWatchLine(std::string_view line, StateCmd& out);

}  // namespace insp
