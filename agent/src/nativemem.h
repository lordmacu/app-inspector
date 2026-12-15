#pragma once
#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

#include "wire.h"

namespace insp {

constexpr uint32_t kNativeReadMax = 64 * 1024;

// Puro: true solo si TODO [addr, addr+len) cae dentro de UNA region de /proc/self/maps con permiso 'r'.
// len 0, desbordamiento de addr+len o rango que cruza dos regiones (aunque sean contiguas) = false.
bool rangeReadable(std::string_view maps, uint64_t addr, uint64_t len);

struct NativeModule {
  std::string name, path;
  uint64_t base, size;
};

// Puro: offsets (en orden, solapados incluidos) donde aparece needle en hay. needle vacio o mas largo que hay = ninguno.
std::vector<size_t> findInBuffer(std::string_view hay, std::string_view needle);

// Puro: `a` es la propia copia del patron (pat) o cae dentro del bufer de escaneo [buf, buf+n), que contiene lo que se
// acaba de leer: ninguno es un hallazgo.
bool isScanSelfHit(uint64_t a, const void* pat, const void* buf, size_t n);

// Puro: true si [h, h+n) empieza con el magic de un dex (dex\n035..041) o cdex. n < 8 = false.
bool isDexMagic(const uint8_t* h, size_t n);
// Copia [data, data+len) a una region anonima PERSISTENTE (mmap, page-aligned) que SOBREVIVE al hook, para que
// inspector_dex_dump la halle despues: el ByteBuffer de InMemoryDexClassLoader se libera/GC al volver <init>, asi que
// hay que capturar los bytes en el instante de la carga. Acotado: a lo sumo kRetainMaxDex regiones y kRetainCapBytes en
// total; al pasarse libera (munmap) la MAS VIEJA (nunca la recien agregada). Thread-safe. No retiene si len<8, el magic
// no es de dex, o el mmap falla. Devuelve la direccion retenida (0 si no retuvo).
uint64_t retainDex(const uint8_t* data, size_t len);
#ifdef INSPECTOR_TESTING
size_t retainedDexCount();
uint64_t retainedDexBytes();
void retainDexResetForTest();
#endif

struct NativeHit {
  uint64_t addr;
  uint8_t patOff;            // posicion del patron dentro de ctx
  std::vector<uint8_t> ctx;  // bytes alrededor del hit (hasta 16 antes y despues)
};
constexpr uint32_t kNativeFindMaxHits = 200;
// Cola u64 scannedTo = direccion desde donde reanudar (un decodificador viejo ignora los bytes de sobra).
void writeNativeHits(WireWriter&, uint32_t reqId, bool truncated, uint64_t scanned, const std::vector<NativeHit>&, uint64_t scannedTo = 0);
struct AddrRange { uint64_t lo, hi; };
// Recorta regiones (ordenadas) a [max(from,after), to); to == 0 = sin tope. Descarta las que quedan vacias.
std::vector<AddrRange> clipRegions(const std::vector<AddrRange>& regions, uint64_t from, uint64_t to, uint64_t after);

// Tramas completas MSG_MODULES / MSG_NATIVE_BYTES. La lista se corta para caber en maxFrame.
void writeModules(WireWriter&, uint32_t reqId, const std::vector<NativeModule>&, size_t maxFrame);
void writeNativeBytes(WireWriter&, uint32_t reqId, uint64_t addr, const uint8_t* p, size_t n);

}  // namespace insp
