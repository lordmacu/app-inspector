#include "nativehook.h"

#include <android/log.h>
#include <dlfcn.h>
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
#include "elfsym.h"
#include "emitter.h"
#include "hooks.h"
#include "memthread.h"
#include "nativehookhw.h"
#include "nativehookspec.h"
#include "wire.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "inspector", __VA_ARGS__)

namespace insp {

namespace {

enum class SlotKind : uint8_t { Inline, Hw };

// Ocho ranuras logicas: cada una es inline (Dobby) o hardware (nativehookhw). En las Hw solo se usan used/addr/wireId/dump/desc/hwSlot.
struct Slot {
  std::atomic<bool> used{false};
  SlotKind kind = SlotKind::Inline;
  int hwSlot = -1;  // indice en el motor de hardware (su propio reparto de ranuras)
  void* addr = nullptr;
  std::atomic<uintptr_t> liveAddr{0};  // inline: direccion enganchada (0 = no activa); el pre-handler busca la ranura por ella
  uint16_t wireId = 0;
  uint32_t arms = 0;  // veces que se armo esta ranura (bajo gMu)
  std::vector<DumpReg> dump;
  std::string dumpSpec;  // el --dump tal como lo pidio el usuario (lo muestran list y el nombre del evento; vacio = el defecto)
  std::string desc;
  std::atomic<uint64_t> hits{0};
  std::atomic<int> inflight{0};  // hilos dentro del pre-handler (leen dump/desc)
};

Slot gSlots[kNhookSlots];
std::atomic<int> gInstalled{0};
std::mutex gMu;  // SET/CLEAR/LIST (hilo de memoria); los fakes no lo toman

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

// Valor del registro `r` del contexto de Dobby: x0..x28, 29 = fp, 30 = lr, 31 = sp, 32 = pc (la direccion enganchada).
uint64_t ctxReg(const DobbyRegisterContext* ctx, uint8_t r, uintptr_t pc) {
#if defined(__aarch64__)
  if (r <= 28) return ctx->general.x[r];
  if (r == 29) return ctx->fp;
  if (r == 30) return ctx->lr;
  if (r == 31) return ctx->sp;
#else
  (void)ctx;  // shortcut: x86_64 solo compila (el contexto de Dobby es otro); los registros se ven como 0 salvo pc
#endif
  return r == 32 ? pc : 0;
}

// Un evento por llamada: categoria "nhook", valor STRING con los registros pedidos (hex) y los bytes derefeados (hex).
void emitHit(Slot& s, const DobbyRegisterContext* ctx) {
  if (!nativeHookActive()) return;
  try {
    s.hits.fetch_add(1, std::memory_order_relaxed);
    const uintptr_t pc = reinterpret_cast<uintptr_t>(s.addr);
    std::string dump = formatDump(
        s.dump, [&](uint8_t r, uint64_t& v) { v = ctxReg(ctx, r, pc); return true; }, safeRead);
    LOGI("nhook#%u %s: %s", static_cast<unsigned>((s.wireId - kNativeHookWireBase) % kNhookSlots), s.desc.c_str(), dump.c_str());
    HookFrameBusy busy;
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

// Pre-handler de DobbyInstrument (comun a las 8 ranuras): emite el evento y Dobby reanuda la funcion ORIGINAL intacta
// (registros, x8, v0..v7 y pila sin tocar). Busca la ranura por la direccion enganchada (lectura sin lock).
void instrumentHandler(void* address, DobbyRegisterContext* ctx) {
  static thread_local bool tInHit;  // reentrada: el gancho sobre malloc/write/memcpy lo dispara el propio emitHit
  const uintptr_t a = reinterpret_cast<uintptr_t>(address);
  for (Slot& s : gSlots) {
    if (s.liveAddr.load(std::memory_order_acquire) != a) continue;
    s.inflight.fetch_add(1, std::memory_order_acq_rel);
    if (!tInHit && s.liveAddr.load(std::memory_order_acquire) == a) {  // recomprueba: clear pudo ganar la carrera
      tInHit = true;
      emitHit(s, ctx);
      tInHit = false;
    }
    s.inflight.fetch_sub(1, std::memory_order_acq_rel);
    return;
  }
}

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
    for (size_t off : findPattern(buf.data(), got, pat.data(), pat.size()))
      if ((lo + off) % kNhookInsnAlign == 0) hits.push_back(lo + off);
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

// El nombre lleva el --dump: los eventos de cada armado de la ranura se distinguen por su definicion (id de cable propio).
// false si el registro de definiciones (append-only, compartido) no la admite: sin definicion los HOOK salen con categoria '?'.
bool registerDef(uint16_t wireId, int id, const std::string& desc, const std::string& dumpSpec) {
  std::vector<uint8_t> f;
  WireWriter w(f);
  w.begin(MSG_HOOK_DEF);
  w.u16(wireId);
  w.str("nhook");
  w.str(nhookDefName(id, desc, dumpSpec));
  w.end();
  return emitterRegisterHookDef(f.data(), f.size());
}

constexpr const char* kDefFullMsg = "no se pudo registrar la definición del gancho (registro de definiciones lleno): relanza la app";

int findFreeSlot() {
  for (int i = 0; i < static_cast<int>(kNhookSlots); i++)
    // inflight: clearSlot se rinde tras 20000 yields aunque un handler siga dentro leyendo dump/desc; reusar esa
    // ranura los liberaria bajo sus pies (use-after-free). Se reusa solo cuando ya salio.
    if (!gSlots[i].used.load(std::memory_order_acquire) && gSlots[i].inflight.load(std::memory_order_acquire) == 0) return i;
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
  DobbyDestroy(s.addr);  // restaura el codigo original; sin nuevas entradas al pre-handler tras esto
  s.liveAddr.store(0, std::memory_order_release);
  // Los que ya entraron siguen usando dump/desc: se espera a que salgan antes de liberar la ranura (reuso).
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
  if (!parseDumpSpec(c.dumpSpec, dump, err, kNhookMaxRegHw)) { rep.status(6, 0, 0, "dump inválido: " + err); return; }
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
  } else if (loc.kind == NhookLocKind::Symbol) {
    if (c.classSig.empty()) { rep.status(6, 0, 0, "indica el módulo que exporta " + loc.symbol); return; }
    ModuleSym m = elfModuleSymbol(c.classSig.c_str(), loc.symbol.c_str());
    if (m.mods == 0) { rep.status(3, 0, 0, "el módulo " + c.classSig + " no está cargado"); return; }
    if (m.addrs.empty() && m.ifunc) {  // memcpy & cía.: el .dynsym da el resolver; dlsym da la implementación elegida
      uint64_t a = reinterpret_cast<uintptr_t>(dlsym(RTLD_DEFAULT, loc.symbol.c_str()));
      for (auto [lo, hi] : moduleRanges(c.classSig))
        if (a >= lo && a < hi) m.addrs.push_back(a);
      if (m.addrs.empty()) {
        rep.status(3, 0, 0, loc.symbol + " es un IFUNC de " + c.classSig + " y no se pudo resolver su implementación: engánchala con +0xOFF");
        return;
      }
    }
    if (m.addrs.empty()) {
      rep.status(3, 0, 0, loc.symbol + " no es un símbolo exportado de " + c.classSig + " (solo .dynsym; uno interno va con +0xOFF de nm)");
      return;
    }
    if (m.addrs.size() > 1) {
      rep.status(ST_AMBIGUOUS, static_cast<uint32_t>(m.addrs.size()), 0,
                 "símbolo ambiguo: " + std::to_string(m.addrs.size()) + " módulos " + c.classSig + " lo exportan (usa la dirección 0xADDR)");
      return;
    }
    addr = m.addrs.front();
  } else if (loc.kind == NhookLocKind::ModuleOffset) {
    uint64_t base = rangesBase(moduleRanges(c.classSig));
    if (!base) { rep.status(3, 0, 0, "el módulo " + c.classSig + " no está cargado"); return; }
    addr = base + loc.value;
  } else {  // Absolute
    addr = loc.value;
  }
  char addrHex[20];
  std::snprintf(addrHex, sizeof addrHex, "0x%llx", static_cast<unsigned long long>(addr));
  std::string why = nhookAddrProblem(maps, addr, c.hw);
  if (!why.empty()) { rep.status(6, 0, 0, why); return; }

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
  s.wireId = nhookWireId(static_cast<size_t>(slot), ++s.arms);
  s.dump = std::move(dump);
  s.dumpSpec = c.dumpSpec;
  s.desc = descOf(addr, maps, c.classSig);
  if (loc.kind == NhookLocKind::Symbol) s.desc += " " + loc.symbol;  // libcrypto.so+0x1234 SHA256_Init
  if (c.hw) {
    if (!registerDef(s.wireId, slot, s.desc, c.dumpSpec)) { rep.status(2, 0, 0, kDefFullMsg); return; }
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
  // antes del hook: el primer HOOK nunca llega sin definicion; si no se registra, la ranura no se arma
  if (!registerDef(s.wireId, slot, s.desc, c.dumpSpec)) { rep.status(2, 0, 0, kDefFullMsg); return; }
  s.liveAddr.store(addr, std::memory_order_release);  // antes de instalar: el pre-handler puede disparar de inmediato
  int rc = DobbyInstrument(s.addr, instrumentHandler);
  if (rc != 0) {
    s.liveAddr.store(0, std::memory_order_release);
    rep.status(2, 0, 0, "el inline-hook falló (rc=" + std::to_string(rc) + ")");
    return;
  }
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
    std::string dump = s.dumpSpec.empty() ? "x0:0,x1:0,x2:0,x3:0,x4:0,x5:0,x6:0,x7:0" : s.dumpSpec;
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

uint64_t nativeModuleBase(const std::string& module) { return rangesBase(moduleRanges(module)); }
std::string nativeSelfMaps() { return readMaps(); }

size_t nativeHookInstalled() noexcept { return static_cast<size_t>(gInstalled.load(std::memory_order_acquire)) + hwHookInstalled(); }  // incluye los de hardware (compuerta de emision)

}  // namespace insp
