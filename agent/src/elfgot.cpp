#include "elfgot.h"

#include <link.h>
#include <sys/mman.h>
#include <unistd.h>
#include <cstring>

namespace insp {
namespace {

// ELF64 arm64: los dos tipos de reloc que apuntan a un slot GOT de un simbolo importado.
#if defined(__x86_64__)  // solo el emulador de tests
constexpr uint32_t kJumpSlot = 7, kGlobDat = 6;  // R_X86_64_JUMP_SLOT / R_X86_64_GLOB_DAT
#else
constexpr uint32_t kJumpSlot = 1026;  // R_AARCH64_JUMP_SLOT (.rela.plt)
constexpr uint32_t kGlobDat = 1025;   // R_AARCH64_GLOB_DAT  (.rela.dyn)
#endif

// d_ptr de bionic es vaddr (no reescrito); si ya viene absoluto (>= bias) se usa tal cual. Igual que elfLookup.
uintptr_t fixPtr(uintptr_t bias, uintptr_t p) { return (bias != 0 && p >= bias) ? p : bias + p; }

// Escribe `val` en el slot GOT en `slot` haciendo su pagina escribible (RELRO puede haberla dejado solo-lectura).
bool writeSlot(void** slot, void* val, void** oldOut) {
  uintptr_t page = reinterpret_cast<uintptr_t>(slot) & ~(static_cast<uintptr_t>(getpagesize()) - 1);  // no 0xFFF fijo: hay paginas de 16 KiB
  size_t len = reinterpret_cast<uintptr_t>(slot) + sizeof(void*) - page;
  if (mprotect(reinterpret_cast<void*>(page), len, PROT_READ | PROT_WRITE) != 0) return false;
  if (oldOut) *oldOut = *slot;
  *slot = val;
  // shortcut: deja la pagina R|W en vez de restaurar su proteccion original. Si la .got.plt tenia binding perezoso
  // (no full-RELRO) volver a PROT_READ rompia la resolucion de otros simbolos de esa pagina; dejarla escribible no
  // rompe nada. Limite: pierde el endurecimiento RELRO de esa pagina (un anti-tamper que lo vigile lo notaria).
  // Mejorar leyendo la proteccion real en /proc/self/maps y restaurandola si alguna app lo necesita.
  return true;
}

// Recorre una tabla RELA [rela, rela+count) y reescribe cada slot cuyo simbolo se llame `sym`.
int patchRela(uintptr_t bias, const ElfW(Rela)* rela, size_t count, const ElfW(Sym)* syms, const char* strs,
              const char* sym, void* fake, void** oldOut) {
  int n = 0;
  for (size_t i = 0; i < count; i++) {
    uint32_t type = static_cast<uint32_t>(ELF64_R_TYPE(rela[i].r_info));
    if (type != kJumpSlot && type != kGlobDat) continue;
    uint32_t si = static_cast<uint32_t>(ELF64_R_SYM(rela[i].r_info));
    if (si == 0) continue;
    const char* name = strs + syms[si].st_name;
    if (std::strcmp(name, sym) != 0) continue;
    void** slot = reinterpret_cast<void**>(bias + rela[i].r_offset);
    if (writeSlot(slot, fake, n == 0 ? oldOut : nullptr)) n++;
  }
  return n;
}

struct Job {
  const char* module;
  const char* sym;
  void* fake;
  void** oldOut;
  int patched;
};

int onModule(dl_phdr_info* info, size_t, void* data) {
  Job* j = static_cast<Job*>(data);
  if (!info->dlpi_name || !std::strstr(info->dlpi_name, j->module)) return 0;  // sigue buscando

  const ElfW(Dyn)* dyn = nullptr;
  for (int i = 0; i < info->dlpi_phnum; i++)
    if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
      dyn = reinterpret_cast<const ElfW(Dyn)*>(info->dlpi_addr + info->dlpi_phdr[i].p_vaddr);
      break;
    }
  if (!dyn) return 1;  // este modulo no sirve; no hay otro con el mismo nombre que probar

  uintptr_t symtab = 0, strtab = 0, jmprel = 0, rela = 0;
  size_t pltrelsz = 0, relasz = 0;
  for (; dyn->d_tag != DT_NULL; dyn++) {
    switch (dyn->d_tag) {
      case DT_SYMTAB: symtab = dyn->d_un.d_ptr; break;
      case DT_STRTAB: strtab = dyn->d_un.d_ptr; break;
      case DT_JMPREL: jmprel = dyn->d_un.d_ptr; break;
      case DT_PLTRELSZ: pltrelsz = dyn->d_un.d_val; break;
      case DT_RELA: rela = dyn->d_un.d_ptr; break;
      case DT_RELASZ: relasz = dyn->d_un.d_val; break;
    }
  }
  if (!symtab || !strtab) return 1;
  uintptr_t bias = info->dlpi_addr;
  const ElfW(Sym)* syms = reinterpret_cast<const ElfW(Sym)*>(fixPtr(bias, symtab));
  const char* strs = reinterpret_cast<const char*>(fixPtr(bias, strtab));

  int n = 0;
  if (jmprel && pltrelsz)
    n += patchRela(bias, reinterpret_cast<const ElfW(Rela)*>(fixPtr(bias, jmprel)), pltrelsz / sizeof(ElfW(Rela)),
                   syms, strs, j->sym, j->fake, j->oldOut);
  if (rela && relasz)
    n += patchRela(bias, reinterpret_cast<const ElfW(Rela)*>(fixPtr(bias, rela)), relasz / sizeof(ElfW(Rela)),
                   syms, strs, j->sym, j->fake, n == 0 ? j->oldOut : nullptr);
  j->patched = n;
  return 1;  // modulo encontrado: parar (no hay dos con el mismo path)
}

}  // namespace

int elfGotHook(const char* module, const char* sym, void* fake, void** oldOut) {
  if (!module || !sym || !fake) return 0;
  Job j{module, sym, fake, oldOut, 0};
  dl_iterate_phdr(onModule, &j);
  return j.patched;
}

}  // namespace insp
