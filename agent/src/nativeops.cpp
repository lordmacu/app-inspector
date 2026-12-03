#include "nativeops.h"

#include <link.h>

#include <cstdio>
#include <cstring>

#include "emitter.h"
#include "memthread.h"
#include "nativemem.h"

namespace insp {

namespace {
int collect(dl_phdr_info* info, size_t, void* arg) {
  auto* out = static_cast<std::vector<NativeModule>*>(arg);
  uint64_t lo = UINT64_MAX, hi = 0;
  for (int i = 0; i < info->dlpi_phnum; i++) {
    const ElfW(Phdr)& ph = info->dlpi_phdr[i];
    if (ph.p_type != PT_LOAD) continue;
    lo = std::min<uint64_t>(lo, ph.p_vaddr);
    hi = std::max<uint64_t>(hi, ph.p_vaddr + ph.p_memsz);
  }
  if (lo == UINT64_MAX) return 0;
  std::string path = info->dlpi_name ? info->dlpi_name : "";
  size_t s = path.rfind('/');
  out->push_back({s == std::string::npos ? path : path.substr(s + 1), path, info->dlpi_addr + lo, hi - lo});
  return 0;
}

std::string readMaps() {
  std::string maps;
  if (FILE* f = fopen("/proc/self/maps", "r")) {
    char buf[8192];
    size_t n;
    while ((n = fread(buf, 1, sizeof buf, f)) > 0 && maps.size() < (8u << 20)) maps.append(buf, n);
    fclose(f);
  }
  return maps;
}
}  // namespace

void nativeModules(const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  std::vector<NativeModule> mods;
  dl_iterate_phdr(collect, &mods);
  std::vector<uint8_t> f;
  WireWriter w(f);
  writeModules(w, c.reqId, mods, kMemReplyMaxBytes);
  rep.final(f);
}

void nativeRead(const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  uint64_t addr = c.handle;
  if (c.max == 0 || c.max > kNativeReadMax) { rep.status(6, 0, 0, "largo fuera de rango (1..65536)"); return; }
  // Se valida contra maps JUSTO antes de copiar; un rango no mapeado/legible nunca se toca.
  if (!rangeReadable(readMaps(), addr, c.max)) { rep.status(6, 0, 0, "rango no legible: no cae entero en una región mapeada con permiso de lectura"); return; }
  std::vector<uint8_t> buf(c.max);
  std::memcpy(buf.data(), reinterpret_cast<const void*>(static_cast<uintptr_t>(addr)), c.max);
  std::vector<uint8_t> f;
  f.reserve(c.max + 32);
  WireWriter w(f);
  writeNativeBytes(w, c.reqId, addr, buf.data(), c.max);
  rep.final(f);
}

}  // namespace insp
