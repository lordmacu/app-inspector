#pragma once
#include <cstddef>
#include <cstdint>
#include <vector>

namespace insp {

// Parte pura de buscar una clase por firma entre classloaders (sin JNI). Cada candidata trae el id de su classloader
// (cualquier identidad estable: handle, tag; 0 = arranque). `appLoader` = el de la app.
enum class PickKind { Found, NotFound, Ambiguous };
struct Pick { PickKind kind; size_t index; };  // index valido solo con Found

// 0 candidatas -> NotFound; 1 -> esa; varias: exactamente una del appLoader -> esa; si no (ninguna o dos o mas) -> Ambiguous.
Pick pickClass(const std::vector<uint64_t>& loaders, uint64_t appLoader);

}  // namespace insp
