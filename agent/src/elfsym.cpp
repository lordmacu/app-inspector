#include "elfsym.h"
#include <cstring>

#include "nativehookspec.h"  // moduleMatches (basename o sufijo de ruta), compartido con native-hook/find/read

namespace insp {
namespace {

uint32_t gnuHash(const char* s) {
  uint32_t h = 5381;
  for (; *s; s++) h = h * 33 + static_cast<unsigned char>(*s);
  return h;
}

bool usable(const ElfW(Sym)* s) { return s->st_shndx != SHN_UNDEF && s->st_value != 0; }

}  // namespace

void* elfLookup(uintptr_t bias, const ElfW(Phdr)* ph, int phnum, const char* name, unsigned char* info) {
  if (!ph || !name) return nullptr;
  const ElfW(Dyn)* dyn = nullptr;
  for (int i = 0; i < phnum; i++)
    if (ph[i].p_type == PT_DYNAMIC) { dyn = reinterpret_cast<const ElfW(Dyn)*>(bias + ph[i].p_vaddr); break; }
  if (!dyn) return nullptr;
  uintptr_t symtab = 0, strtab = 0, gnu = 0, sysv = 0;
  for (; dyn->d_tag != DT_NULL; dyn++) {
    switch (dyn->d_tag) {
      case DT_SYMTAB: symtab = dyn->d_un.d_ptr; break;
      case DT_STRTAB: strtab = dyn->d_un.d_ptr; break;
      case DT_GNU_HASH: gnu = dyn->d_un.d_ptr; break;
      case DT_HASH: sysv = dyn->d_un.d_ptr; break;
    }
  }
  if (!symtab || !strtab || (!gnu && !sysv)) return nullptr;
  // d_ptr es vaddr (bionic no lo reescribe); si ya viene absoluto (>= bias) se usa tal cual.
  auto fix = [bias](uintptr_t p) { return p >= bias && bias != 0 ? p : bias + p; };
  const ElfW(Sym)* syms = reinterpret_cast<const ElfW(Sym)*>(fix(symtab));
  const char* strs = reinterpret_cast<const char*>(fix(strtab));
  auto sym = [&](const ElfW(Sym)* s) -> void* {
    if (info) *info = s->st_info;
    return reinterpret_cast<void*>(bias + s->st_value);
  };
  if (gnu) {
    const uint32_t* h = reinterpret_cast<const uint32_t*>(fix(gnu));
    uint32_t nbuckets = h[0], symoffset = h[1], bloomSize = h[2];
    if (nbuckets == 0) return nullptr;
    const uint32_t* buckets = h + 4 + bloomSize * (sizeof(ElfW(Addr)) / 4);
    const uint32_t* chain = buckets + nbuckets;
    uint32_t hash = gnuHash(name);
    uint32_t idx = buckets[hash % nbuckets];
    if (idx < symoffset) return nullptr;
    for (;; idx++) {
      uint32_t ch = chain[idx - symoffset];
      const ElfW(Sym)* s = syms + idx;
      if ((ch | 1) == (hash | 1) && usable(s) && std::strcmp(strs + s->st_name, name) == 0) return sym(s);
      if (ch & 1) break;
    }
    return nullptr;
  }
  const uint32_t* h = reinterpret_cast<const uint32_t*>(fix(sysv));
  for (uint32_t i = 0; i < h[1]; i++)  // nchain = numero de simbolos
    if (usable(syms + i) && std::strcmp(strs + syms[i].st_name, name) == 0) return sym(syms + i);
  return nullptr;
}

namespace {
struct Find { const char* module; const char* sym; char* path; void* res; };
}

void* elfFindLoaded(const char* module, const char* sym, char* outPath) {
  Find f{module, sym, outPath, nullptr};
  // El callback solo calcula (corre con el lock del linker): nada de hooks aqui.
  dl_iterate_phdr([](dl_phdr_info* i, size_t, void* d) -> int {
    Find* f = static_cast<Find*>(d);
    if (!i->dlpi_name || !std::strstr(i->dlpi_name, f->module)) return 0;
    void* a = elfLookup(i->dlpi_addr, i->dlpi_phdr, i->dlpi_phnum, f->sym);
    if (!a) return 0;
    f->res = a;
    if (f->path) { std::strncpy(f->path, i->dlpi_name, 255); f->path[255] = '\0'; }
    return 1;
  }, &f);
  return f.res;
}

bool sameLibDir(const char* a, const char* b) {
  const char* sa = a ? std::strrchr(a, '/') : nullptr;
  const char* sb = b ? std::strrchr(b, '/') : nullptr;
  return sa && sb && sa - a == sb - b && std::strncmp(a, b, static_cast<size_t>(sa - a)) == 0;
}

ModuleSym elfModuleSymbol(const char* module, const char* sym) {
  struct Ctx { const char* module; const char* sym; ModuleSym r; } c{module, sym, {}};
  // El callback solo calcula (corre con el lock del linker).
  dl_iterate_phdr([](dl_phdr_info* i, size_t, void* d) -> int {
    try {  // con el lock del linker tomado: nada de excepciones que escapen de la alloc
      Ctx* c = static_cast<Ctx*>(d);
      const char* name = i->dlpi_name ? i->dlpi_name : "";
      if (!moduleMatches(name, c->module)) return 0;  // basename exacto, o sufijo de ruta si el spec trae '/'
      c->r.mods++;
      unsigned char info = 0;
      void* a = elfLookup(i->dlpi_addr, i->dlpi_phdr, i->dlpi_phnum, c->sym, &info);
      if (!a) return 0;
      if (ELF64_ST_TYPE(info) == STT_GNU_IFUNC) { c->r.ifunc = true; return 0; }
      uintptr_t v = reinterpret_cast<uintptr_t>(a);
      for (uintptr_t x : c->r.addrs) if (x == v) return 0;
      c->r.addrs.push_back(v);
      return 0;
    } catch (...) { return 1; }
  }, &c);
  return c.r;
}

}  // namespace insp
