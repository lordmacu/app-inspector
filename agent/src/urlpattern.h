#pragma once
#include <string_view>

namespace insp {

// Patrones de URL de las reglas de red (fase 7, Task 5). '*' = cualquier secuencia (tambien vacia); la comparacion es
// completa (anclada) y el host no distingue mayusculas (el resto si). Casos compartidos con Kotlin (intervene/UrlPattern.kt):
// agent/test/data/urlpatterns.txt. Puro, sin asignaciones salvo la pila.
bool urlMatches(std::string_view pattern, std::string_view url);

// true si alguna URL con ese host (hostPort = "host:puerto" o "host") puede coincidir con el patron. Sobreaproxima a
// proposito: un falso positivo solo degrada ALPN de mas. Lo usa la degradacion de h2.
bool patternMayMatchHost(std::string_view pattern, std::string_view hostPort);

}  // namespace insp
