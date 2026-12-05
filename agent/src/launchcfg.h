#pragma once
#include <cstddef>
#include <string>
#include <string_view>
#include <vector>

namespace insp {

// Archivo de arranque (opcion cfg=, spec 8e.3): lo escribe el Inspector y lo copia inspectord. Una entrada por linea:
//   hook <linea de la gramatica de ganchos>   watch <Lx/Y;|campo|firma|>   inc <prefijo>   exc <prefijo>   allow intervene
//   frameworks on   # comentario
// Cada linea y su valor se recortan (espacios, TAB); clave y valor van separados por espacio o TAB. Lineas vacias y comentarios se ignoran; lo desconocido (o sin valor) y los hooks pasados de kLaunchMaxHooks se
// cuentan en badLines. CRLF tolerado.
constexpr size_t kLaunchMaxHooks = 256;
constexpr size_t kLaunchMaxWatches = 256;
constexpr size_t kLaunchMaxNhooks = 8;   // ranuras de native-hook pre-armados
constexpr size_t kLaunchMaxBps = 64;     // puntos de parada pre-armados
constexpr size_t kLaunchMaxBytes = 256 * 1024;

struct LaunchConfig {
  std::vector<std::string> hooks, include, exclude;
  std::vector<std::string> watches;  // lineas "watch Lx/Y;|campo|firma|" (se validan con parseWatchLine)
  std::vector<std::string> nhooks;   // lineas "nhook <module>|<loc>|<dump>|<hw01>|<maxHits>" (pre-armadas; se arman al cargar el modulo)
  std::vector<std::string> bps;      // lineas "bp <metodo>|<sig>|<linea>|<flags>|<cond>" (pre-armadas; se arman al preparar la clase)
  bool allowCall = false;  // linea "allow call": habilita CALL (ejecutar codigo de la app), ver fase 9
  bool allowIntervene = false;  // fase 7: capacidades extra y comandos 0x8C-0x95 (si no, REPLY_STATUS 9)
  bool frameworks = false;  // linea "frameworks on": la categoria state (contenedores) nace encendida, antes de armar los hooks
  int badLines = 0;
};

LaunchConfig parseLaunchConfig(std::string_view text);

// Lee el archivo entero si pesa a lo sumo kLaunchMaxBytes. false si no se puede abrir o es mas grande.
bool readLaunchConfigFile(const char* path, std::string& out);

}  // namespace insp
