#pragma once
#include <link.h>
#include <cstdint>

namespace insp {

// Busca un simbolo exportado (.dynsym) en un modulo YA MAPEADO, leyendo su PT_DYNAMIC de memoria (sin dlsym ni archivo:
// ignora los namespaces del linker). bias = dlpi_addr. Devuelve la direccion en runtime o nullptr. Usa DT_GNU_HASH o DT_HASH.
void* elfLookup(uintptr_t bias, const ElfW(Phdr)* ph, int phnum, const char* name);

// Primer modulo cargado cuyo nombre (ruta completa) contiene `module` y exporta `sym`. outPath (opcional, >=256 B) recibe la ruta.
void* elfFindLoaded(const char* module, const char* sym, char* outPath = nullptr);

}  // namespace insp
