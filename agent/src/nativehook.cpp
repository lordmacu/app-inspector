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
#include <map>
#include <mutex>
#include <string>
#include <vector>

#include "dobby.h"
#include "dobbylock.h"
#include "elfsym.h"
#include "golang_symtab.h"
#include "emitter.h"
#include "hooks.h"
#include "launchcfg.h"
#include "memthread.h"
#include "nativehookhw.h"
#include "nativehookspec.h"
#include "ratelimit.h"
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
  // Freno propio del gancho nativo (decision b: capAutoOff es solo para capturas Java capp.): ritmo + presupuesto de eventos.
  std::atomic<uint64_t> emitted{0};  // eventos ya emitidos de este armado
  std::atomic<bool> emitOff{false};  // presupuesto agotado: sigue instalado pero no emite
  TokenBucket gate;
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
    // Freno propio: un hash caliente llama miles de veces. Se tira (sin contar contra el presupuesto) lo que no pasa el
    // ritmo; tras kNhookMaxEvents emisiones la ranura se apaga sola (sigue instalada; native-hook clear para quitarla).
    if (s.emitOff.load(std::memory_order_acquire)) return;
    if (!s.gate.take(hookNowNanos())) return;
    // Reserva atomica del slot de presupuesto: con varios callbacks a la vez, cada uno recibe un `em` unico, asi que nunca
    // se pasa del tope aunque todos crucen el load de emitOff de arriba antes de que el 32º lo marque.
    uint64_t em = s.emitted.fetch_add(1, std::memory_order_acq_rel) + 1;
    if (nhookBudgetSpent(em, kNhookMaxEvents, s.emitOff))
      LOGI("nhook#%u: presupuesto de %llu eventos agotado, deja de emitir (sigue instalado)",
           static_cast<unsigned>((s.wireId - kNativeHookWireBase) % kNhookSlots), static_cast<unsigned long long>(kNhookMaxEvents));
    if (!nhookAdmit(em, kNhookMaxEvents)) return;  // por carrera em puede pasar del tope: ese callback NO emite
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

// Rangos [lo,hi) de los PT_LOAD de cada modulo cargado que casa `module` (basename o sufijo de ruta, moduleMatches; igual
// que native-find): maps no vale para libs dentro del APK (aparecen como base.apk). Varios si el nombre casa varios.
// `prearmOff`: pre-armado con offset/patron, un basename suelto no casa modulos del sistema (moduleMatchesPrearm).
std::vector<Range> moduleRanges(const std::string& module, bool prearmOff = false) {
  struct Ctx { const std::string* name; bool pre; std::vector<Range> out; } ctx{&module, prearmOff, {}};
  dl_iterate_phdr(
      [](dl_phdr_info* info, size_t, void* arg) -> int {
        try {  // con el lock del linker tomado: nada de excepciones que escapen de la alloc
          auto* c = static_cast<Ctx*>(arg);
          if (!moduleMatchesPrearm(info->dlpi_name ? info->dlpi_name : "", *c->name, c->pre)) return 0;
          uint64_t lo = UINT64_MAX, hi = 0;
          for (int i = 0; i < info->dlpi_phnum; i++) {
            const ElfW(Phdr)& ph = info->dlpi_phdr[i];
            if (ph.p_type != PT_LOAD) continue;
            lo = std::min<uint64_t>(lo, ph.p_vaddr);
            hi = std::max<uint64_t>(hi, ph.p_vaddr + ph.p_memsz);
          }
          if (lo != UINT64_MAX) c->out.emplace_back(info->dlpi_addr + lo, info->dlpi_addr + hi);
          return 0;
        } catch (...) { return 1; }
      },
      &ctx);
  return ctx.out;
}

// base y basename del modulo que casa `module` y CONTIENE `addr` (para la desc del evento: con allModules o un modulo de
// varios PT_LOAD, el base correcto es el del segmento que lo contiene). base = 0 si ninguno lo contiene.
std::pair<uint64_t, std::string> moduleAt(const std::string& module, uint64_t addr) {
  struct Ctx { const std::string* name; uint64_t addr; uint64_t base; std::string bn; } ctx{&module, addr, 0, {}};
  dl_iterate_phdr(
      [](dl_phdr_info* info, size_t, void* arg) -> int {
        try {  // con el lock del linker tomado: nada de excepciones que escapen de la alloc
          auto* c = static_cast<Ctx*>(arg);
          const char* name = info->dlpi_name ? info->dlpi_name : "";
          if (!moduleMatches(name, *c->name)) return 0;
          uint64_t lo = UINT64_MAX, hi = 0;
          for (int i = 0; i < info->dlpi_phnum; i++) {
            const ElfW(Phdr)& ph = info->dlpi_phdr[i];
            if (ph.p_type != PT_LOAD) continue;
            lo = std::min<uint64_t>(lo, ph.p_vaddr);
            hi = std::max<uint64_t>(hi, ph.p_vaddr + ph.p_memsz);
          }
          if (lo == UINT64_MAX || c->addr < info->dlpi_addr + lo || c->addr >= info->dlpi_addr + hi) return 0;
          const char* s = std::strrchr(name, '/');
          c->base = info->dlpi_addr + lo;
          c->bn = s ? s + 1 : name;
          return 1;
        } catch (...) { return 1; }
      },
      &ctx);
  return {ctx.base, ctx.bn};
}

uint64_t rangesBase(const std::vector<Range>& r) {
  uint64_t b = 0;
  for (auto& x : r) if (!b || x.first < b) b = x.first;
  return b;
}

// Direcciones donde casa el patron, escaneando cada region ejecutable del modulo.
std::vector<uint64_t> scanPattern(const std::string& maps, const std::string& module, const std::vector<uint8_t>& pat,
                                  bool prearm) {
  std::vector<uint64_t> hits;
  auto regions = execRegionsInRanges(maps, moduleRanges(module, prearm));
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

// Resuelve `addr` (direccion de runtime) a un nombre de funcion Go via `.gopclntab` del modulo, o "" si el modulo no es Go
// o no casa. Cachea el pclntab ya parseado por base del modulo (los valores leidos de memoria vienen relocados: `entry` es
// runtime, se consulta con `addr` directo). Device-only: scan + safeRead reales; las piezas puras van en golang_symtab.
std::string resolveGoSym(const std::string& module, uint64_t addr) {
  static std::mutex goMu;
  static std::map<uint64_t, GoPcln> goCache;
  // Rango del modulo que CONTIENE addr: con dos libs del mismo nombre, cada una tiene su tabla y su clave de cache (usar
  // rangesBase mezclaria: buscaria la direccion de la 2ª en la tabla de la 1ª). moduleRanges da una entrada por modulo.
  Range mod{0, 0};
  for (const Range& r : moduleRanges(module))
    if (addr >= r.first && addr < r.second) { mod = r; break; }
  if (!mod.second) return "";
  std::lock_guard<std::mutex> g(goMu);
  auto it = goCache.find(mod.first);
  if (it == goCache.end()) {
    GoPcln parsed;  // sin pclntab: queda !ok y no se vuelve a escanear
    std::vector<uint8_t> buf;
    // goScanReads da lecturas por tramo contiguo de VMAs legibles, troceadas al tope (una tabla a caballo de una frontera
    // adyacente se lee entera; sin reescanear el sufijo por cada VMA). goScanPclntab reanuda tras un candidato que casa la
    // firma pero no parsea. process_vm_readv puede devolver una lectura CORTA al topar una pagina ilegible: se reanuda tras el
    // hueco (saltando una pagina). readRegionsInRanges ya recorta al span del modulo elegido, asi que runEnd <= mod.second.
    constexpr size_t kGoCap = 64u << 20;
    auto reads = goScanReads(readRegionsInRanges(readMaps(), {mod}), kGoCap);
    for (size_t ri = 0; ri < reads.size() && !parsed.ok; ri++) {
      uint64_t lo = reads[ri].first, endp = reads[ri].first + reads[ri].second;
      // Fin del tramo contiguo desde este trozo (dentro del span del modulo): acota un posible reintento sin salir del modulo.
      uint64_t runEnd = endp;
      for (size_t k = ri + 1; k < reads.size() && reads[k].first == runEnd; k++) runEnd = reads[k].first + reads[k].second;
      const bool chunkCut = endp < runEnd;  // este trozo se corto por el tope y el tramo contiguo SIGUE (no es el fin del span)
      for (uint64_t pos = lo; pos < endp && !parsed.ok;) {
        size_t want = static_cast<size_t>(endp - pos);
        buf.resize(want);
        size_t got = safeRead(pos, buf.data(), want);
        if (got == 0) { pos += 0x1000; continue; }  // pagina ilegible: saltarla y seguir con el resto del tramo
        size_t truncAt = SIZE_MAX;
        parsed = goScanPclntab(buf.data(), got, &truncAt);
        // Una tabla puede arrancar cerca de un corte de TROZO y quedar cortada; se reintenta desde su cabecera. SOLO si el
        // trozo se corto por el tope con continuacion contigua (no al final del span) y ACOTANDO al tramo del modulo, para no
        // leer la tabla de otra libreria mapeada justo despues del modulo y cachearla bajo la base equivocada.
        if (!parsed.ok && truncAt != SIZE_MAX && got == want && chunkCut) {
          uint64_t h = pos + truncAt, avail = runEnd - h;
          size_t w2 = avail > kGoCap ? kGoCap : static_cast<size_t>(avail);
          buf.resize(w2);
          size_t got2 = safeRead(h, buf.data(), w2);
          parsed = goScanPclntab(buf.data(), got2);
        }
        pos += got < want ? got + 0x1000 : got;  // lectura corta: saltar la pagina que la corto
      }
    }
    it = goCache.emplace(mod.first, std::move(parsed)).first;
  }
  return goFuncAt(it->second, addr);
}

// Como scanPattern pero localizando por patron de instrucciones (findInsnRoutine ya retrocede al prologo: las direcciones
// son entradas de rutina). El emulador x86_64 no casa la tabla arm64: se valida host-side y en el Redmi con el fixture .so.
std::vector<uint64_t> scanInsn(const std::string& maps, const std::string& module, const std::string& family, bool prearm) {
  std::vector<uint64_t> hits;
  auto regions = execRegionsInRanges(maps, moduleRanges(module, prearm));
  std::vector<uint8_t> buf;
  for (auto [lo, hi] : regions) {
    size_t len = static_cast<size_t>(hi - lo);
    if (len == 0 || len > (64u << 20)) continue;
    buf.resize(len);
    size_t got = safeRead(lo, buf.data(), len);
    for (size_t off : findInsnRoutine(buf.data(), got, family)) hits.push_back(lo + off);  // ya alineado a 4
    if (hits.size() > 1024) break;
  }
  return hits;
}

std::string descOf(uint64_t addr, const std::string& module) {
  auto [base, bn] = moduleAt(module, addr);  // basename del modulo que contiene addr (desambigua allModules por offset)
  char d[320];
  if (base && addr >= base)
    std::snprintf(d, sizeof d, "%s+0x%llx", bn.c_str(), static_cast<unsigned long long>(addr - base));
  else
    std::snprintf(d, sizeof d, "%s@0x%llx", module.empty() ? "?" : module.c_str(), static_cast<unsigned long long>(addr));
  std::string out = d;
  std::string go = resolveGoSym(module, addr);  // binario Go strippeado: nombra la funcion en vez de dejar solo el offset
  if (!go.empty()) { out += ' '; out += go; }
  return out;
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
  { std::lock_guard<std::mutex> dl(dobbyMutex()); DobbyDestroy(s.addr); }  // restaura el codigo original; sin nuevas entradas al pre-handler tras esto
  s.liveAddr.store(0, std::memory_order_release);
  // Los que ya entraron siguen usando dump/desc: se espera a que salgan antes de liberar la ranura (reuso).
  for (int spins = 0; s.inflight.load(std::memory_order_acquire) > 0 && spins < 20000; spins++) sched_yield();
  s.used.store(false, std::memory_order_release);
  gInstalled.fetch_sub(1, std::memory_order_acq_rel);
  LOGI("nhook#%d: desenganchado (%s)", i, s.desc.c_str());
  return true;
}

}  // namespace

namespace {

// Resultado de armar un gancho: lo que SET contesta (status, a, mensaje) y si fallo solo porque el modulo aun no carga
// (los pre-armados del cfg se reintentan en ese caso).
struct ArmResult {
  uint8_t st = 0;
  uint32_t a = 0;
  std::string msg;
  bool notLoaded = false;
  bool notReady = false;  // la direccion aun no es ejecutable: un modulo a medio mapear (lo lista el linker antes de proteger)
};

// Arma UNA direccion ya resuelta y ejecutable. Asume gMu tomado. `benignDup`: una direccion ya enganchada se cuenta como
// hecha (no error), para que allModules pueda re-armar idempotente en los reintentos del pre-armado.
ArmResult armAddrLocked(uint64_t addr, const std::vector<DumpReg>& dump, const std::string& dumpSpec, bool hw,
                        const std::string& desc, bool benignDup) {
  auto fail = [](uint8_t st, std::string msg, uint32_t a = 0) { return ArmResult{st, a, std::move(msg), false}; };
  char addrHex[20];
  std::snprintf(addrHex, sizeof addrHex, "0x%llx", static_cast<unsigned long long>(addr));
  for (int i = 0; i < static_cast<int>(kNhookSlots); i++)
    if (gSlots[i].used.load(std::memory_order_acquire) && gSlots[i].addr == reinterpret_cast<void*>(static_cast<uintptr_t>(addr))) {
      if (benignDup) return ArmResult{0, static_cast<uint32_t>(i), std::string(addrHex) + " " + desc, false};
      return fail(6, "esa dirección ya está enganchada (gancho #" + std::to_string(i) + ")");
    }
  int slot = findFreeSlot();
  // shortcut: máx 8 hooks nativos a la vez; subir kNhookSlots si hace falta
  if (slot < 0) return fail(2, "no hay ranuras libres: ya hay 8 ganchos nativos (usa native-hook clear)");
  Slot& s = gSlots[slot];
  s.addr = reinterpret_cast<void*>(static_cast<uintptr_t>(addr));
  s.wireId = nhookWireId(static_cast<size_t>(slot), ++s.arms);
  s.dump = dump;  // copia: cada direccion tiene su propia ranura con el mismo spec
  s.dumpSpec = dumpSpec;
  s.desc = desc;
  bool retCap = false;
  for (const DumpReg& d : dump) if (d.reg == kNhookRetReg) { retCap = true; break; }
  if (hw) {
    if (!registerDef(s.wireId, slot, s.desc, dumpSpec)) return fail(2, kDefFullMsg);
    std::string herr;
    int hs;
    if (retCap) {
      // Localiza los RET de la función desde la entrada (leyendo su código) y arma captura-EN-RETORNO (SSL_read y cía.).
      uint8_t code[4096];
      size_t got = safeRead(addr, code, sizeof code);
      std::vector<size_t> rets = findReturns(code, got, 0);
      if (rets.empty())
        return fail(3, "no se pudo resolver el RET de " + std::string(addrHex) +
                           ": la entrada parece un trampolín/veneer (salto B/BR a otro sitio antes de retornar, p. ej. la "
                           "recvfrom de bionic) o un tail-call. Engancha el RET real del cuerpo por 0xADDR (o un símbolo que "
                           "sea el cuerpo de la función, no un stub)");
      std::vector<uint64_t> retAddrs;
      for (size_t o : rets) retAddrs.push_back(addr + o);
      hs = hwHookSetReturn(addr, retAddrs, s.dump, s.wireId, s.desc, herr);
    } else {
      hs = hwHookSet(addr, s.dump, s.wireId, s.desc, herr);
    }
    if (hs < 0) return fail(2, herr);
    s.kind = SlotKind::Hw;
    s.hwSlot = hs;
    s.hits.store(0, std::memory_order_relaxed);
    s.used.store(true, std::memory_order_release);
    LOGI("nhook#%d (hw%s) enganchado %s en %s", slot, retCap ? ",ret" : "", s.desc.c_str(), addrHex);
    return ArmResult{0, static_cast<uint32_t>(slot), std::string(addrHex) + " " + s.desc + (retCap ? " [hw,ret]" : " [hw]"), false};
  }
  if (retCap) return fail(6, "la captura-en-retorno (`ret` en --dump) necesita hw:true (el inline solo ve la entrada y tocaría .text, que el anti-tamper detecta)");
  s.kind = SlotKind::Inline;
  s.hits.store(0, std::memory_order_relaxed);
  s.emitted.store(0, std::memory_order_relaxed);  // freno propio de este armado: presupuesto y ritmo desde cero
  s.emitOff.store(false, std::memory_order_relaxed);
  s.gate.reset(kNhookRatePerSec, kNhookRateBurst);  // cubeta llena: un re-arm rápido no arrastra deuda del anterior
  // antes del hook: el primer HOOK nunca llega sin definicion; si no se registra, la ranura no se arma
  if (!registerDef(s.wireId, slot, s.desc, dumpSpec)) return fail(2, kDefFullMsg);
  s.liveAddr.store(addr, std::memory_order_release);  // antes de instalar: el pre-handler puede disparar de inmediato
  int rc;
  { std::lock_guard<std::mutex> dl(dobbyMutex()); rc = DobbyInstrument(s.addr, instrumentHandler); }
  if (rc != 0) {
    s.liveAddr.store(0, std::memory_order_release);
    return fail(2, "el inline-hook falló (rc=" + std::to_string(rc) + ")");
  }
  s.used.store(true, std::memory_order_release);
  gInstalled.fetch_add(1, std::memory_order_acq_rel);
  LOGI("nhook#%d enganchado %s en %s", slot, s.desc.c_str(), addrHex);
  return ArmResult{0, static_cast<uint32_t>(slot), std::string(addrHex) + " " + s.desc, false};
}

// Resuelve la localizacion a las direcciones a enganchar. Con allModules, el simbolo/patron/offset casa en VARIOS modulos
// -> una direccion por modulo (una ranura cada una); sin el, una sola (la ambiguedad es error, como antes).
ArmResult armOne(const std::string& module, const std::string& pattern, const std::string& dumpSpec, bool hw,
                 uint16_t maxHits, bool allModules, bool prearm = false) {
  auto fail = [](uint8_t st, std::string msg, uint32_t a = 0) { return ArmResult{st, a, std::move(msg), false}; };
  auto unloaded = [](std::string msg) { return ArmResult{3, 0, std::move(msg), true}; };
  std::vector<DumpReg> dump;
  std::string err;
  if (!parseDumpSpec(dumpSpec, dump, err, kNhookMaxRegHw)) return fail(6, "dump inválido: " + err);
  NhookLoc loc = parseLoc(pattern);
  if (!loc.ok) return fail(6, loc.err);
  std::string maps;  // se lee DESPUES de resolver el modulo: una lib a medio cargar no da un falso "no ejecutable"

  std::vector<uint64_t> addrs;
  std::string symSuffix;
  if (loc.kind == NhookLocKind::Pattern) {
    if (module.empty()) return fail(6, "indica el módulo para buscar el patrón");
    if (moduleRanges(module, prearm).empty()) return unloaded("el módulo " + module + " no está cargado");
    maps = readMaps();
    if (execRegionsInRanges(maps, moduleRanges(module, prearm)).empty())
      return unloaded("el módulo " + module + " no tiene regiones ejecutables mapeadas (¿no está cargado?)");
    std::vector<uint64_t> hits = scanPattern(maps, module, loc.pattern, prearm);
    if (hits.empty()) return fail(3, "el patrón no aparece en las regiones ejecutables de " + module);
    if (!allModules && hits.size() > maxHits)
      return fail(ST_AMBIGUOUS, "patrón ambiguo: " + std::to_string(hits.size()) + " coincidencias (sube --max-hits, afina el patrón o usa allModules/--all)",
                  static_cast<uint32_t>(hits.size()));
    if (allModules) addrs = hits;  // una ranura por coincidencia (hasta llenar las 8)
    else addrs.push_back(hits.front());
  } else if (loc.kind == NhookLocKind::InsnPattern) {
    if (module.empty()) return fail(6, "indica el módulo para buscar el patrón de instrucciones");
    if (moduleRanges(module, prearm).empty()) return unloaded("el módulo " + module + " no está cargado");
    maps = readMaps();
    if (execRegionsInRanges(maps, moduleRanges(module, prearm)).empty())
      return unloaded("el módulo " + module + " no tiene regiones ejecutables mapeadas (¿no está cargado?)");
    std::vector<uint64_t> hits = scanInsn(maps, module, loc.symbol, prearm);
    // Una rutina con varios clusters de la familia retrocede al MISMO prólogo: dedup antes de contar, o maxHits=1 la
    // rechazaría por "ambigua" aunque sea una sola función.
    std::sort(hits.begin(), hits.end());
    hits.erase(std::unique(hits.begin(), hits.end()), hits.end());
    if (hits.empty())
      return fail(3, "no se encontró una rutina " + loc.symbol + " por su patrón de instrucciones en " + module + " (¿usa SHANI/x86, o no es ARMv8?)");
    if (!allModules && hits.size() > maxHits)
      return fail(ST_AMBIGUOUS, "varias rutinas " + loc.symbol + ": " + std::to_string(hits.size()) + " coincidencias (sube --max-hits o usa allModules/--all)",
                  static_cast<uint32_t>(hits.size()));
    if (allModules) addrs = hits;
    else addrs.push_back(hits.front());
    symSuffix = " " + loc.symbol;  // libmgXlib.so+0xOFF sha256
  } else if (loc.kind == NhookLocKind::Symbol) {
    if (module.empty()) return fail(6, "indica el módulo que exporta " + loc.symbol);
    ModuleSym m = elfModuleSymbol(module.c_str(), loc.symbol.c_str());
    if (m.mods == 0) return unloaded("el módulo " + module + " no está cargado");
    if (m.addrs.empty() && m.ifunc) {  // memcpy & cía.: el .dynsym da el resolver; dlsym da la implementación elegida
      uint64_t a = reinterpret_cast<uintptr_t>(dlsym(RTLD_DEFAULT, loc.symbol.c_str()));
      for (auto [lo, hi] : moduleRanges(module))
        if (a >= lo && a < hi) m.addrs.push_back(a);
      if (m.addrs.empty())
        return fail(3, loc.symbol + " es un IFUNC de " + module + " y no se pudo resolver su implementación: engánchala con +0xOFF");
    }
    if (m.addrs.empty())
      return fail(3, loc.symbol + " no es un símbolo exportado de " + module + " (solo .dynsym; uno interno va con +0xOFF de nm)");
    if (!allModules && m.addrs.size() > 1)
      return fail(ST_AMBIGUOUS, "símbolo ambiguo: " + std::to_string(m.addrs.size()) + " módulos " + module + " lo exportan (usa la ruta parcial, 0xADDR, o allModules/--all)",
                  static_cast<uint32_t>(m.addrs.size()));
    if (allModules) addrs = m.addrs;
    else addrs.push_back(m.addrs.front());
    symSuffix = " " + loc.symbol;  // libcrypto.so+0x1234 SHA256_Init
  } else if (loc.kind == NhookLocKind::ModuleOffset) {
    std::vector<Range> ranges = moduleRanges(module, prearm);
    if (ranges.empty()) return unloaded("el módulo " + module + " no está cargado");
    if (allModules) { for (const Range& r : ranges) addrs.push_back(r.first + loc.value); }
    else addrs.push_back(rangesBase(ranges) + loc.value);
  } else {  // Absolute: una direccion fija, allModules no aplica
    addrs.push_back(loc.value);
  }
  std::sort(addrs.begin(), addrs.end());
  addrs.erase(std::unique(addrs.begin(), addrs.end()), addrs.end());

  if (maps.empty()) maps = readMaps();
  std::lock_guard<std::mutex> g(gMu);
  uint32_t armed = 0, firstSlot = 0;
  std::string firstMsg, firstNotReady;
  ArmResult hardFail{};
  bool haveHard = false;
  for (uint64_t addr : addrs) {
    std::string why = nhookAddrProblem(maps, addr, hw);  // modulo a medio mapear: aun no ejecutable -> se reintenta
    if (!why.empty()) { if (firstNotReady.empty()) firstNotReady = why; continue; }
    ArmResult r = armAddrLocked(addr, dump, dumpSpec, hw, descOf(addr, module) + symSuffix, allModules);
    if (r.st == 0) { if (armed == 0) { firstSlot = r.a; firstMsg = r.msg; } armed++; }
    else if (!haveHard) { hardFail = r; haveHard = true; }
  }
  if (armed > 0) {
    std::string msg = firstMsg;
    if (armed > 1) msg += " (+" + std::to_string(armed - 1) + " más)";
    // notReady si algun modulo hermano aun no es ejecutable: el pre-armado reintenta y re-arma idempotente los ya puestos
    return ArmResult{0, firstSlot, msg, false, !firstNotReady.empty()};
  }
  if (!firstNotReady.empty()) return ArmResult{6, 0, firstNotReady, false, true};
  if (haveHard) return hardFail;
  return unloaded("el módulo " + module + " no está cargado");
}

// Pre-armados del cfg (`nhook`, Ronda 5) cuyo modulo aun no carga; los reintenta el hilo inspector-scan tras cada carga.
std::mutex gPendMu;  // nunca se toma con gMu tomado (armOne toma gMu dentro)
struct Pend {
  NhookLine n;
  int notReady = 0;  // intentos con el modulo visible pero sin la direccion ejecutable
};
constexpr int kMaxNotReady = 50;  // ~0,5 s de sondeo de inspector-scan tras la carga: de sobra para que termine de mapear
std::vector<Pend> gPend;
std::atomic<bool> gPendAny{false};

}  // namespace

void nativeHookSet(const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  ArmResult r = armOne(c.classSig, c.pattern, c.dumpSpec, c.hw, c.top ? c.top : 1, c.all);
  rep.status(r.st, r.a, 0, r.msg);
}

void nativeHookPrearm(const std::vector<std::string>& lines) {
  std::lock_guard<std::mutex> g(gPendMu);
  for (const std::string& l : lines) {
    NhookLine n;
    if (parseNhookLine(l, n)) gPend.push_back(Pend{std::move(n), 0});
    else LOGI("nhook pre-armado: linea invalida (%zu bytes)", l.size());
  }
  gPendAny.store(!gPend.empty(), std::memory_order_release);
}

void nativeHookPrearmTry() {
  if (!gPendAny.load(std::memory_order_acquire)) return;
  std::lock_guard<std::mutex> g(gPendMu);
  for (size_t i = 0; i < gPend.size();) {
    const NhookLine& n = gPend[i].n;
    ArmResult r = armOne(n.module, n.loc, n.dump, n.hw, n.maxHits, n.all, true);
    if (r.notLoaded || (r.notReady && ++gPend[i].notReady < kMaxNotReady)) { i++; continue; }
    LOGI("nhook pre-armado %s %s: %s", n.module.c_str(), n.loc.c_str(), r.st == 0 ? r.msg.c_str() : ("no armado: " + r.msg).c_str());
    gPend.erase(gPend.begin() + static_cast<std::ptrdiff_t>(i));
  }
  gPendAny.store(!gPend.empty(), std::memory_order_release);
}

void nativeHookClear(const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  if (c.top == 0xFFFF) {  // deshacer todo tambien cancela los pre-armados pendientes (gPendMu antes que gMu, como PrearmTry)
    std::lock_guard<std::mutex> p(gPendMu);
    gPend.clear();
    gPendAny.store(false, std::memory_order_release);
  }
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
  {
    std::lock_guard<std::mutex> p(gPendMu);  // deshacer todo tambien cancela los pre-armados que aun esperan su modulo
    gPend.clear();
    gPendAny.store(false, std::memory_order_release);
  }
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
