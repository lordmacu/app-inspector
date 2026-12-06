#include "dexdump.h"

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <sys/uio.h>
#include <unistd.h>

#include "memthread.h"
#include "nativemem.h"

namespace insp {

namespace {
constexpr uint64_t kScanMaxMs = 15000;
constexpr size_t kChunk = 1 << 20, kHdr = 0x70;
constexpr uint32_t kMaxDex = 64u << 20;

bool safeRead(uint64_t addr, void* dst, size_t n) {
  iovec l{dst, n}, r{reinterpret_cast<void*>(static_cast<uintptr_t>(addr)), n};
  return process_vm_readv(getpid(), &l, 1, &r, 1, 0) == static_cast<ssize_t>(n);
}
uint64_t nowMs() {
  timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return static_cast<uint64_t>(ts.tv_sec) * 1000 + ts.tv_nsec / 1000000;
}
uint32_t le32(const uint8_t* p) { return p[0] | p[1] << 8 | p[2] << 16 | static_cast<uint32_t>(p[3]) << 24; }
bool endsWith(std::string_view s, std::string_view e) { return s.size() >= e.size() && s.substr(s.size() - e.size()) == e; }

// [addr, addr+len) cabe en regiones legibles contiguas (regions ordenadas, sin recortar).
bool covered(const std::vector<MapRegion>& rs, uint64_t addr, uint64_t len) {
  uint64_t cur = addr, end = addr + len;
  while (cur < end) {
    auto it = std::find_if(rs.begin(), rs.end(), [&](const MapRegion& r) { return cur >= r.lo && cur < r.hi; });
    if (it == rs.end()) return false;
    cur = it->hi;
  }
  return true;
}

// Tamano de cabecera por formato: dex 035..040 = 0x70, dex 041 = 0x78 (container), cdex = 0x88.
size_t headerSizeFor(uint8_t ver) { return ver == 0 ? 0x88 : ver >= 41 ? 0x78 : kHdr; }

// Version por el magic (cdex = 0; dex 035..041); false si el magic no es de un formato conocido.
bool magicVer(const uint8_t* h, uint8_t& ver) {
  if (std::memcmp(h, "cdex", 4) == 0) { ver = 0; return true; }
  if (std::memcmp(h, "dex\n", 4) != 0 || h[4] != '0' || h[5] < '3' || h[5] > '4' || h[6] < '0' || h[6] > '9' || h[7] != 0) return false;
  ver = static_cast<uint8_t>((h[4] - '0') * 100 + (h[5] - '0') * 10 + (h[6] - '0'));
  return ver >= 35 && ver <= 41;
}

// h = cabecera completa del formato (hdr bytes). size = lo que se baja (dex 041: el CONTENEDOR entero, container_size;
// los offsets de un 041 son relativos a su inicio y pueden apuntar a datos compartidos mas alla del file_size de un header);
// fsize = file_size de este header (el adler32 lo cubre). Un 041 con header_offset != 0 no es el inicio del contenedor: se descarta.
bool headerOk(const uint8_t* h, uint8_t ver, uint32_t& size, uint32_t& fsize) {
  const size_t hdr = headerSizeFor(ver);
  fsize = le32(h + 32);
  size = fsize;
  uint32_t lim = fsize;
  if (ver >= 41) {
    size = le32(h + 0x70);
    if (le32(h + 0x74) != 0 || size < fsize) return false;
    lim = size;
  }
  return le32(h + 36) == hdr && le32(h + 40) == 0x12345678 && fsize >= hdr && size <= kMaxDex &&
         le32(h + 52) < lim && le32(h + 60) < lim && le32(h + 100) < lim;
}

// adler32 de [addr+12, addr+size) leido por trozos; false si no se puede leer entero.
bool checksumMatches(uint64_t addr, uint32_t size, uint32_t want) {
  uint32_t a = 1, b = 0;
  std::vector<uint8_t> buf(64 * 1024);
  for (uint64_t off = 12; off < size;) {
    size_t n = static_cast<size_t>(std::min<uint64_t>(buf.size(), size - off));
    if (!safeRead(addr + off, buf.data(), n)) return false;
    for (size_t i = 0; i < n; i++) { a = (a + buf[i]) % 65521; b = (b + a) % 65521; }
    off += n;
  }
  return (b << 16 | a) == want;
}

struct DexHit { uint64_t addr; uint32_t size; uint8_t ver, flags; std::string region; };
}  // namespace

std::vector<MapRegion> parseReadableMaps(std::string_view maps) {
  std::vector<MapRegion> out;
  size_t pos = 0;
  while (pos < maps.size()) {
    size_t eol = maps.find('\n', pos);
    if (eol == std::string_view::npos) eol = maps.size();
    std::string line(maps.substr(pos, eol - pos));
    pos = eol + 1;
    unsigned long long lo = 0, hi = 0;
    char perms[8] = {0};
    int at = 0;
    if (sscanf(line.c_str(), "%llx-%llx %7s %*s %*s %*s %n", &lo, &hi, perms, &at) < 3 || perms[0] != 'r' || hi <= lo) continue;
    std::string path = at > 0 && static_cast<size_t>(at) <= line.size() ? line.substr(at) : "";
    while (!path.empty() && (path.back() == ' ' || path.back() == '\r')) path.pop_back();
    out.push_back({lo, hi, path});
  }
  return out;
}

bool isDiskDuplicate(std::string_view p) {
  for (std::string_view pre : {"/system", "/apex", "/vendor", "/product"}) if (p.rfind(pre, 0) == 0) return true;
  for (std::string_view suf : {".apk", ".oat", ".odex", ".vdex", ".art"}) if (endsWith(p, suf)) return true;
  return false;
}

void dexScan(const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  dexScanInto(c, rep);
}

void dexScanInto(const MemCmd& c, MemReply& rep, uint64_t maxBytes) {
  std::string maps;
  if (FILE* f = fopen("/proc/self/maps", "r")) {
    char b[8192];
    size_t n;
    while ((n = fread(b, 1, sizeof b, f)) > 0 && maps.size() < (8u << 20)) maps.append(b, n);
    fclose(f);
  }
  const std::vector<MapRegion> all = parseReadableMaps(maps);
  const uint32_t maxHits = std::min<uint32_t>(c.max ? c.max : 64, 64);

  std::vector<DexHit> hits;
  uint64_t scanned = 0, t0 = nowMs(), skipUntil = 0, resume = c.addrTo;
  bool truncated = false;
  std::vector<char> buf;
  // candidato en `a` (region m): true si hay que cortar (truncated ya puesto)
  auto tryCand = [&](uint64_t a, const MapRegion& m, const void*) -> bool {
    if (a < skipUntil || isScanSelfHit(a, nullptr, buf.data(), buf.size())) return false;  // dentro del dex anterior / bufer propio
    uint8_t h[0x88], ver = 0;
    uint32_t size = 0, fsize = 0;
    if (!safeRead(a, h, kHdr) || !magicVer(h, ver)) return false;
    const size_t hdr = headerSizeFor(ver);
    if (hdr > kHdr && !safeRead(a + kHdr, h + kHdr, hdr - kHdr)) return false;
    if (!headerOk(h, ver, size, fsize) || !covered(all, a, size)) return false;
    if (hits.size() >= maxHits) { truncated = true; resume = a; return true; }
    uint8_t fl = (checksumMatches(a, fsize, le32(h + 8)) ? 1 : 0) | (!m.path.empty() && m.path[0] == '/' ? 2 : 0);
    hits.push_back({a, size, ver, fl, m.path.substr(0, 255)});
    skipUntil = a + size;
    return false;
  };
  for (const MapRegion& m : all) {
    if (!c.all && isDiskDuplicate(m.path)) continue;
    for (const AddrRange& r : clipRegions({{m.lo, m.hi}}, c.addrFrom, c.addrTo, 0)) {
      resume = r.hi;
      for (uint64_t at = r.lo; at < r.hi && !truncated;) {
        if (scanned >= maxBytes || nowMs() - t0 > kScanMaxMs) { truncated = true; resume = at; break; }
        size_t n = static_cast<size_t>(std::min<uint64_t>(kChunk, r.hi - at));
        buf.resize(n);
        if (!safeRead(at, buf.data(), n)) break;  // la region desaparecio: se abandona solo esa
        scanned += n;
        std::vector<size_t> offs = findInBuffer(std::string_view(buf.data(), n), "dex\n0");
        for (size_t o : findInBuffer(std::string_view(buf.data(), n), "cdex0")) offs.push_back(o);
        std::sort(offs.begin(), offs.end());
        for (size_t off : offs) if (tryCand(at + off, m, nullptr)) break;
        if (truncated) break;
        if (n == r.hi - at) break;
        at += n - 4;  // solapa 4 bytes: un magic de 5 partido entre trozos
      }
      if (truncated) break;
      // un magic de 5 bytes que empieza en los ultimos 4 de la region sigue en el mapping contiguo: no cabe en ningun bufer
      for (uint64_t a = r.hi >= r.lo + 4 ? r.hi - 4 : r.lo; a < r.hi && !truncated; a++) {
        uint8_t mg[5];
        if (a >= skipUntil && safeRead(a, mg, 5) && (std::memcmp(mg, "dex\n0", 5) == 0 || std::memcmp(mg, "cdex0", 5) == 0)) tryCand(a, m, nullptr);
      }
    }
    if (truncated) break;
  }
  if (!truncated && c.addrTo) resume = c.addrTo;  // recorrido entero: el final pedido, aunque acabe en un hueco
  std::vector<uint8_t> f;
  WireWriter w(f);
  w.begin(MSG_DEX_HITS); w.u32(rep.reqId()); w.u8(truncated ? 1 : 0); w.u64(scanned); w.u64(resume);
  w.u16(static_cast<uint16_t>(hits.size()));
  for (const DexHit& x : hits) { w.u64(x.addr); w.u32(x.size); w.u8(x.ver); w.u8(x.flags); w.str(x.region); }
  w.end();
  rep.final(f);
}

}  // namespace insp
