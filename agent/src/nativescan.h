#pragma once
#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

namespace insp {

// Librerias de red nativa que el agente no puede ver (spec 8f.1). Los valores son los del cable (NATIVE_LIBS 0x0A).
enum class NativeKind : uint8_t { Flutter = 1, DartAot = 2, Cronet = 3, OwnSsl = 4, Unity = 5, WebView = 6 };
struct NativeLib {
  NativeKind kind;
  std::string name, path;
};

// Puro: la ruta de cada linea de /proc/self/maps (las que empiezan por '/'), sin repetir, en orden de aparicion.
std::vector<std::string> pathsFromMaps(std::string_view maps);
// Puro: una entrada por (tipo, ruta); orden estable (tipo, ruta). `paths` mezcla rutas de maps y dlpi_name
// (".../base.apk!/lib/<abi>/libX.so"): se compara el nombre de archivo (tras el ultimo '/').
std::vector<NativeLib> scanPaths(const std::vector<std::string>& paths);
inline std::vector<NativeLib> scanMaps(std::string_view m) { return scanPaths(pathsFromMaps(m)); }

}  // namespace insp
