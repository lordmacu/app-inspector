#include "memcapfilter.h"
#include <cstring>

namespace insp {
namespace {

// Metodos HTTP/1.x, con el espacio que separa de la ruta (evita casar texto que solo empiece por "GET").
const char* const kMethods[] = {"GET ", "POST ", "PUT ", "DELETE ", "HEAD ", "OPTIONS ", "PATCH ", "TRACE "};

bool matchAt(const char* p, size_t n, size_t i, const char* s) {
  size_t l = std::strlen(s);
  return i + l <= n && std::memcmp(p + i, s, l) == 0;
}

bool methodAt(const char* p, size_t n, size_t i) {
  for (const char* m : kMethods)
    if (matchAt(p, n, i, m)) return true;
  return false;
}

// Primer byte no-espacio (JSON suele venir tras saltos/espacios).
size_t firstNonSpace(const char* p, size_t n) {
  size_t i = 0;
  while (i < n && (p[i] == ' ' || p[i] == '\r' || p[i] == '\n' || p[i] == '\t')) i++;
  return i;
}

// true si `s` aparece en los primeros `cap` bytes de `p`.
bool has(const char* p, size_t cap, const char* s) {
  size_t l = std::strlen(s);
  for (size_t i = 0; i + l <= cap; i++)
    if (std::memcmp(p + i, s, l) == 0) return true;
  return false;
}

}  // namespace

// Ventana de inspeccion: el inicio (linea de peticion/estado HTTP, o apertura de un JSON) cabe de sobra en 512 bytes.
bool looksLikeHttp(const char* p, size_t n) {
  if (!p || n < 12) return false;
  size_t cap = n < 512 ? n : 512;

  // Respuesta HTTP/1 o un cliente que arma texto HTTP/1 (la version aparece en la linea).
  for (size_t i = 0; i + 6 <= cap; i++)
    if (std::memcmp(p + i, "HTTP/1", 6) == 0) return true;

  // Linea de peticion al inicio o tras un salto de linea (headers movidos en bloque).
  if (methodAt(p, n, 0)) return true;
  for (size_t i = 1; i < cap; i++)
    if (p[i - 1] == '\n' && methodAt(p, n, i)) return true;

  // Cuerpo JSON (lo que un cliente HTTP/2 mueve en claro: application/json). Apertura `{"` o `[{` tras espacios.
  size_t s = firstNonSpace(p, cap);
  if (s + 2 <= n && (matchAt(p, n, s, "{\"") || matchAt(p, n, s, "[{"))) return true;

  return false;
}

bool looksLikeP2P(const char* p, size_t n) {
  if (!p || n < 8) return false;
  size_t cap = n < 512 ? n : 512;
  // Marcas del transporte P2P y de la reproduccion (media/stream): especificas, no casan un request del portal.
  //  - P2P: peer_id/center_ip/topic:file, host *.peer.
  //  - media/stream: play_url/mem:// (proxy local), media_prepared, y los content-type de segmento/playlist.
  static const char* const kMarks[] = {
      "\"peer_id\"", "\"center_ip\"", "\"topic\":\"file\"", ".peer",
      "\"play_url\"", "mem://", "media_prepared", "video/MP2T", "mpegurl"};
  for (const char* m : kMarks)
    if (has(p, cap, m)) return true;
  return false;
}

bool httpOutgoing(const char* p, size_t n) {
  // Respuesta = entrante; peticion y, a falta de linea de estado, un JSON suelto = saliente (heuristica).
  for (size_t i = 0; i + 9 <= (n < 64 ? n : 64); i++)
    if (std::memcmp(p + i, "HTTP/1", 6) == 0 && p[i + 6] == '.' ) {
      // "HTTP/1.x NNN" (linea de estado) = respuesta; "... HTTP/1.x\r\n" (fin de linea de peticion) = saliente.
      size_t j = i + 9;
      return !(j < n && p[j] >= '0' && p[j] <= '9');
    }
  // Response-envelope del portal (HTTP/2): el claro es un JSON con status+headers DENTRO -> es una respuesta (entrante),
  // aunque no tenga linea de estado HTTP/1. Sin esto, un JSON suelto se marcaria como saliente por defecto.
  // Sus claves van en orden alfabetico (body, data, err, headers, session, status): empieza por {"body": y ese cuerpo
  // mide KB en las vistas reales, asi que status/headers caen fuera de la ventana -> se reconoce por el prefijo. Igual el
  // cuerpo suelto ya descifrado ({"returnCode":...}). El request-envelope empieza por {"apkVersion": (saliente).
  size_t s = firstNonSpace(p, n);
  if (matchAt(p, n, s, "{\"body\":") || matchAt(p, n, s, "{\"returnCode\":")) return false;
  size_t cap = n < 512 ? n : 512;
  if (has(p, cap, "\"status\":\"") && has(p, cap, "\"headers\":\"")) return false;
  return true;
}

}  // namespace insp
