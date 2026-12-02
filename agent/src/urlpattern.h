#pragma once
#include <string_view>

namespace insp {

// Patrones de URL de las reglas de red (fase 7, Task 5). '*' = cualquier secuencia (tambien vacia); la comparacion es
// completa (anclada) y el host no distingue mayusculas (el resto si). Con "://" en el patron, la autoridad se compara
// aparte: un '*' ahi no cruza a la ruta. Casos compartidos con Kotlin (intervene/UrlPattern.kt):
// agent/test/data/urlpatterns.txt. Puro, sin asignaciones salvo la pila.
bool urlMatches(std::string_view pattern, std::string_view url);

// true si alguna URL con ese host (hostPort = "host:puerto" o "host") puede coincidir con el patron. Es exacto en la
// autoridad del patron (el '*' de la autoridad no cruza a la ruta, igual que en urlMatches) y conservador solo cuando el
// patron no trae "://" (el '*' inicial puede ser cualquier cosa) o cuando falta el puerto en un lado. Lo usa la degradacion de h2.
bool patternMayMatchHost(std::string_view pattern, std::string_view hostPort);

}  // namespace insp
