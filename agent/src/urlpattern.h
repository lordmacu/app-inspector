#pragma once
#include <string_view>

namespace insp {

// Patrones de URL de las reglas de red (fase 7, Task 5). '*' = cualquier secuencia (tambien vacia); la comparacion es
// completa (anclada) y el host no distingue mayusculas (el resto si). Con "://" en el patron, la autoridad se compara
// aparte: un '*' ahi no cruza a la ruta. Casos compartidos con Kotlin (intervene/UrlPattern.kt):
// agent/test/data/urlpatterns.txt. Puro, sin asignaciones salvo la pila.
//
// Excepcion: si la autoridad del patron es lo ultimo y termina en '*' (p. ej. "https://*" o "https://*.ejemplo.com*"), ese
// '*' final tambien toma la ruta (el patron no tiene parte de ruta). Esquema distingue mayusculas. Un patron SIN "://" (p. ej.
// "*/config") puede cruzar de host: la UI debe avisar o anteponer el esquema.
// Costo: O(patron x URL) en el hilo de la app: el patron lo acota parseIvCmd (512 bytes) y una URL de mas de kMaxMatchUrl
// (8 KiB) NO coincide con nada (sin respuesta falsa).
constexpr size_t kMaxMatchUrl = 8 * 1024;
bool urlMatches(std::string_view pattern, std::string_view url);

// Contrato de hostPort (T5): la misma forma que la autoridad de la URL que arma el sniffer: IPv6 entre corchetes y con el
// puerto cuando se conoce (sin puerto, un patron con puerto comodin no coincide).
// true si alguna URL con ese host (hostPort = "host:puerto" o "host") puede coincidir con el patron. Es exacto en la
// autoridad del patron (el '*' de la autoridad no cruza a la ruta, igual que en urlMatches) y conservador solo cuando el
// patron no trae "://" (el '*' inicial puede ser cualquier cosa) o cuando falta el puerto en un lado. Lo usa la degradacion de h2.
bool patternMayMatchHost(std::string_view pattern, std::string_view hostPort);

}  // namespace insp
