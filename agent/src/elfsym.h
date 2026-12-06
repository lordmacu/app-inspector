#pragma once
#include <link.h>
#include <cstdint>
#include <vector>

namespace insp {

// Busca un simbolo exportado (.dynsym) en un modulo YA MAPEADO, leyendo su PT_DYNAMIC de memoria (sin dlsym ni archivo:
// ignora los namespaces del linker). bias = dlpi_addr. Devuelve la direccion en runtime o nullptr. Usa DT_GNU_HASH o DT_HASH.
// info (opcional) recibe st_info del simbolo (ELF_ST_TYPE: STT_FUNC, STT_GNU_IFUNC...).
void* elfLookup(uintptr_t bias, const ElfW(Phdr)* ph, int phnum, const char* name, unsigned char* info = nullptr);

// Primer modulo cargado cuyo nombre (ruta completa) contiene `module` y exporta `sym`. outPath (opcional, >=256 B) recibe la ruta.
void* elfFindLoaded(const char* module, const char* sym, char* outPath = nullptr);

// true si las dos rutas de modulo estan en el mismo directorio (lo que va antes del ultimo '/'); sin '/' -> false.
bool sameLibDir(const char* a, const char* b);

// `sym` exportado por los modulos cargados cuyo basename es exactamente `module` (como native-find/native-hook; una lib
// dentro del APK cuenta por su nombre). mods = modulos con ese nombre; addrs = direcciones distintas; ifunc = alguno lo
// exporta como STT_GNU_IFUNC (su valor es el resolver, no la funcion: no va en addrs).
struct ModuleSym {
  int mods = 0;
  std::vector<uintptr_t> addrs;
  bool ifunc = false;
};
ModuleSym elfModuleSymbol(const char* module, const char* sym);

}  // namespace insp
