#include <atomic>
#include <chrono>
#include <thread>

#include "doctest.h"
#include "park.h"

using namespace insp;

namespace {
void waitFor(const std::function<bool()>& f) {
  for (int i = 0; i < 5000 && !f(); i++) std::this_thread::sleep_for(std::chrono::milliseconds(1));
  REQUIRE(f());
}
const std::function<void(const IvCmd&)> noServe = [](const IvCmd&) {};
const std::function<void()> noTick = [] {};

// Corre el bucle en otro hilo (pollMs = 1) y devuelve el motivo por `out`.
struct Runner {
  ParkSlot slot{1};
  std::atomic<int> reason{-1};
  std::atomic<int> served{0};
  std::atomic<std::thread::id> servedBy{};
  std::thread t;
  void start(uint32_t timeoutMs = 60000) {
    slot.enter();
    t = std::thread([this, timeoutMs] {
      auto t0 = std::chrono::steady_clock::now();
      reason = (int)slot.run(
          timeoutMs,
          [this](const IvCmd&) { servedBy = std::this_thread::get_id(); served++; },
          [t0] { return (uint64_t)std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count(); },
          noTick);
    });
  }
  ~Runner() { if (t.joinable()) { slot.post(ParkOrder::Continue); t.join(); } }
};
}  // namespace

TEST_CASE("tiempo agotado reanuda con motivo 1") {
  ParkSlot s(1);
  uint64_t t = 0;
  ResumeReason r = s.run(20000, noServe, [&] { return t += 1000; }, noTick);   // el reloj falso avanza 1 s por consulta
  CHECK(r == ResumeReason::Timeout);
  CHECK(t >= 20000);
  CHECK(s.resumeMode() == ParkOrder::Continue);
  CHECK_FALSE(s.parked());
}

TEST_CASE("desconexion reanuda todos con motivo 3") {
  Runner a, b;
  a.start(); b.start();
  waitFor([&] { return a.slot.parked() && b.slot.parked(); });
  CHECK_FALSE(a.slot.post(ParkOrder::ResumeAll));   // ResumeAll solo por postResumeAll(why)
  CHECK(a.slot.postResumeAll(ResumeReason::Disconnected));
  CHECK(b.slot.postResumeAll(ResumeReason::Disconnected));
  a.t.join(); b.t.join();
  CHECK(a.reason == (int)ResumeReason::Disconnected);
  CHECK(b.reason == (int)ResumeReason::Disconnected);
  CHECK(a.slot.resumeMode() == ParkOrder::Continue);
}

TEST_CASE("deshacer todo reanuda con motivo 2") {
  Runner a;
  a.start();
  waitFor([&] { return a.slot.parked(); });
  CHECK(a.slot.postResumeAll(ResumeReason::ClearAll));
  a.t.join();
  CHECK(a.reason == (int)ResumeReason::ClearAll);
}

TEST_CASE("Continue sale con motivo 0 y modo Continue") {
  Runner a, b;
  a.start(); b.start();
  waitFor([&] { return a.slot.parked() && b.slot.parked(); });
  CHECK(a.slot.post(ParkOrder::Continue));
  CHECK(b.slot.post(ParkOrder::StepOver));
  a.t.join(); b.t.join();
  CHECK(a.reason == 0); CHECK(a.slot.resumeMode() == ParkOrder::Continue);
  CHECK(b.reason == 0); CHECK(b.slot.resumeMode() == ParkOrder::StepOver);
}

TEST_CASE("orden enviada entre enter y run no se pierde") {
  ParkSlot s(1);
  s.enter();
  CHECK(s.post(ParkOrder::StepInto));
  ResumeReason r = s.run(60000, noServe, [] { return (uint64_t)0; }, noTick);
  CHECK(r == ResumeReason::Order);
  CHECK(s.resumeMode() == ParkOrder::StepInto);
}

TEST_CASE("Inspect y SetLocal se atienden en el propio hilo y siguen en pausa") {
  Runner a;
  a.start();
  waitFor([&] { return a.slot.parked(); });
  IvCmd c; c.type = CMD_IV_INSPECT; c.reqId = 1;
  CHECK(a.slot.post(ParkOrder::Inspect, &c));
  c.type = CMD_IV_SET_LOCAL; c.value.kind = IV_INT; c.value.i = 5;
  CHECK(a.slot.post(ParkOrder::SetLocal, &c));
  waitFor([&] { return a.served == 2; });
  CHECK(a.servedBy == a.t.get_id());
  CHECK(a.slot.parked());
  CHECK(a.reason == -1);
  CHECK_FALSE(a.slot.post(ParkOrder::Inspect, nullptr));   // sin comando no se encola
  CHECK(a.slot.post(ParkOrder::Continue));
  a.t.join();
  CHECK(a.reason == 0);
}

TEST_CASE("post a un casillero que no esta en pausa -> false") {
  ParkSlot s(1);
  CHECK_FALSE(s.post(ParkOrder::Continue));
  CHECK_FALSE(s.postResumeAll(ResumeReason::ClearAll));
  IvCmd c;
  CHECK_FALSE(s.post(ParkOrder::Inspect, &c));
  Runner a;
  a.start();
  waitFor([&] { return a.slot.parked(); });
  a.slot.post(ParkOrder::Continue);
  a.t.join();
  CHECK_FALSE(a.slot.post(ParkOrder::Continue));   // ya reanudado
}

TEST_CASE("quinto hilo: parkTryAcquire false") {
  parkResetForTest();
  uint32_t id[5] = {};
  for (int i = 0; i < 4; i++) { CHECK(parkTryAcquire(id[i])); CHECK(id[i] == (uint32_t)i + 1); }
  uint32_t x = 0;
  CHECK_FALSE(parkTryAcquire(x));
  CHECK(parkActive() == 4);
  parkRelease();
  CHECK(parkTryAcquire(x));
  CHECK(x == 5);
  parkResetForTest();
}

TEST_CASE("every1s se llama una vez por segundo") {
  ParkSlot s(1);
  uint64_t t = 0;
  int ticks = 0;
  s.run(3500, noServe, [&] { return t += 100; }, [&] { ticks++; });
  CHECK(ticks == 3);
}

TEST_CASE("Inspect/SetLocal tras una orden de salida se rechazan") {
  ParkSlot s(1);
  s.enter();
  IvCmd c;
  CHECK(s.post(ParkOrder::Continue));
  CHECK_FALSE(s.post(ParkOrder::Inspect, &c));
  CHECK_FALSE(s.post(ParkOrder::SetLocal, &c));
  uint64_t t = 0;
  CHECK(s.run(60000, noServe, [&] { return t += 1; }, noTick) == ResumeReason::Order);
}

TEST_CASE("un torrente de Inspect no alarga la pausa: vence igual") {
  ParkSlot s(1);
  s.enter();
  IvCmd c;
  for (int i = 0; i < 1000; i++) s.post(ParkOrder::Inspect, &c);
  uint64_t t = 0;
  int served = 0;
  auto r = s.run(100, [&](const IvCmd&) { served++; }, [&] { return t += 1; }, noTick);   // 1 ms por consulta del reloj
  CHECK(r == ResumeReason::Timeout);
  CHECK(served < 1000);
}

TEST_CASE("timeoutMs 0 vence al instante (el cableado traduce 0 = por defecto)") {
  ParkSlot s(1);
  s.enter();
  uint64_t t = 0;
  CHECK(s.run(0, noServe, [&] { return t; }, noTick) == ResumeReason::Timeout);
}

TEST_CASE("al vencer, los comandos aceptados sin atender se devuelven por reject") {
  ParkSlot s(1);
  s.enter();
  IvCmd c;
  c.reqId = 7;
  CHECK(s.post(ParkOrder::Inspect, &c));
  c.reqId = 8;
  CHECK(s.post(ParkOrder::SetLocal, &c));
  uint64_t t = 1000;
  std::vector<uint32_t> rejected;
  int served = 0;
  auto r = s.run(0, [&](const IvCmd&) { served++; }, [&] { return t; }, noTick, [&](const IvCmd& d) { rejected.push_back(d.reqId); });
  CHECK(r == ResumeReason::Timeout);
  CHECK(served == 0);
  CHECK(rejected == std::vector<uint32_t>{7, 8});
}

TEST_CASE("el plazo cuenta desde que arranca la pausa (el hit), no desde el reloj en cero") {
  ParkSlot s(1);
  s.enter();
  uint64_t t = 5000000;   // el breakpoint se puso hace mucho: lo que cuenta es el momento de run()
  auto r = s.run(20000, noServe, [&] { return t += 1000; }, noTick);
  CHECK(r == ResumeReason::Timeout);
  CHECK(t >= 5020000);
  CHECK(t < 5030000);
}

TEST_CASE("Hold renueva el plazo y no sale de la pausa") {
  ParkSlot s(1);
  s.enter();
  uint64_t t = 0;
  int holds = 0;
  // every1s corre sin el candado: ahi se postea el Hold (a ~1 s); el reloj avanza 100 ms por consulta
  auto r = s.run(3000, noServe, [&] { return t += 100; }, [&] { if (holds++ == 0) CHECK(s.post(ParkOrder::Hold)); });
  CHECK(r == ResumeReason::Timeout);
  CHECK(t >= 4000);   // sin Hold habria vencido a ~3000
}

TEST_CASE("Hold no alarga mas alla del tope duro") {
  ParkSlot s(1);
  s.enter();
  uint64_t t = 0;
  auto r = s.run(3000, noServe, [&] { return t += 100; }, [&] { s.post(ParkOrder::Hold); });   // renovacion constante
  CHECK(r == ResumeReason::Timeout);
  CHECK(t <= 300000 + 1000);
  CHECK(t >= 299000);
}

TEST_CASE("Hold a un casillero que no esta en pausa -> false") {
  ParkSlot s(1);
  CHECK_FALSE(s.post(ParkOrder::Hold));
}
