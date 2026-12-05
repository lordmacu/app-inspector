#pragma once
#include <cstddef>
#include <cstdint>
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
  std::vector<std::string> bps;      // lineas "bp <Lclase;>|<metodo>|<firma>|<linea>|<flags>|<timeoutMs>|<cond>" (ver parseBpLine; se arman al preparar la clase)
  bool allowCall = false;  // linea "allow call": habilita CALL (ejecutar codigo de la app), ver fase 9
  bool allowIntervene = false;  // fase 7: capacidades extra y comandos 0x8C-0x95 (si no, REPLY_STATUS 9)
  bool frameworks = false;  // linea "frameworks on": la categoria state (contenedores) nace encendida, antes de armar los hooks
  int badLines = 0;
};

LaunchConfig parseLaunchConfig(std::string_view text);

// Valor de una linea `nhook` (Ronda 5): "<modulo>|<loc>|<dump>|<hw 0/1>|<maxHits 1..65535>[|<all 0/1>]". El campo `all`
// (engancha en todos los modulos que casen) es opcional al final: una linea de 5 campos (sin el) sigue valiendo. false si esta mal formada.
struct NhookLine {
  std::string module, loc, dump;
  bool hw = false;
  uint16_t maxHits = 1;
  bool all = false;
};
bool parseNhookLine(std::string_view v, NhookLine& out);

// Valor de una linea `bp` (Ronda 5), ya en nombres del dex: "<Lclase;>|<metodo>|<firma>|<linea -1=entrada>|<flags 0..3>|
// <timeoutMs 0..600000>|<condicion>". La condicion es el resto de la linea (puede llevar '|'). false si esta mal formada.
struct BpLine {
  std::string classSig, method, sig, cond;
  int32_t line = -1;
  uint8_t flags = 0;
  uint32_t timeoutMs = 0;
};
bool parseBpLine(std::string_view v, BpLine& out);
// Id del i-esimo bp pre-armado: se reparten desde arriba (el Inspector numera los suyos desde 1 y nunca pasa de 0xFFFF-64).
constexpr uint16_t prearmBpId(size_t i) { return static_cast<uint16_t>(0xFFFF - i); }

// Lee el archivo entero si pesa a lo sumo kLaunchMaxBytes. false si no se puede abrir o es mas grande.
bool readLaunchConfigFile(const char* path, std::string& out);

}  // namespace insp
