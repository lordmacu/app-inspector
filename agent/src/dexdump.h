#pragma once
#include <string>
#include <string_view>
#include <vector>

#include "memwire.h"

namespace insp {

// DEX_SCAN (0xA5): c.max = tope de dex (1..64), c.all = incluir lo file-backed del sistema/apk, c.addrFrom/addrTo = rango.
// Busca el magic dex (035..041) / cdex y valida la cabecera; responde MSG_DEX_HITS. Hilo inspector-mem, solo lectura.
void dexScan(const MemCmd& c);
class MemReply;
void dexScanInto(const MemCmd& c, MemReply& rep, uint64_t maxBytes = 512ull << 20);  // cuerpo con la respuesta inyectable (tests)

struct MapRegion { uint64_t lo, hi; std::string path; };
// Puro: regiones con permiso 'r' de /proc/self/maps, con su ruta (o nombre [anon:...]); vacia si es anonima sin nombre.
std::vector<MapRegion> parseReadableMaps(std::string_view maps);
// Puro: true si la region es un duplicado del disco (/system, /apex, /vendor, /product, *.apk/*.oat/*.odex/*.vdex/*.art).
bool isDiskDuplicate(std::string_view path);

}  // namespace insp
