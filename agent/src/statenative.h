#pragma once
#include <cstddef>
#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

#include "statewatch.h"

namespace insp {

// Vigilancias de memoria nativa (STATE_WATCH tipos 1 y 2). Ids desde kStateNativeWireBase; mismo agrupador y sumidero
// que los campos. Tipo 1 = watchpoint de escritura con la infraestructura de nativehookhw (sus mismas 8 ranuras y su
// hilo lector); no lo quitan nativeHookClearAll ni la desconexion: sobrevive como las demas vigilancias.

// ---- Puras (statenativecore.cpp, probadas en el host) ----
std::string stateNativeLoc(const std::string& module, uint64_t value);  // "libx.so+0x10" | "0x7f12" = nombre del HOOK_DEF
// "" si [addr, addr+len) se puede vigilar; si no, el motivo (REPLY_STATUS 6): no alineada o fuera de una region legible.
std::string stateNativeAddrProblem(std::string_view maps, uint64_t addr, uint32_t len);
std::string stateNativeWriter(const char* fname, uint64_t fbase, uint64_t pc);  // dladdr -> "libx.so+0x1c" | "0x<pc>"
// Sondeo: "" si [addr, addr+len) (1..4096 B, sin alineacion) cae entero en una region legible.
std::string stateNativePollProblem(std::string_view maps, uint64_t addr, uint32_t len);
// HOOK SIN agrupados: objId = addr, fase `phase` (1 = cambio, 0 = lectura base del sondeo), [BYTES p (nullptr = UNREADABLE), STRING ubicacion, STRING escritor].
void stateNativeHookFrame(std::vector<uint8_t>& out, uint64_t ts, uint32_t tid, uint16_t wireId, uint64_t addr,
                          const uint8_t* p, size_t n, std::string_view loc, std::string_view writer, uint8_t phase = 1);

// ---- lib `inspector` (statenative.cpp) ----
StateReply stateNativeWatch(const StateCmd& c);  // hilo servidor
StateReply stateNativeUnwatch(uint16_t watchId);
bool stateNativeActive();  // hay vigilancias nativas: el emisor vacia el agrupador
// Hilo lector de perf, con el candado de nativehookhw tomado: no toma el de statenative (orden de candados).
void stateHwHit(uint16_t wireId, uint64_t addr, uint8_t len, uint32_t tid, uint64_t pc);

}  // namespace insp
