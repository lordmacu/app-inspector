#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <string>
#include <thread>
#include <vector>

#include "doctest.h"
#include "emitter.h"
#include "server.h"

namespace {
std::vector<uint8_t> hex(const char* s) {
  std::vector<uint8_t> v; int hi = -1;
  for (; *s; ++s) {
    if (*s == ' ') continue;
    int d = (*s <= '9') ? *s - '0' : (*s | 0x20) - 'a' + 10;
    if (hi < 0) hi = d; else { v.push_back((uint8_t)(hi * 16 + d)); hi = -1; }
  }
  return v;
}
}  // namespace

TEST_CASE("HOOKS_ADD dorado") {
  auto f = hex("0c000000 85 01000000 0100 01000000 61");  // la misma que CommandsTest.hooksAddGolden
  REQUIRE(f.size() == 4 + 12);
  CHECK(f[4] == 0x85);
  uint32_t req = 0;
  std::vector<std::string> lines{"viejo"};
  REQUIRE(insp::parseHooksAdd(f.data() + 5, f.size() - 5, req, lines));
  CHECK(req == 1);
  CHECK(lines == std::vector<std::string>{"a"});
}

TEST_CASE("HOOKS_ADD truncado se rechaza") {
  auto f = hex("0c000000 85 01000000 0200 01000000 61 02000000 6263");
  const uint8_t* p = f.data() + 5;
  size_t n = f.size() - 5;
  uint32_t req = 0;
  std::vector<std::string> lines;
  REQUIRE(insp::parseHooksAdd(p, n, req, lines));
  CHECK(lines == std::vector<std::string>{"a", "bc"});
  for (size_t k = 0; k < n; k++) CHECK_FALSE(insp::parseHooksAdd(p, k, req, lines));  // cualquier corte
  std::vector<uint8_t> extra(p, p + n);
  extra.push_back(0);
  CHECK_FALSE(insp::parseHooksAdd(extra.data(), extra.size(), req, lines));  // bytes de sobra
  // Mas de 64 lineas se acepta aqui: el agente responde status 1.
  std::vector<uint8_t> many{1, 0, 0, 0, 65, 0};
  for (int i = 0; i < 65; i++) many.insert(many.end(), {0, 0, 0, 0});
  REQUIRE(insp::parseHooksAdd(many.data(), many.size(), req, lines));
  CHECK(lines.size() == 65);
}

namespace {
insp::MemCmd gGot;
int gGotN = 0;
void onMem(const insp::MemCmd& c) { gGot = c; gGotN++; }
void nop() {}
}  // namespace

TEST_CASE("0x87 llega a hooks.mem") {
  int sv[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
  insp::ServerHooks h{};
  h.start = h.stop = h.disconnected = h.connected = nop;
  h.mem = onMem;
  auto f = hex("15000000 87 01000000 03000000 4c613b c8000000 03 2a000000");
  auto bad = hex("07000000 86 00000000 2c01");  // reqId 0: mal formado corta la conexion
  auto after = hex("05000000 8b 05000000");
  gGotN = 0;
  REQUIRE(write(sv[1], f.data(), f.size()) == static_cast<ssize_t>(f.size()));
  REQUIRE(write(sv[1], bad.data(), bad.size()) == static_cast<ssize_t>(bad.size()));
  REQUIRE(write(sv[1], after.data(), after.size()) == static_cast<ssize_t>(after.size()));
  close(sv[1]);
  insp::serverReadCommandsForTest(sv[0], h);
  CHECK(gGotN == 1);  // la mal formada corto: lo que venia detras no se lee
  CHECK(gGot.type == 0x87);
  CHECK(gGot.reqId == 1);
  CHECK(gGot.classSig == "La;");
  CHECK(gGot.max == 200);
  CHECK(gGot.hash == 42);
  close(sv[0]);
}

namespace {
insp::IvCmd gIv;
int gIvN = 0;
void onIv(const insp::IvCmd& c) { gIv = c; gIvN++; }

// Escribe en otro hilo (un socketpair no admite 1 MiB sin lector) y lee con el servidor.
void feed(const std::vector<uint8_t>& bytes, const insp::ServerHooks& h) {
  int sv[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
  std::thread t([&] {
    for (size_t off = 0; off < bytes.size();) {
      ssize_t k = write(sv[1], bytes.data() + off, bytes.size() - off);
      if (k <= 0) break;  // el servidor corto: nadie lee mas
      off += (size_t)k;
    }
    close(sv[1]);
  });
  insp::serverReadCommandsForTest(sv[0], h);
  close(sv[0]);  // destraba al escritor si el servidor corto antes
  t.join();
}
}  // namespace

TEST_CASE("0x93 de 1 MiB llega a hooks.iv") {
  insp::ServerHooks h{};
  h.start = h.stop = h.disconnected = h.connected = nop;
  h.iv = onIv;
  const uint32_t body = 1024 * 1024;
  std::vector<uint8_t> f;
  insp::WireWriter w(f);
  w.begin(insp::CMD_IV_NET_RULE_SET);
  w.u32(1); w.u16(1); w.str("GET"); w.str("*/c"); w.u8(0); w.u32(body);
  f.insert(f.end(), body, 'x');
  w.end();
  gIvN = 0;
  feed(f, h);
  REQUIRE(gIvN == 1);
  CHECK(gIv.type == 0x93);
  CHECK(gIv.body.size() == body);
}

TEST_CASE("0x8C de 70 KiB corta la conexion") {
  insp::ServerHooks h{};
  h.start = h.stop = h.disconnected = h.connected = nop;
  h.iv = onIv;
  std::vector<uint8_t> f;
  insp::WireWriter w(f);
  w.begin(insp::CMD_IV_BP_SET);
  w.u32(1);
  f.insert(f.end(), 70 * 1024, 'x');
  w.end();
  auto after = hex("05000000 8b 05000000");  // no se lee: ya cortamos
  f.insert(f.end(), after.begin(), after.end());
  gIvN = 0;
  feed(f, h);
  CHECK(gIvN == 0);
}

TEST_CASE("0x96 (force-return) llega a hooks.iv") {  // regresion G2: el switch de dispatch de server.cpp debe enrutar 0x96
  insp::ServerHooks h{};
  h.start = h.stop = h.disconnected = h.connected = nop;
  h.iv = onIv;
  auto f = hex("0b000000 96 01000000 02000000 0501");  // reqId 1, parkId 2, value bool true
  gIvN = 0;
  feed(f, h);
  REQUIRE(gIvN == 1);
  CHECK(gIv.type == insp::CMD_IV_FORCE_RETURN);
  CHECK(gIv.parkId == 2);
}

namespace {
insp::MemCmd gM98;
int gM98N = 0, gCallN = 0;
insp::ApiCmd gCall{0x97, 0};
void onMem98(const insp::MemCmd& c) { gM98 = c; gM98N++; }
void onCall(const insp::ApiCmd& c) { gCall = c; gCallN++; }
const char* kCallHex = "32000000 97 03000000 02 03000000 4c613b 01000000 73 05000000 2849492949 0000000000000000 00000000 02 01 02000000 01 03000000";
const char* kMethHex = "0d000000 98 02000000 03000000 4c613b 01";
}  // namespace

TEST_CASE("0x97 llega a hooks.call y 0x98 a hooks.mem") {
  insp::ServerHooks h{};
  h.start = h.stop = h.disconnected = h.connected = nop;
  h.mem = onMem98;
  h.call = onCall;
  std::vector<uint8_t> f = hex(kCallHex), meth = hex(kMethHex);
  f.insert(f.end(), meth.begin(), meth.end());
  gM98N = gCallN = 0;
  feed(f, h);
  REQUIRE(gCallN == 1);
  CHECK(gCall.reqId == 3); CHECK(gCall.args.size() == 2);
  REQUIRE(gM98N == 1);
  CHECK(gM98.type == 0x98); CHECK(gM98.reqId == 2); CHECK(gM98.classSig == "La;"); CHECK(gM98.flags == 1);
}

// 0xA3 (HANDLE_READ) y 0xA2 (PIN) los parsea memwire y los atiende memthread: el servidor tiene que entregarlos a hooks.mem.
TEST_CASE("0xA3 y 0xA2 llegan a hooks.mem") {
  insp::ServerHooks h{};
  h.start = h.stop = h.disconnected = h.connected = nop;
  h.mem = onMem98;
  std::vector<uint8_t> f = hex("15000000 a3 07000000 0900000000000000 10000000 00100000");  // reqId 7, handle 9, off 16, len 4096
  std::vector<uint8_t> pin = hex("0e000000 a2 08000000 01 0900000000000000");                 // reqId 8, pin del handle 9
  f.insert(f.end(), pin.begin(), pin.end());
  gM98N = 0;
  feed(f, h);
  REQUIRE(gM98N == 2);
  CHECK(gM98.type == 0xA2); CHECK(gM98.reqId == 8); CHECK(gM98.handle == 9); CHECK(gM98.flags == 1);
}

TEST_CASE("0xA3 llega a hooks.mem con su offset y largo") {
  insp::ServerHooks h{};
  h.start = h.stop = h.disconnected = h.connected = nop;
  h.mem = onMem98;
  gM98N = 0;
  feed(hex("15000000 a3 07000000 0900000000000000 10000000 00100000"), h);
  REQUIRE(gM98N == 1);
  CHECK(gM98.type == 0xA3); CHECK(gM98.reqId == 7); CHECK(gM98.handle == 9); CHECK(gM98.from == 16); CHECK(gM98.max == 4096);
}

TEST_CASE("0x97/0x98 sin hook no cortan; mal formado y tope por tipo si") {
  insp::ServerHooks h{};  // sin call ni mem: el servidor contesta status 2 y sigue leyendo
  h.start = h.stop = h.disconnected = h.connected = nop;
  h.iv = onIv;
  auto clear = hex("05000000 95 05000000");
  auto get = hex("0c000000 96 01000000 03000000 4c613b");  // GET reservado: tipo desconocido, se ignora
  std::vector<uint8_t> f = hex(kCallHex), meth = hex(kMethHex);
  for (auto* x : {&meth, &get, &clear}) f.insert(f.end(), x->begin(), x->end());
  gIvN = 0;
  feed(f, h);
  CHECK(gIvN == 1);

  h.call = onCall;  // reqId 0 corta la conexion
  gCallN = 0; gIvN = 0;
  f = hex(kCallHex); f[5] = 0;
  f.insert(f.end(), clear.begin(), clear.end());
  feed(f, h);
  CHECK(gCallN == 0); CHECK(gIvN == 0);

  std::vector<uint8_t> big;  // 0x98 de 8 KiB: pasa su tope (4105), corta sin leer el cuerpo
  insp::WireWriter w(big);
  w.begin(insp::CMD_CLASS_METHODS); w.u32(1);
  big.insert(big.end(), 8 * 1024, 'x');
  w.end();
  big.insert(big.end(), clear.begin(), clear.end());
  gIvN = 0;
  feed(big, h);
  CHECK(gIvN == 0);
}

TEST_CASE("0x97 sin hook contesta REPLY_STATUS 2 con su reqId") {
  insp::ServerHooks h{};
  h.start = h.stop = h.disconnected = h.connected = nop;
  int sv[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
  insp::emitterAttach(sv[0]);
  feed(hex(kCallHex), h);
  std::atomic<bool> capture{false};
  std::thread loop(insp::emitterLoop, 1u, std::string("p"), &capture, insp::BacklogBudget{});
  std::vector<uint8_t> in;
  const auto want = hex("22000000 0c 03000000 02 00000000 0000000000000000 0c000000 6e6f20736f706f727461646f");
  auto until = std::chrono::steady_clock::now() + std::chrono::seconds(5);
  while (std::search(in.begin(), in.end(), want.begin(), want.end()) == in.end() && std::chrono::steady_clock::now() < until) {
    pollfd pf{sv[1], POLLIN, 0};
    if (poll(&pf, 1, 100) <= 0) continue;
    uint8_t buf[4096];
    ssize_t k = read(sv[1], buf, sizeof buf);
    if (k <= 0) break;
    in.insert(in.end(), buf, buf + k);
  }
  CHECK(std::search(in.begin(), in.end(), want.begin(), want.end()) != in.end());
  shutdown(sv[0], SHUT_RDWR);
  insp::emitterDetach(sv[0]);
  insp::emitterStopForTest();
  loop.join();
  close(sv[0]);
  close(sv[1]);
}

TEST_CASE("sin hooks.iv cada comando de intervencion contesta REPLY_STATUS 2") {
  int cli[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, cli) == 0);
  insp::emitterAttach(cli[0]);
  insp::ServerHooks h{};
  h.start = h.stop = h.disconnected = h.connected = nop;
  std::vector<uint8_t> f = hex("05000000 95 07000000");          // IV_CLEAR_ALL reqId 7
  auto r = hex("0a000000 8e 08000000 ffffffff 00");               // IV_RESUME reqId 8
  f.insert(f.end(), r.begin(), r.end());
  feed(f, h);
  std::atomic<bool> capture{false};
  std::thread loop(insp::emitterLoop, 1u, std::string("p"), &capture, insp::BacklogBudget{});
  std::vector<uint8_t> in;
  std::vector<std::pair<uint32_t, uint8_t>> got;  // (reqId, status) de cada REPLY_STATUS
  auto until = std::chrono::steady_clock::now() + std::chrono::seconds(5);
  while (got.size() < 2 && std::chrono::steady_clock::now() < until) {
    pollfd pf{cli[1], POLLIN, 0};
    if (poll(&pf, 1, 100) <= 0) continue;
    uint8_t buf[4096];
    ssize_t k = read(cli[1], buf, sizeof buf);
    if (k <= 0) break;
    in.insert(in.end(), buf, buf + k);
    got.clear();
    for (size_t off = 0; off + 5 <= in.size();) {
      uint32_t len = in[off] | in[off + 1] << 8 | in[off + 2] << 16 | (uint32_t)in[off + 3] << 24;
      if (off + 4 + len > in.size()) break;
      if (in[off + 4] == insp::MSG_REPLY_STATUS) got.push_back({in[off + 5] | in[off + 6] << 8, in[off + 9]});
      off += 4 + len;
    }
  }
  CHECK(got == std::vector<std::pair<uint32_t, uint8_t>>{{7, 2}, {8, 2}});
  shutdown(cli[0], SHUT_RDWR);
  insp::emitterDetach(cli[0]);
  insp::emitterStopForTest();
  loop.join();
  close(cli[0]);
  close(cli[1]);
}

namespace {
insp::StateCmd gState;
int gStateN = 0;
void onState(const insp::StateCmd& c) { gState = c; gStateN++; }
}  // namespace

TEST_CASE("0x9F/0xA0 llegan a hooks.state; mal formado corta") {
  insp::ServerHooks h{};
  h.start = h.stop = h.disconnected = h.connected = nop;
  h.state = onState;
  std::vector<uint8_t> f = hex("17000000 9f 01000000 00 03000000 4c613b 01000000 78 00000000 01");  // = protocol.md
  for (const char* x : {"07000000 a0 02000000 0070", "07000000 a0 00000000 0070", "07000000 a0 03000000 0070"}) {
    auto v = hex(x);  // el de reqId 0 corta: el ultimo no se lee
    f.insert(f.end(), v.begin(), v.end());
  }
  gStateN = 0;
  feed(f, h);
  CHECK(gStateN == 2);
  CHECK(gState.type == insp::CMD_STATE_UNWATCH);
  CHECK(gState.reqId == 2);
  CHECK(gState.watchId == 0x7000);
}

TEST_CASE("STATE_WATCH bien enmarcado con campo invalido: REPLY_STATUS 6 y la conexion sigue") {
  insp::ServerHooks h{};
  h.start = h.stop = h.disconnected = h.connected = nop;
  h.state = onState;
  int sv[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
  insp::emitterAttach(sv[0]);
  // campo "a.b" (reqId 5), luego un STATE_UNWATCH valido (reqId 6) que debe llegar a hooks.state
  auto f = hex("19000000 9f 05000000 00 03000000 4c613b 03000000 612e62 00000000 00");
  auto u = hex("07000000 a0 06000000 0070");
  f.insert(f.end(), u.begin(), u.end());
  gStateN = 0;
  feed(f, h);
  CHECK(gStateN == 1);
  CHECK(gState.reqId == 6);
  std::atomic<bool> capture{false};
  std::thread loop(insp::emitterLoop, 1u, std::string("p"), &capture, insp::BacklogBudget{});
  std::vector<uint8_t> in;
  const auto want = hex("0c 05000000 06");  // REPLY_STATUS: reqId 5, estado 6
  auto until = std::chrono::steady_clock::now() + std::chrono::seconds(5);
  while (std::search(in.begin(), in.end(), want.begin(), want.end()) == in.end() && std::chrono::steady_clock::now() < until) {
    pollfd pf{sv[1], POLLIN, 0};
    if (poll(&pf, 1, 100) <= 0) continue;
    uint8_t buf[4096];
    ssize_t k = read(sv[1], buf, sizeof buf);
    if (k <= 0) break;
    in.insert(in.end(), buf, buf + k);
  }
  CHECK(std::search(in.begin(), in.end(), want.begin(), want.end()) != in.end());
  shutdown(sv[0], SHUT_RDWR);
  insp::emitterDetach(sv[0]);
  insp::emitterStopForTest();
  loop.join();
  close(sv[0]);
  close(sv[1]);
}

TEST_CASE("sin hooks.state STATE_WATCH contesta REPLY_STATUS 2 con su reqId") {
  insp::ServerHooks h{};
  h.start = h.stop = h.disconnected = h.connected = nop;
  int sv[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
  insp::emitterAttach(sv[0]);
  feed(hex("17000000 9f 01000000 00 03000000 4c613b 01000000 78 00000000 01"), h);
  std::atomic<bool> capture{false};
  std::thread loop(insp::emitterLoop, 1u, std::string("p"), &capture, insp::BacklogBudget{});
  std::vector<uint8_t> in;
  const auto want = hex("22000000 0c 01000000 02 00000000 0000000000000000 0c000000 6e6f20736f706f727461646f");
  auto until = std::chrono::steady_clock::now() + std::chrono::seconds(5);
  while (std::search(in.begin(), in.end(), want.begin(), want.end()) == in.end() && std::chrono::steady_clock::now() < until) {
    pollfd pf{sv[1], POLLIN, 0};
    if (poll(&pf, 1, 100) <= 0) continue;
    uint8_t buf[4096];
    ssize_t k = read(sv[1], buf, sizeof buf);
    if (k <= 0) break;
    in.insert(in.end(), buf, buf + k);
  }
  CHECK(std::search(in.begin(), in.end(), want.begin(), want.end()) != in.end());
  shutdown(sv[0], SHUT_RDWR);
  insp::emitterDetach(sv[0]);
  insp::emitterStopForTest();
  loop.join();
  close(sv[0]);
  close(sv[1]);
}
