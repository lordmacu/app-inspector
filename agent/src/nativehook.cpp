#include "nativehook.h"

#include <android/log.h>
#include <link.h>
#include <sched.h>
#include <sys/uio.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "dobby.h"
#include "emitter.h"
#include "hooks.h"
#include "memthread.h"
#include "nativehookhw.h"
#include "nativehookspec.h"
#include "wire.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "inspector", __VA_ARGS__)

namespace insp {

namespace {

// El fake recibe x0..x7 por convencion AAPCS (truco sin asm): 8 uintptr_t = los 8 registros de argumentos de ARM64.
// Cubre casi toda funcion; x8..x30 NO se capturan (requeririan un trampolin en ensamblador). Ver docs/hooks-nativos.md.
using Fn8 = uintptr_t (*)(uintptr_t, uintptr_t, uintptr_t, uintptr_t, uintptr_t, uintptr_t, uintptr_t, uintptr_t);

enum class SlotKind : uint8_t { Inline, Hw };

// Ocho ranuras logicas: cada una es inline (Dobby) o hardware (nativehookhw). En las Hw solo se usan used/addr/wireId/dump/desc/hwSlot.
struct Slot {
  std::atomic<bool> used{false};
  SlotKind kind = SlotKind::Inline;
  int hwSlot = -1;  // indice en el motor de hardware (su propio reparto de ranuras)
  void* addr = nullptr;
  std::atomic<Fn8> orig{nullptr};  // DobbyHook lo escribe DESPUES de activar el parche: se espera a que aparezca
  uint16_t wireId = 0;
  std::vector<DumpReg> dump;
  std::string desc;
  std::atomic<uint64_t> hits{0};
  std::atomic<int> inflight{0};  // hilos entre la entrada al fake y la llamada al original (leen orig/dump/desc)
};

Slot gSlots[kNhookSlots];
std::atomic<int> gInstalled{0};
std::mutex gMu;  // SET/CLEAR/LIST (hilo de memoria); los fakes no lo toman

constexpr size_t kDumpCap = 16 * 1024;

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

// Lee n bytes de la propia memoria sin arriesgar un SIGSEGV (process_vm_readv devuelve -EFAULT en una pagina sin mapear).
// Devuelve cuantos copio.
size_t safeRead(uint64_t addr, uint8_t* out, size_t n) {
  if (n == 0) return 0;
  iovec local{out, n};
  iovec remote{reinterpret_cast<void*>(static_cast<uintptr_t>(addr)), n};
  ssize_t r = process_vm_readv(getpid(), &local, 1, &remote, 1, 0);
  return r > 0 ? static_cast<size_t>(r) : 0;
}

void appendHex(std::string& s, const uint8_t* p, size_t n) {
  static const char* h = "0123456789abcdef";
  for (size_t i = 0; i < n; i++) { s.push_back(h[p[i] >> 4]); s.push_back(h[p[i] & 0xF]); }
}

Fn8 waitOrig(Slot& s) {
  Fn8 f;
  while (!(f = s.orig.load(std::memory_order_acquire))) sched_yield();  // ventana minima: solo al instalar
  return f;
}

// Un evento por llamada: categoria "nhook", valor STRING con los registros pedidos (hex) y los bytes derefeados (hex).
void emitHit(Slot& s, const uintptr_t* a) {
  if (!nativeHookActive()) return;
  try {
    s.hits.fetch_add(1, std::memory_order_relaxed);
    std::string dump;
    uint8_t buf[kNhookMaxDeref];
    for (const DumpReg& dr : s.dump) {
      if (!dump.empty()) dump.push_back(' ');
      char reg[24];
      std::snprintf(reg, sizeof reg, "x%u=0x%llx", dr.reg, static_cast<unsigned long long>(a[dr.reg]));
      dump += reg;
      if (dr.bytes > 0) {
        size_t got = safeRead(a[dr.reg], buf, dr.bytes);
        dump += got ? "=[" : "=[?";
        appendHex(dump, buf, got);
        dump.push_back(']');
      }
    }
    LOGI("nhook#%u %s: %s", static_cast<unsigned>(s.wireId - kNativeHookWireBase), s.desc.c_str(), dump.c_str());
    std::vector<uint8_t>& f = hookFrameBuf();
    WireWriter w(f);
    w.begin(MSG_HOOK);
    w.u64(hookNowNanos());
    w.u32(static_cast<uint32_t>(gettid()));
    w.u16(s.wireId);
    w.u8(0);  // fase 0
    w.u64(static_cast<uint64_t>(reinterpret_cast<uintptr_t>(s.addr)));
    w.u8(1);  // un valor
    w.valueString(dump, kDumpCap);
    w.end();
    if (!emit(f.data(), f.size(), Channel::Hooks)) hooksNoteDrop(s.wireId);
    hookFrameDone();
  } catch (...) {
  }
}

// Despacho comun de los 8 fakes: emite el evento y llama al original con x0..x7 (truco AAPCS: los extra que la funcion
// real no use se ignoran; no hay argumentos en pila que limpiar para x0..x7).
uintptr_t dispatch(int slot, uintptr_t a0, uintptr_t a1, uintptr_t a2, uintptr_t a3, uintptr_t a4, uintptr_t a5,
                   uintptr_t a6, uintptr_t a7) {
  static thread_local bool tInHit;  // reentrada: el gancho sobre malloc/write/memcpy lo dispara el propio emitHit
  Slot& s = gSlots[slot];
  s.inflight.fetch_add(1, std::memory_order_acq_rel);
  Fn8 orig = waitOrig(s);
  if (!tInHit) {
    tInHit = true;
    const uintptr_t a[8] = {a0, a1, a2, a3, a4, a5, a6, a7};
    emitHit(s, a);
    tInHit = false;
  }
  s.inflight.fetch_sub(1, std::memory_order_acq_rel);
  return orig(a0, a1, a2, a3, a4, a5, a6, a7);
}

#define NHOOK_FAKE(n)                                                                                                \
  uintptr_t fake_##n(uintptr_t a0, uintptr_t a1, uintptr_t a2, uintptr_t a3, uintptr_t a4, uintptr_t a5,             \
                     uintptr_t a6, uintptr_t a7) {                                                                   \
    return dispatch(n, a0, a1, a2, a3, a4, a5, a6, a7);                                                              \
  }
NHOOK_FAKE(0) NHOOK_FAKE(1) NHOOK_FAKE(2) NHOOK_FAKE(3)
NHOOK_FAKE(4) NHOOK_FAKE(5) NHOOK_FAKE(6) NHOOK_FAKE(7)
#undef NHOOK_FAKE

void* const gFakes[kNhookSlots] = {
    reinterpret_cast<void*>(fake_0), reinterpret_cast<void*>(fake_1), reinterpret_cast<void*>(fake_2),
    reinterpret_cast<void*>(fake_3), reinterpret_cast<void*>(fake_4), reinterpret_cast<void*>(fake_5),
    reinterpret_cast<void*>(fake_6), reinterpret_cast<void*>(fake_7),
};

using Range = std::pair<uint64_t, uint64_t>;

// Rangos [lo,hi) de los PT_LOAD del modulo (por basename de dlpi_name, igual que native-find): maps no vale para
// libs dentro del APK (aparecen como base.apk).
std::vector<Range> moduleRanges(const std::string& module) {
  struct Ctx { const std::string* name; std::vector<Range> out; } ctx{&module, {}};
  dl_iterate_phdr(
      [](dl_phdr_info* info, size_t, void* arg) -> int {
        auto* c = static_cast<Ctx*>(arg);
        std::string path = info->dlpi_name ? info->dlpi_name : "";
        size_t s = path.rfind('/');
        if ((s == std::string::npos ? path : path.substr(s + 1)) != *c->name) return 0;
        uint64_t lo = UINT64_MAX, hi = 0;
        for (int i = 0; i < info->dlpi_phnum; i++) {
          const ElfW(Phdr)& ph = info->dlpi_phdr[i];
          if (ph.p_type != PT_LOAD) continue;
          lo = std::min<uint64_t>(lo, ph.p_vaddr);
          hi = std::max<uint64_t>(hi, ph.p_vaddr + ph.p_memsz);
        }
        if (lo != UINT64_MAX) c->out.emplace_back(info->dlpi_addr + lo, info->dlpi_addr + hi);
        return 0;
      },
      &ctx);
  return ctx.out;
}

uint64_t rangesBase(const std::vector<Range>& r) {
  uint64_t b = 0;
  for (auto& x : r) if (!b || x.first < b) b = x.first;
  return b;
}

// Direcciones donde casa el patron, escaneando cada region ejecutable del modulo.
std::vector<uint64_t> scanPattern(const std::string& maps, const std::string& module, const std::vector<uint8_t>& pat) {
  std::vector<uint64_t> hits;
  auto regions = execRegionsInRanges(maps, moduleRanges(module));
  std::vector<uint8_t> buf;
  for (auto [lo, hi] : regions) {
    size_t len = static_cast<size_t>(hi - lo);
    if (len == 0 || len > (64u << 20)) continue;  // una region descomunal no se escanea entera
    buf.resize(len);
    size_t got = safeRead(lo, buf.data(), len);
    for (size_t off : findPattern(buf.data(), got, pat.data(), pat.size())) hits.push_back(lo + off);
    if (hits.size() > 1024) break;  // patron muy generico: el llamador lo rechaza por ambiguo
  }
  return hits;
}

std::string descOf(uint64_t addr, const std::string& maps, const std::string& module) {
  (void)maps;
  uint64_t base = rangesBase(moduleRanges(module));
  char d[320];
  if (base && addr >= base)
    std::snprintf(d, sizeof d, "%s+0x%llx", module.c_str(), static_cast<unsigned long long>(addr - base));
  else
    std::snprintf(d, sizeof d, "%s@0x%llx", module.empty() ? "?" : module.c_str(), static_cast<unsigned long long>(addr));
  return d;
}

void registerDef(uint16_t wireId, int id, const std::string& desc) {
  std::vector<uint8_t> f;
  WireWriter w(f);
  w.begin(MSG_HOOK_DEF);
  w.u16(wireId);
  w.str("nhook");
  char name[352];
  std::snprintf(name, sizeof name, "nhook#%d %s", id, desc.c_str());
  w.str(name);
  w.end();
  emitterRegisterHookDef(f.data(), f.size());
}

int findFreeSlot() {
  for (int i = 0; i < static_cast<int>(kNhookSlots); i++)
    if (!gSlots[i].used.load(std::memory_order_acquire)) return i;
  return -1;
}

bool clearSlot(int i) {
  Slot& s = gSlots[i];
  if (!s.used.load(std::memory_order_acquire)) return false;
  if (s.kind == SlotKind::Hw) {
    bool ok = hwHookClear(s.hwSlot);
    s.used.store(false, std::memory_order_release);
    s.kind = SlotKind::Inline;
    s.hwSlot = -1;
    return ok;
  }
  DobbyDestroy(s.addr);  // restaura el codigo original; sin nuevas entradas al fake tras esto
  // Los que ya entraron siguen usando orig/dump/desc: se espera a que salgan antes de liberar la ranura (reuso).
  // orig NO se anula: Dobby nunca libera el trampolin y un rezagado debe poder llamar al original correcto.
  for (int spins = 0; s.inflight.load(std::memory_order_acquire) > 0 && spins < 20000; spins++) sched_yield();
  s.used.store(false, std::memory_order_release);
  gInstalled.fetch_sub(1, std::memory_order_acq_rel);
  LOGI("nhook#%d: desenganchado (%s)", i, s.desc.c_str());
  return true;
}

}  // namespace

void nativeHookSet(const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  std::vector<DumpReg> dump;
  std::string err;
  if (!parseDumpSpec(c.dumpSpec, dump, err, c.hw ? kNhookMaxRegHw : kNhookMaxReg)) { rep.status(6, 0, 0, "dump inválido: " + err); return; }
  NhookLoc loc = parseLoc(c.pattern);
  if (!loc.ok) { rep.status(6, 0, 0, loc.err); return; }
  std::string maps = readMaps();
  uint16_t maxHits = c.top ? c.top : 1;

  uint64_t addr = 0;
  if (loc.kind == NhookLocKind::Pattern) {
    if (c.classSig.empty()) { rep.status(6, 0, 0, "indica el módulo para buscar el patrón"); return; }
    if (execRegionsInRanges(maps, moduleRanges(c.classSig)).empty()) {
      rep.status(3, 0, 0, "el módulo " + c.classSig + " no tiene regiones ejecutables mapeadas (¿no está cargado?)");
      return;
    }
    std::vector<uint64_t> hits = scanPattern(maps, c.classSig, loc.pattern);
    if (hits.empty()) { rep.status(3, 0, 0, "el patrón no aparece en las regiones ejecutables de " + c.classSig); return; }
    if (hits.size() > maxHits) {
      rep.status(ST_AMBIGUOUS, static_cast<uint32_t>(hits.size()), 0,
                 "patrón ambiguo: " + std::to_string(hits.size()) + " coincidencias (sube --max-hits o afina el patrón)");
      return;
    }
    addr = hits.front();
  } else if (loc.kind == NhookLocKind::ModuleOffset) {
    uint64_t base = rangesBase(moduleRanges(c.classSig));
    if (!base) { rep.status(3, 0, 0, "el módulo " + c.classSig + " no está cargado"); return; }
    addr = base + loc.value;
  } else {  // Absolute
    addr = loc.value;
  }
  char addrHex[20];
  std::snprintf(addrHex, sizeof addrHex, "0x%llx", static_cast<unsigned long long>(addr));
  if (!rangeExecutable(maps, addr, 1)) {
    rep.status(6, 0, 0, "la dirección " + std::string(addrHex) + " no cae en una región ejecutable");
    return;
  }

  std::lock_guard<std::mutex> g(gMu);
  for (int i = 0; i < static_cast<int>(kNhookSlots); i++)
    if (gSlots[i].used.load(std::memory_order_acquire) && gSlots[i].addr == reinterpret_cast<void*>(static_cast<uintptr_t>(addr))) {
      rep.status(6, 0, 0, "esa dirección ya está enganchada (gancho #" + std::to_string(i) + ")");
      return;
    }
  int slot = findFreeSlot();
  // shortcut: máx 8 hooks nativos a la vez; subir kNhookSlots si hace falta
  if (slot < 0) { rep.status(2, 0, 0, "no hay ranuras libres: ya hay 8 ganchos nativos (usa native-hook clear)"); return; }
  Slot& s = gSlots[slot];
  s.addr = reinterpret_cast<void*>(static_cast<uintptr_t>(addr));
  s.wireId = static_cast<uint16_t>(kNativeHookWireBase + slot);
  s.dump = std::move(dump);
  s.desc = descOf(addr, maps, c.classSig);
  if (c.hw) {
    registerDef(s.wireId, slot, s.desc);
    std::string herr;
    int hs = hwHookSet(addr, s.dump, s.wireId, s.desc, herr);
    if (hs < 0) { rep.status(2, 0, 0, herr); return; }
    s.kind = SlotKind::Hw;
    s.hwSlot = hs;
    s.hits.store(0, std::memory_order_relaxed);
    s.used.store(true, std::memory_order_release);
    LOGI("nhook#%d (hw) enganchado %s en %s", slot, s.desc.c_str(), addrHex);
    rep.status(0, static_cast<uint32_t>(slot), 0, std::string(addrHex) + " " + s.desc + " [hw]");
    return;
  }
  s.kind = SlotKind::Inline;
  s.hits.store(0, std::memory_order_relaxed);
  s.orig.store(nullptr, std::memory_order_release);
  registerDef(s.wireId, slot, s.desc);  // antes del hook: el primer HOOK nunca llega sin definicion
  void* orig = nullptr;
  int rc = DobbyHook(s.addr, gFakes[slot], &orig);
  if (rc != 0 || !orig) {
    rep.status(2, 0, 0, "el inline-hook falló (rc=" + std::to_string(rc) + ")");
    return;
  }
  s.orig.store(reinterpret_cast<Fn8>(orig), std::memory_order_release);
  s.used.store(true, std::memory_order_release);
  gInstalled.fetch_add(1, std::memory_order_acq_rel);
  LOGI("nhook#%d enganchado %s en %s", slot, s.desc.c_str(), addrHex);
  rep.status(0, static_cast<uint32_t>(slot), 0, std::string(addrHex) + " " + s.desc);
}

void nativeHookClear(const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  std::lock_guard<std::mutex> g(gMu);
  uint16_t id = c.top;
  if (id == 0xFFFF) {
    uint32_t n = 0;
    for (int i = 0; i < static_cast<int>(kNhookSlots); i++)
      if (clearSlot(i)) n++;
    rep.status(0, n, 0, "");
    return;
  }
  if (id >= kNhookSlots || !clearSlot(id)) { rep.status(3, 0, 0, "no existe el gancho nativo #" + std::to_string(id)); return; }
  rep.status(0, 1, 0, "");
}

void nativeHookList(const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  std::lock_guard<std::mutex> g(gMu);
  std::vector<uint8_t> f;
  WireWriter w(f);
  w.begin(MSG_NATIVE_HOOK_LIST);
  w.u32(c.reqId);
  std::vector<HwHookInfo> hw;
  hwHookList(hw);
  uint16_t n = 0;
  for (int i = 0; i < static_cast<int>(kNhookSlots); i++)
    if (gSlots[i].used.load(std::memory_order_acquire)) n++;
  w.u16(n);
  for (int i = 0; i < static_cast<int>(kNhookSlots); i++) {
    Slot& s = gSlots[i];
    if (!s.used.load(std::memory_order_acquire)) continue;
    w.u16(static_cast<uint16_t>(i));
    w.u64(static_cast<uint64_t>(reinterpret_cast<uintptr_t>(s.addr)));
    w.str(s.desc);
    std::string dump;
    for (const DumpReg& dr : s.dump) {
      if (!dump.empty()) dump.push_back(',');
      char b[16];
      if (dr.reg == 31) std::snprintf(b, sizeof b, "sp:%u", dr.bytes);
      else if (dr.reg == 32) std::snprintf(b, sizeof b, "pc:%u", dr.bytes);
      else std::snprintf(b, sizeof b, "x%u:%u", dr.reg, dr.bytes);
      dump += b;
    }
    w.str(dump);
    uint64_t hits = s.hits.load(std::memory_order_relaxed);
    if (s.kind == SlotKind::Hw)
      for (const HwHookInfo& h : hw) if (h.slot == s.hwSlot) hits = h.hits;
    w.u64(hits);
  }
  w.end();
  rep.final(f);
}

size_t nativeHookClearAll() {
  std::lock_guard<std::mutex> g(gMu);
  size_t n = 0;
  for (int i = 0; i < static_cast<int>(kNhookSlots); i++)
    if (clearSlot(i)) n++;
  return n;
}

size_t nativeHookInstalled() noexcept { return static_cast<size_t>(gInstalled.load(std::memory_order_acquire)) + hwHookInstalled(); }  // incluye los de hardware (compuerta de emision)

}  // namespace insp
