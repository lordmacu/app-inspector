#pragma once
#include <atomic>
#include <cstdint>
#include <cstring>

namespace insp {

// Cubeta de fichas de una captura (fase 5): `burst` fichas de golpe y `perSec` por segundo despues. Sin locks: GCRA
// ("theoretical arrival time") en un solo atomico de 64 bits, un CAS por intento; apta para el callback del gancho.
// Una ficha cuesta interval = 1e9 / perSec ns; hay lugar si max(tat, now) + interval <= now + burst * interval.
class TokenBucket {
 public:
  // La primera vez la cubeta queda llena. Despues conserva las fichas disponibles (recortadas al nuevo `burst`): un
  // cambio de ritmo en caliente no pierde ni inventa fichas. Lo llama un solo hilo a la vez (el servidor, con gDynMu).
  void configure(uint32_t perSec, uint32_t burst, uint64_t nowNs) noexcept {
    if (perSec < 1) perSec = 1;
    if (burst < 1) burst = 1;
    uint64_t interval = 1000000000ull / perSec;
    if (!configured_.load(std::memory_order_acquire)) {
      interval_.store(interval, std::memory_order_relaxed);
      burst_.store(burst, std::memory_order_relaxed);
      tat_.store(0, std::memory_order_relaxed);  // tat <= now: llena
      configured_.store(true, std::memory_order_release);
      return;
    }
    uint64_t oldI = interval_.load(std::memory_order_relaxed);
    uint64_t oldB = burst_.load(std::memory_order_relaxed);
    uint64_t tat = tat_.load(std::memory_order_acquire);
    for (;;) {
      uint64_t debt = tat > nowNs ? tat - nowNs : 0;     // fichas gastadas aun no repuestas, en ns del ritmo viejo
      double avail = static_cast<double>(oldB) - static_cast<double>(debt) / static_cast<double>(oldI);
      if (avail < 0) avail = 0;
      if (avail > burst) avail = burst;
      auto newDebt = static_cast<uint64_t>((static_cast<double>(burst) - avail) * static_cast<double>(interval) + 0.5);
      uint64_t next = newDebt ? nowNs + newDebt : 0;
      if (tat_.compare_exchange_weak(tat, next, std::memory_order_acq_rel)) break;
    }
    interval_.store(interval, std::memory_order_relaxed);
    burst_.store(burst, std::memory_order_relaxed);
  }

  // Reinicia la cubeta LLENA con el ritmo dado. Al reusar una ranura (clear + re-arm rapido) no debe arrastrar la deuda de
  // fichas del armado anterior (configure la conserva): si no, el gancho nuevo pierde sus primeros disparos.
  void reset(uint32_t perSec, uint32_t burst) noexcept {
    if (perSec < 1) perSec = 1;
    if (burst < 1) burst = 1;
    interval_.store(1000000000ull / perSec, std::memory_order_relaxed);
    burst_.store(burst, std::memory_order_relaxed);
    tat_.store(0, std::memory_order_release);  // tat <= now: llena
    configured_.store(true, std::memory_order_release);
  }

  // true si habia ficha (y la gasta).
  bool take(uint64_t nowNs) noexcept {
    uint64_t interval = interval_.load(std::memory_order_relaxed);
    uint64_t limit = nowNs + burst_.load(std::memory_order_relaxed) * interval;
    uint64_t tat = tat_.load(std::memory_order_acquire);
    for (;;) {
      uint64_t next = (tat > nowNs ? tat : nowNs) + interval;
      if (next > limit) return false;
      if (tat_.compare_exchange_weak(tat, next, std::memory_order_acq_rel)) return true;
    }
  }

 private:
  std::atomic<uint64_t> tat_{0}, interval_{50000000}, burst_{50};
  std::atomic<bool> configured_{false};
};

// Presupuesto de bytes de un gancho capture (el limitador real de las capturas): GCRA en bytes en un solo atomico.
// admit: queda presupuesto (tat <= now + rafaga). charge: despues de la copia se cobra el tamano real de la trama, asi
// que se pasa a lo sumo por una trama por hilo concurrente (admit lee, no reserva; cada trama acotada por bytes x copias).
// Se cobra aunque la trama no salga: la CPU de la copia ya se gasto. Sin locks; apto para el callback.
// 32 KiB/s: medido en el emulador compartido (0,6-1,2 ms por captura de ~0,8 KiB, con y sin CheckJNI) da ~40 capturas/s,
// unos 25-50 ms/s de CPU sostenida (<= 5 % de un nucleo); la rafaga de 1 MiB deja pasar enteras ~1200 capturas chicas.
constexpr uint64_t kCaptureBytesPerSec = 32 * 1024, kCaptureBurstBytes = 1024 * 1024;
class ByteBudget {
 public:
  constexpr ByteBudget() = default;
  constexpr ByteBudget(uint64_t perSec, uint64_t burst) : perSec_(perSec), burstNs_(burst * 1000000000ull / perSec) {}
  bool admit(uint64_t nowNs) const noexcept { return tat_.load(std::memory_order_acquire) <= nowNs + burstNs_; }
  void charge(uint64_t nowNs, uint64_t bytes) noexcept {
    uint64_t cost = bytes * 1000000000ull / perSec_;
    uint64_t tat = tat_.load(std::memory_order_acquire);
    while (!tat_.compare_exchange_weak(tat, (tat > nowNs ? tat : nowNs) + cost, std::memory_order_acq_rel)) {}
  }

 private:
  std::atomic<uint64_t> tat_{0};
  uint64_t perSec_ = kCaptureBytesPerSec, burstNs_ = kCaptureBurstBytes * 1000000000ull / kCaptureBytesPerSec;
};

// Contadores acumulados de un gancho capture: omitidas (sin ficha, sin lugar o trama descartada) y recortadas (copia con
// alguna bandera). reported* = lo ultimo que salio en un HOOK (captura o resumen): el resumen por segundo solo sale si cambio.
struct CaptureCounters {
  std::atomic<uint32_t> omitted{0}, truncated{0}, reportedOmitted{0}, reportedTruncated{0};
  std::atomic<bool> autoOff{false};  // el gancho capp. se apago solo por caliente (publishCapture lo rearma)
};

// Umbral de omitidas (a 5 llamadas/s: unos 10 min de un metodo caliente) para apagar solo una captura de predicado.
constexpr uint32_t kCappAutoOffOmitted = 3000;

// true UNA sola vez (gana el exchange): gancho `capp.` con omitidas >= umbral. Seguro entre hilos de la app.
inline bool capAutoOff(const char* hookName, uint32_t omitted, CaptureCounters& c) noexcept {
  if (!hookName || std::strncmp(hookName, "capp.", 5) != 0 || omitted < kCappAutoOffOmitted) return false;
  return !c.autoOff.exchange(true, std::memory_order_acq_rel);
}

// Presupuesto de eventos de un gancho NATIVO (su propio freno: capAutoOff es solo para capturas Java `capp.`). `block` de un
// hash puede llamarse miles de veces; tras `maxEvents` emisiones la ranura deja de emitir (sigue instalada). Para recuperar
// la clave HMAC basta: va en el primer bloque de cada dig. Sin estado: `emitted` = eventos ya emitidos (incl. este).
constexpr uint64_t kNhookMaxEvents = 32;        // presupuesto por ranura por defecto
constexpr uint32_t kNhookRatePerSec = 5, kNhookRateBurst = 16;  // ritmo del gancho caliente (como las capturas de predicado)
// Techo del presupuesto/ritmo por-hook cuando se pide `max=N` en el --dump (cripto Go con ruido concurrente, p.ej. HMAC del
// X-Sign entre miles de firmas del SDK de stream: el dig buscado se descartaria con el tope de 32). Acota el abuso.
constexpr uint32_t kNhookMaxEventsCap = 1u << 20;  // 1M eventos y 1M/s como maximo que puede pedir un hook

// Presupuesto y ritmo efectivos de un gancho nativo: por defecto los topes bajos; con `max=N` en el --dump sube los tres
// (el ritmo acompaña al presupuesto para no estrangular un hook con cupo alto), acotado a kNhookMaxEventsCap. Puro.
inline void nhookLimits(uint32_t maxEvents, uint64_t& budget, uint32_t& perSec, uint32_t& burst) noexcept {
  if (maxEvents == 0) { budget = kNhookMaxEvents; perSec = kNhookRatePerSec; burst = kNhookRateBurst; return; }
  if (maxEvents > kNhookMaxEventsCap) maxEvents = kNhookMaxEventsCap;
  budget = maxEvents;
  perSec = maxEvents;
  burst = maxEvents < 1024 ? maxEvents : 1024;
}

// true si este evento (el `emitted`-esimo, 1-based) agota el presupuesto: marca `off` una sola vez (el que gana el exchange).
inline bool nhookBudgetSpent(uint64_t emitted, uint64_t maxEvents, std::atomic<bool>& off) noexcept {
  if (emitted < maxEvents) return false;
  return !off.exchange(true, std::memory_order_acq_rel);
}

// Admite el evento numero `emitted` (1-based, ya RESERVADO con un fetch_add atomico) solo si no pasa del tope. Como cada hilo
// recibe un `emitted` unico, a lo sumo `maxEvents` eventos se admiten: dos callbacks a la vez no pueden pasar del tope (el
// chequeo de `off` por si solo no basta, varios pueden cruzarlo antes de que el 32º lo marque).
inline bool nhookAdmit(uint64_t emitted, uint64_t maxEvents) noexcept { return emitted <= maxEvents; }

}  // namespace insp
