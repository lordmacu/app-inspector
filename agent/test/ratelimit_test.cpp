#include <time.h>

#include <atomic>
#include <thread>
#include <vector>

#include "doctest.h"
#include "ratelimit.h"

using namespace insp;

namespace {
constexpr uint64_t kSec = 1000000000ull;
uint64_t mono() {
  timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return static_cast<uint64_t>(t.tv_sec) * kSec + static_cast<uint64_t>(t.tv_nsec);
}
int takeAll(TokenBucket& b, uint64_t now, int tries) {
  int n = 0;
  for (int i = 0; i < tries; i++) n += b.take(now);
  return n;
}
}  // namespace

TEST_CASE("rafaga 50 y 20/s: 50 enseguida y luego 20 por segundo (reloj falso)") {
  TokenBucket b;
  uint64_t t = 1000 * kSec;
  b.configure(20, 50, t);
  CHECK(takeAll(b, t, 100) == 50);
  CHECK(takeAll(b, t + kSec, 100) == 20);
  CHECK(takeAll(b, t + kSec + kSec / 2, 100) == 10);
  // 10 s pidiendo cada 1 ms (vacia desde t + 1.5 s): 20 por segundo, 10.5 s -> 210
  int n = 0;
  for (uint64_t ms = 0; ms < 10000; ms++) n += b.take(t + 2 * kSec + ms * 1000000ull);
  CHECK(n >= 208);
  CHECK(n <= 211);
  // quieta mucho tiempo: vuelve a llenarse, pero no mas que la rafaga
  CHECK(takeAll(b, t + 1000 * kSec, 100) == 50);
}

TEST_CASE("8 hilos x 10 000 intentos: tomadas + rechazadas = intentos") {
  TokenBucket b;
  uint64_t t0 = mono();
  b.configure(1000, 100, t0);
  std::atomic<int> taken{0}, rejected{0};
  std::vector<std::thread> ts;
  for (int k = 0; k < 8; k++)
    ts.emplace_back([&] {
      for (int i = 0; i < 10000; i++) (b.take(mono()) ? taken : rejected).fetch_add(1);
    });
  for (auto& th : ts) th.join();
  uint64_t el = mono() - t0;
  CHECK(taken + rejected == 80000);
  CHECK(taken >= 100);
  CHECK(static_cast<uint64_t>(taken.load()) <= 100 + 1000 * el / kSec + 1);
}

TEST_CASE("reconfigurar en caliente no pierde ni inventa fichas") {
  TokenBucket b;
  uint64_t t = 5000 * kSec;
  b.configure(20, 50, t);
  CHECK(takeAll(b, t, 30) == 30);  // quedan 20
  b.configure(100, 100, t);        // ritmo y rafaga mayores: siguen siendo 20 (no se inventan)
  CHECK(takeAll(b, t, 100) == 20);
  b.configure(20, 50, t + 10 * kSec);  // llena tras 10 s
  CHECK(takeAll(b, t + 10 * kSec, 10) == 10);  // quedan 40
  b.configure(20, 10, t + 10 * kSec);          // rafaga menor: se recorta a 10
  CHECK(takeAll(b, t + 10 * kSec, 100) == 10);
  b.configure(20, 10, t + 10 * kSec);  // misma configuracion: sigue vacia
  CHECK(takeAll(b, t + 10 * kSec, 100) == 0);
}

TEST_CASE("presupuesto de bytes: 1 MiB de rafaga, despues kCaptureBytesPerSec (32 KiB/s), una trama de mas por hilo") {
  ByteBudget b;
  uint64_t t = 7000 * kSec;
  uint64_t got = 0;
  while (b.admit(t)) { b.charge(t, 1000); got += 1000; }
  CHECK(got >= kCaptureBurstBytes);
  CHECK(got <= kCaptureBurstBytes + 1000);
  got = 0;
  uint64_t t2 = t + kSec;  // un segundo despues: unos kCaptureBytesPerSec mas
  while (b.admit(t2)) { b.charge(t2, 1000); got += 1000; }
  CHECK(got >= kCaptureBytesPerSec - 1000);
  CHECK(got <= kCaptureBytesPerSec + 2000);
  ByteBudget small(8 * 1024, 32 * 1024);
  got = 0;
  while (small.admit(t)) { small.charge(t, 1000); got += 1000; }
  CHECK(got >= 32 * 1024);
  CHECK(got <= 33 * 1024 + 1000);
}

TEST_CASE("capAutoOff: solo ganchos capp. al cruzar el umbral, una sola vez") {
  CaptureCounters c;
  CHECK_FALSE(capAutoOff("capp.x", kCappAutoOffOmitted - 1, c));
  CHECK_FALSE(capAutoOff("cap.x", kCappAutoOffOmitted + 10, c));  // captura normal: nunca
  CHECK_FALSE(capAutoOff(nullptr, kCappAutoOffOmitted + 10, c));
  CHECK_FALSE(c.autoOff.load());
  CHECK(capAutoOff("capp.x", kCappAutoOffOmitted, c));
  CHECK(c.autoOff.load());
  CHECK_FALSE(capAutoOff("capp.x", kCappAutoOffOmitted + 1, c));  // ya apagado: no se repite
}

TEST_CASE("nhookBudgetSpent: agota el presupuesto del gancho nativo una sola vez") {
  std::atomic<bool> off{false};
  CHECK_FALSE(nhookBudgetSpent(1, kNhookMaxEvents, off));
  CHECK_FALSE(nhookBudgetSpent(kNhookMaxEvents - 1, kNhookMaxEvents, off));
  CHECK_FALSE(off.load());
  CHECK(nhookBudgetSpent(kNhookMaxEvents, kNhookMaxEvents, off));  // el evento que lo agota
  CHECK(off.load());
  CHECK_FALSE(nhookBudgetSpent(kNhookMaxEvents + 5, kNhookMaxEvents, off));  // ya apagado: no se repite
}

TEST_CASE("nhookLimits: por defecto los topes bajos; max=N sube presupuesto y ritmo, acotado al cap") {
  uint64_t budget; uint32_t perSec, burst;
  nhookLimits(0, budget, perSec, burst);  // sin max=: defaults
  CHECK(budget == kNhookMaxEvents);
  CHECK(perSec == kNhookRatePerSec);
  CHECK(burst == kNhookRateBurst);
  nhookLimits(4096, budget, perSec, burst);  // max=4096: los tres suben
  CHECK(budget == 4096u);
  CHECK(perSec == 4096u);
  CHECK(burst == 1024u);  // rafaga topada a 1024 aunque el presupuesto sea mayor
  nhookLimits(100, budget, perSec, burst);  // presupuesto pequeno: la rafaga lo iguala
  CHECK(burst == 100u);
  nhookLimits(kNhookMaxEventsCap + 1000, budget, perSec, burst);  // por encima del cap: acotado
  CHECK(budget == kNhookMaxEventsCap);
  CHECK(perSec == kNhookMaxEventsCap);
}

TEST_CASE("nhookAdmit: como mucho maxEvents admitidos, aunque varios callbacks reserven a la vez") {
  // Simula la reserva atomica: cada 'callback' recibe un numero unico 1..40 (fetch_add); solo los <= tope emiten.
  std::atomic<uint64_t> emitted{0};
  int admitted = 0;
  for (int i = 0; i < 40; i++) {
    uint64_t em = emitted.fetch_add(1) + 1;
    if (nhookAdmit(em, kNhookMaxEvents)) admitted++;
  }
  CHECK(admitted == static_cast<int>(kNhookMaxEvents));  // nunca pasa del tope por carrera
  CHECK(nhookAdmit(kNhookMaxEvents, kNhookMaxEvents));
  CHECK_FALSE(nhookAdmit(kNhookMaxEvents + 1, kNhookMaxEvents));
}

TEST_CASE("TokenBucket::reset: reusar una ranura deja la cubeta LLENA (sin arrastrar deuda)") {
  TokenBucket b;
  b.configure(5, 16, 0);
  uint64_t now = 1'000'000'000ull;
  int drained = 0;
  while (b.take(now)) drained++;  // vaciar la cubeta
  CHECK(drained >= 16);
  CHECK_FALSE(b.take(now));  // ya no quedan fichas
  b.reset(5, 16);            // re-arm: debe volver llena desde cero, sin la deuda anterior
  int after = 0;
  while (b.take(now)) after++;
  CHECK(after >= 16);  // ráfaga completa disponible de nuevo
}
