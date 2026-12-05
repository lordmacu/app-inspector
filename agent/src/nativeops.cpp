#include "nativeops.h"

#include <link.h>

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <sys/uio.h>
#include <unistd.h>

#include "emitter.h"
#include "memthread.h"
#include "nativehookspec.h"  // moduleMatches (basename o sufijo de ruta)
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

using Region = AddrRange;

// Regiones 'r' de maps (sin parsear permisos de otra forma que rangeReadable): lo-hi perms.
std::vector<Region> readableRegions(const std::string& maps) {
  std::vector<Region> out;
  size_t pos = 0;
  while (pos < maps.size()) {
    size_t eol = maps.find('\n', pos);
    if (eol == std::string::npos) eol = maps.size();
    unsigned long long lo = 0, hi = 0;
    char perms[8] = {0};
    if (sscanf(maps.c_str() + pos, "%llx-%llx %7s", &lo, &hi, perms) == 3 && perms[0] == 'r' && hi > lo) out.push_back({lo, hi});
    pos = eol + 1;
  }
  return out;
}

// Copia segura: process_vm_readv devuelve error (no SIGSEGV) si la memoria desaparecio a mitad.
bool safeRead(uint64_t addr, void* dst, size_t n) {
  iovec l{dst, n}, r{reinterpret_cast<void*>(static_cast<uintptr_t>(addr)), n};
  return process_vm_readv(getpid(), &l, 1, &r, 1, 0) == static_cast<ssize_t>(n);
}

uint64_t nowMs() {
  timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return static_cast<uint64_t>(ts.tv_sec) * 1000 + ts.tv_nsec / 1000000;
}

constexpr uint64_t kFindMaxMs = 15000;  // el tope de bytes (512 MiB) es el default de nativeFindInto
constexpr size_t kFindChunk = 1 << 20, kFindCtx = 16;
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
  // process_vm_readv y no memcpy: maps puede cambiar tras el chequeo, un mmap de archivo pasado el EOF da SIGBUS y MTE falla por tag
  if (!safeRead(addr, buf.data(), c.max)) { rep.status(6, 0, 0, "rango no legible: la lectura falló (¿se desmapeó o es un archivo más corto?)"); return; }
  std::vector<uint8_t> f;
  f.reserve(c.max + 32);
  WireWriter w(f);
  writeNativeBytes(w, c.reqId, addr, buf.data(), c.max);
  rep.final(f);
}

void nativeFind(const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  nativeFindInto(c, rep);
}

void nativeFindInto(const MemCmd& c, MemReply& rep, uint64_t maxBytes) {
  const std::string& pat = c.pattern;
  if (pat.empty() || pat.size() > 256) { rep.status(6, 0, 0, "patrón fuera de rango (1..256 bytes)"); return; }
  uint32_t maxHits = std::min<uint32_t>(c.max ? c.max : 100, kNativeFindMaxHits);

  std::vector<Region> regions = readableRegions(readMaps());
  if (!c.classSig.empty()) {  // acotar a las regiones que caen dentro de los PT_LOAD del modulo
    std::vector<NativeModule> mods, mine;
    dl_iterate_phdr(collect, &mods);
    for (const NativeModule& m : mods) if (moduleMatches(m.path, c.classSig)) mine.push_back(m);  // basename o sufijo de ruta
    if (mine.empty()) { rep.status(6, 0, 0, "módulo no cargado: " + c.classSig); return; }
    std::vector<Region> in;
    for (const Region& r : regions)
      for (const NativeModule& m : mine) if (r.lo >= m.base && r.lo < m.base + m.size) { in.push_back(r); break; }
    regions.swap(in);
  }

  // `after` solo limita donde EMPIEZAN las coincidencias; el contexto previo se limita por from y por la region
  const std::vector<Region> full = clipRegions(regions, c.addrFrom, c.addrTo, 0);
  regions = clipRegions(regions, c.addrFrom, c.addrTo, c.addrAfter);

  std::vector<NativeHit> hits;
  // resume = donde seguir; si se recorre todo queda en el final del rango (to, o el fin de la ultima region)
  uint64_t scanned = 0, t0 = nowMs(), resume = c.addrTo ? c.addrTo : regions.empty() ? std::max(c.addrFrom, c.addrAfter) : regions.back().hi;
  bool truncated = false;
  std::vector<char> buf;
  for (const Region& r : regions) {
    for (uint64_t at = r.lo; at < r.hi && !truncated;) {
      if (scanned >= maxBytes || nowMs() - t0 > kFindMaxMs) { truncated = true; resume = at; break; }
      size_t n = static_cast<size_t>(std::min<uint64_t>(kFindChunk, r.hi - at));  // nunca cruza el final de la region
      buf.resize(n);
      if (!safeRead(at, buf.data(), n)) break;  // la region desaparecio o no se deja leer: se abandona solo esa region
      scanned += n;
      for (size_t off : findInBuffer(std::string_view(buf.data(), n), pat)) {
        uint64_t a = at + off;
        if (isScanSelfHit(a, pat.data(), buf.data(), buf.size())) continue;  // copia del patron o del bufer de escaneo
        if (hits.size() >= maxHits) { truncated = true; resume = a; break; }  // el hit no entra: se reanuda en el (se re-encuentra)
        uint64_t rlo = r.lo;
        for (const Region& fr : full) if (a >= fr.lo && a < fr.hi) { rlo = fr.lo; break; }
        const uint64_t back = std::min<uint64_t>(kFindCtx, 255 - std::min<size_t>(pat.size(), 255));  // el largo viaja como u8: la coincidencia entra entera
        uint64_t lo = std::max<uint64_t>(rlo, a >= back ? a - back : 0), hi = std::min<uint64_t>({r.hi, a + pat.size() + kFindCtx, lo + 255});  // el largo viaja como u8
        NativeHit h{a, static_cast<uint8_t>(a - lo), std::vector<uint8_t>(hi - lo)};
        if (!safeRead(lo, h.ctx.data(), h.ctx.size())) { h.ctx.clear(); h.patOff = 0; }
        hits.push_back(std::move(h));
      }
      if (n == r.hi - at) break;
      at += n - (pat.size() - 1);  // solapa pat-1 bytes para no perder un patron partido entre trozos
    }
    if (truncated) break;
  }
  std::vector<uint8_t> f;
  WireWriter w(f);
  writeNativeHits(w, c.reqId, truncated, scanned, hits, resume);
  rep.final(f);
}

}  // namespace insp
