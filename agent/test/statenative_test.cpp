#include <algorithm>
#include <set>
#include <string>
#include <vector>

#include "doctest.h"
#include "statecore.h"
#include "statenative.h"

using namespace insp;

namespace {
std::vector<uint8_t> unhex(const char* s) {
  std::vector<uint8_t> v; int hi = -1;
  for (; *s; ++s) {
    if (*s == ' ') continue;
    int d = (*s <= '9') ? *s - '0' : (*s | 0x20) - 'a' + 10;
    if (hi < 0) hi = d; else { v.push_back((uint8_t)(hi * 16 + d)); hi = -1; }
  }
  return v;
}
const char* kMaps =
    "00001000-00002000 rw-p 00000000 00:00 0 [anon]\n"
    "00003000-00004000 ---p 00000000 00:00 0\n";
}  // namespace

TEST_CASE("estado nativo: ubicacion = nombre del HOOK_DEF (hex en minusculas, sin ceros a la izquierda)") {
  CHECK(stateNativeLoc("libx.so", 0x10) == "libx.so+0x10");
  CHECK(stateNativeLoc("", 0x7F12) == "0x7f12");
  CHECK(stateNativeLoc("", 0) == "0x0");
}

TEST_CASE("estado nativo: alineacion y region legible antes de armar") {
  CHECK(stateNativeAddrProblem(kMaps, 0x1008, 8).empty());
  CHECK(stateNativeAddrProblem(kMaps, 0x1001, 1).empty());
  CHECK(stateNativeAddrProblem(kMaps, 0x1002, 4) == "la dirección 0x1002 no está alineada a 4 bytes");
  CHECK(stateNativeAddrProblem(kMaps, 0x1ffe, 2).empty());
  CHECK(stateNativeAddrProblem(kMaps, 0x3000, 4).find("no legible") != std::string::npos);
  CHECK(stateNativeAddrProblem(kMaps, 0x9000, 4).find("no legible") != std::string::npos);
}

TEST_CASE("estado nativo: escritor = basename del modulo + offset, o la direccion") {
  CHECK(stateNativeWriter("/data/app/x/base.apk!/lib/arm64-v8a/libcronet_fx.so", 0x7000, 0x701c) == "libcronet_fx.so+0x1c");
  CHECK(stateNativeWriter("libc.so", 0x1000, 0x1000) == "libc.so+0x0");
  CHECK(stateNativeWriter(nullptr, 0, 0xABC) == "0xabc");
  CHECK(stateNativeWriter("libx.so", 0x2000, 0x1000) == "0x1000");  // base por encima del pc: no se inventa un offset
}

TEST_CASE("estado nativo: trama HOOK del watchpoint (dorada) y agrupados del agrupador") {
  const uint8_t v[4] = {0x32, 0, 0, 0};
  std::vector<uint8_t> f;
  stateNativeHookFrame(f, 1, 2, 0x7100, 0x10, v, 4, "0x10", "libx.so+0x1c");
  CHECK(f == unhex("43000000 08 0100000000000000 02000000 0071 01 1000000000000000 03"
                   " 0d 00 04000000 04000000 32000000"
                   " 08 00 04000000 30783130"
                   " 08 00 0c000000 6c6962782e736f2b30783163"));
  hookFrameAppendInt(f, 0);  // lo que agrega StateCoalescer::offer
  CHECK(f.size() == 4 + 0x48);
  CHECK(f[0] == 0x48);
  CHECK(f[28] == 4);
}

TEST_CASE("estado nativo: lectura fallida = UNREADABLE (el evento se cuenta igual)") {
  std::vector<uint8_t> f;
  stateNativeHookFrame(f, 1, 2, 0x7100, 0x10, nullptr, 4, "0x10", "0x5");
  CHECK(f[28] == 3);
  CHECK(f[29] == 0x0c);
}

TEST_CASE("estado nativo: sondeo, region legible sin alineacion y tope de 4 KiB") {
  CHECK(stateNativePollProblem(kMaps, 0x1001, 7).empty());
  CHECK(stateNativePollProblem(kMaps, 0x1000, 4096).empty());
  CHECK(stateNativePollProblem(kMaps, 0x1000, 4097).find("no legible") != std::string::npos);
  CHECK(stateNativePollProblem(kMaps, 0x3000, 4).find("no legible") != std::string::npos);
}

TEST_CASE("estado nativo: la trama de la lectura base lleva fase 0") {
  const uint8_t v[1] = {7};
  std::vector<uint8_t> f;
  stateNativeHookFrame(f, 1, 2, 0x7100, 0x10, v, 1, "0x10", "", 0);
  CHECK(f[4 + 1 + 8 + 4 + 2] == 0);
  stateNativeHookFrame(f = {}, 1, 2, 0x7100, 0x10, v, 1, "0x10", "");
  CHECK(f[4 + 1 + 8 + 4 + 2] == 1);
}

namespace {
NativePoll mkPoll(uint32_t len, uint32_t period = 100) {
  NativePoll p; p.id = 0x7100; p.addr = 0x1000; p.len = len; p.periodMs = period; return p;
}
}  // namespace

TEST_CASE("sondeo: base, igual, cambio; el buffer se reutiliza") {
  std::vector<uint8_t> mem{1, 2, 3, 4};
  int reads = 0;
  PollRead rd = [&](uint64_t a, uint8_t* out, uint32_t n) { reads++; CHECK(a == 0x1000); std::copy(mem.begin(), mem.begin() + n, out); return true; };
  NativePoll p = mkPoll(4);
  CHECK(stateNativePollStep(p, rd) == PollStep::Base);
  CHECK(p.last == mem);
  CHECK(stateNativePollStep(p, rd) == PollStep::Same);
  mem[2] = 9;
  CHECK(stateNativePollStep(p, rd) == PollStep::Change);
  CHECK(p.last == mem);
  // Solo dos buffers en juego (el ultimo valor y el de lectura): se intercambian, no se reservan de nuevo.
  auto pair = [&] { std::set<const uint8_t*> s{p.last.data(), p.scratch.data()}; return s; };
  auto before = pair();
  for (int i = 0; i < 5; i++) { mem[0] = static_cast<uint8_t>(i + 10); CHECK(stateNativePollStep(p, rd) == PollStep::Change); }
  CHECK(pair() == before);
  CHECK(reads == 8);
}

TEST_CASE("sondeo: 50 fallos seguidos avisan una sola vez; una lectura buena reinicia la racha") {
  bool ok = false;
  PollRead rd = [&](uint64_t, uint8_t* out, uint32_t n) { std::fill(out, out + n, 0); return ok; };
  NativePoll p = mkPoll(2);
  int warns = 0;
  for (int i = 0; i < 49; i++) CHECK(stateNativePollStep(p, rd) == PollStep::Unreadable);
  CHECK(stateNativePollStep(p, rd) == PollStep::Warn); warns++;
  for (int i = 0; i < 100; i++) CHECK(stateNativePollStep(p, rd) == PollStep::Unreadable);  // ni el 51 ni el 100
  ok = true;
  CHECK(stateNativePollStep(p, rd) == PollStep::Base);  // vuelve: racha a cero
  ok = false;
  for (int i = 0; i < 49; i++) CHECK(stateNativePollStep(p, rd) == PollStep::Unreadable);
  CHECK(stateNativePollStep(p, rd) == PollStep::Warn);
  CHECK(warns == 1);
  CHECK(p.last.size() == 2);  // la lectura fallida no pisa el ultimo valor
}

TEST_CASE("sondeo: una re-alta con periodo mas corto recalcula el vencimiento al instante; con uno mas largo no lo retrasa") {
  auto t0 = PollClock::time_point{} + std::chrono::seconds(100);
  NativePoll p = mkPoll(1, 60000);
  p.due = t0 + std::chrono::milliseconds(60000);
  stateNativePollRetime(p, 20, t0);
  CHECK(p.periodMs == 20);
  CHECK(p.due == t0 + std::chrono::milliseconds(20));
  stateNativePollRetime(p, 5000, t0);
  CHECK(p.periodMs == 5000);
  CHECK(p.due == t0 + std::chrono::milliseconds(20));
}

TEST_CASE("sondeo: una vuelta del hilo sondea solo lo vencido y devuelve el proximo despertar") {
  auto t0 = PollClock::time_point{} + std::chrono::seconds(100);
  std::vector<NativePoll> v;

  CHECK(stateNativePollRound(v, t0, [](NativePoll&) {}) == PollClock::time_point::max());
  v.push_back(mkPoll(1, 50)); v.back().id = 1; v.back().due = t0;
  v.push_back(mkPoll(1, 200)); v.back().id = 2; v.back().due = t0 + std::chrono::milliseconds(30);
  std::vector<int> ran;
  auto next = stateNativePollRound(v, t0, [&](NativePoll& p) { ran.push_back(p.id); });
  CHECK(ran == std::vector<int>{1});
  CHECK(v[0].due == t0 + std::chrono::milliseconds(50));
  CHECK(next == t0 + std::chrono::milliseconds(30));
  ran.clear();
  next = stateNativePollRound(v, t0 + std::chrono::milliseconds(30), [&](NativePoll& p) { ran.push_back(p.id); });
  CHECK(ran == std::vector<int>{2});
  CHECK(next == t0 + std::chrono::milliseconds(50));
}

namespace {
// Registro de lo que hizo la secuencia de alta, con el resultado de cada paso configurable.
struct AddRun {
  std::string armErr; bool regOk = true;
  std::vector<std::string> log;
  NativeAddOps ops() {
    NativeAddOps o;
    o.arm = [this] { log.push_back("arm"); return armErr; };
    o.registerDef = [this] { log.push_back("reg"); return regOk; };
    o.disarm = [this] { log.push_back("disarm"); };
    o.undo = [this] { log.push_back("undo"); };
    o.activate = [this] { log.push_back("activate"); };
    return o;
  }
};
using L = std::vector<std::string>;
}  // namespace

TEST_CASE("alta nativa: un arm fallido no registra la definicion y devuelve el id") {
  AddRun r; r.armErr = "sin ranura"; bool def = false;
  StateReply s = stateNativeAddSequence(def, r.ops());
  CHECK(s.status == 4); CHECK(s.msg == "sin ranura");
  CHECK(r.log == L{"arm", "undo"});
  CHECK_FALSE(def);
}

TEST_CASE("alta nativa: un registro fallido desarma y devuelve el id") {
  AddRun r; r.regOk = false; bool def = false;
  StateReply s = stateNativeAddSequence(def, r.ops());
  CHECK(s.status == 4); CHECK(s.msg.find("registro de definiciones lleno") != std::string::npos);
  CHECK(r.log == L{"arm", "reg", "disarm", "undo"});
  CHECK_FALSE(def);
}

TEST_CASE("alta nativa: arm, registro, activar; una reactivada no registra dos veces") {
  AddRun r; bool def = false;
  CHECK(stateNativeAddSequence(def, r.ops()).status == 0);
  CHECK(r.log == L{"arm", "reg", "activate"});
  CHECK(def);
  r.log.clear();  // baja y alta de la misma clave (Reactivated): misma definicion
  CHECK(stateNativeAddSequence(def, r.ops()).status == 0);
  CHECK(r.log == L{"arm", "activate"});
}

TEST_CASE("alta nativa: un id que fallo al armar y vuelve como reactivado si registra su definicion") {
  AddRun r; r.armErr = "x"; bool def = false;  // el id quedo desactivado (no era el ultimo: no se pudo devolver) sin definicion
  CHECK(stateNativeAddSequence(def, r.ops()).status == 4);
  r.log.clear(); r.armErr.clear();
  CHECK(stateNativeAddSequence(def, r.ops()).status == 0);
  CHECK(r.log == L{"arm", "reg", "activate"});
  CHECK(def);
}
