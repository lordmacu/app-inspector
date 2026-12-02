#include <cstring>
#include <string>

#include "doctest.h"
#include "netcore.h"

using namespace insp;

namespace {

const std::string kFake = "HTTP/1.1 200 OK\r\nContent-Length: 16\r\nConnection: close\r\n\r\n{\"modo\":\"falso\"}";
const std::string kReq = "GET /config HTTP/1.1\r\nHost: 127.0.0.1:4430\r\n\r\n";

NetRule rule(uint16_t id, std::string pattern, bool once = false) {
  NetRule r;
  r.id = id;
  r.method = "GET";
  r.pattern = std::move(pattern);
  r.once = once;
  r.body.assign(kFake.begin(), kFake.end());
  return r;
}

void write(NetCore& c, uint64_t id, const std::string& s, std::vector<NetEvent>& ev) {
  c.onWrite(id, reinterpret_cast<const uint8_t*>(s.data()), s.size(), ev);
}

std::string readAll(NetCore& c, uint64_t id, int cap, std::vector<int>& sizes) {
  std::string got;
  std::vector<uint8_t> buf(static_cast<size_t>(cap));
  for (int k = 0; k < 100; k++) {
    NetCore::ReadOut o;
    if (!c.onRead(id, buf.data(), cap, o)) { sizes.push_back(0); break; }
    sizes.push_back(o.n);
    if (o.n < 0) break;
    got.append(reinterpret_cast<char*>(buf.data()), static_cast<size_t>(o.n));
  }
  return got;
}

}  // namespace

TEST_CASE("netcore: peticion que coincide -> respuesta en trozos, evento 3 una vez y fin") {
  NetCore c;
  std::string msg;
  REQUIRE(c.setRule(rule(1, "*/config"), msg) == 0);
  int tag = 0;
  REQUIRE(c.track(7, &tag, true, false));
  std::vector<NetEvent> ev;
  write(c, 7, kReq.substr(0, 10), ev);
  write(c, 7, kReq.substr(10), ev);
  CHECK(ev.empty());
  std::vector<uint8_t> buf(32);
  NetCore::ReadOut o;
  REQUIRE(c.onRead(7, buf.data(), 32, o));
  CHECK(o.n == 32);
  CHECK(o.first);
  CHECK(o.event.kind == 3);
  CHECK(o.event.rule == 1);
  CHECK(o.event.detail.find("https://127.0.0.1:4430/config") == 0);
  std::string got(reinterpret_cast<char*>(buf.data()), 32);
  std::vector<int> sizes;
  got += readAll(c, 7, 32, sizes);
  CHECK(got == kFake);
  CHECK(sizes.back() == -1);
}

TEST_CASE("netcore: sin regla que coincida -> lectura real y bytes intactos") {
  NetCore c;
  std::string msg;
  REQUIRE(c.setRule(rule(1, "*/config"), msg) == 0);
  int tag = 0;
  REQUIRE(c.track(7, &tag, true, false));
  std::vector<NetEvent> ev;
  write(c, 7, "GET /config2 HTTP/1.1\r\nHost: h\r\n\r\n", ev);
  uint8_t b[8];
  NetCore::ReadOut o;
  CHECK_FALSE(c.onRead(7, b, 8, o));
  CHECK_FALSE(c.onRead(99, b, 8, o));   // conexion no seguida
  CHECK(ev.empty());
}

TEST_CASE("netcore: pipelining, Expect y NIO -> evento 8 y nada servido") {
  NetCore c;
  std::string msg;
  REQUIRE(c.setRule(rule(1, "*/config"), msg) == 0);
  int t1 = 0, t2 = 0, t3 = 0;
  std::vector<NetEvent> ev;
  REQUIRE(c.track(1, &t1, true, false));
  write(c, 1, "GET /otra HTTP/1.1\r\nHost: h\r\n\r\n" + kReq, ev);
  REQUIRE(ev.size() == 1);
  CHECK(ev[0].kind == 8);
  CHECK(ev[0].detail.find("pipelining") != std::string::npos);
  REQUIRE(c.track(2, &t2, true, false));
  write(c, 2, "GET /config HTTP/1.1\r\nHost: h\r\nExpect: 100-continue\r\nContent-Length: 2\r\n\r\nab", ev);
  REQUIRE(ev.size() == 2);
  CHECK(ev[1].detail.find("100-continue") != std::string::npos);
  REQUIRE(c.track(3, &t3, true, true));
  write(c, 3, kReq, ev);
  REQUIRE(ev.size() == 3);
  CHECK(ev[2].detail.find("NIO") != std::string::npos);
  uint8_t b[8];
  NetCore::ReadOut o;
  for (uint64_t id : {1, 2, 3}) CHECK_FALSE(c.onRead(id, b, 8, o));
}

TEST_CASE("netcore: una sola vez apaga la regla") {
  NetCore c;
  std::string msg;
  REQUIRE(c.setRule(rule(4, "*/config", true), msg) == 0);
  int t1 = 0, t2 = 0;
  std::vector<NetEvent> ev;
  REQUIRE(c.track(1, &t1, true, false));
  write(c, 1, kReq, ev);
  CHECK(c.rules() == 0);
  REQUIRE(c.track(2, &t2, true, false));
  write(c, 2, kReq, ev);
  uint8_t b[8];
  NetCore::ReadOut o;
  CHECK(c.onRead(1, b, 8, o));
  CHECK_FALSE(c.onRead(2, b, 8, o));
}

TEST_CASE("netcore: deshacer todo a mitad de respuesta -> lectura real y tags soltados") {
  NetCore c;
  std::string msg;
  REQUIRE(c.setRule(rule(1, "*/config"), msg) == 0);
  int tag = 0;
  REQUIRE(c.track(7, &tag, true, false));
  std::vector<NetEvent> ev;
  write(c, 7, kReq, ev);
  uint8_t b[8];
  NetCore::ReadOut o;
  REQUIRE(c.onRead(7, b, 8, o));
  c.clearAll();
  CHECK_FALSE(c.active());
  CHECK_FALSE(c.onRead(7, b, 8, o));
  REQUIRE(c.released().size() == 1);
  CHECK(c.released()[0] == &tag);
}

TEST_CASE("netcore: cuerpo invalido -> 6; conexion ambigua -> 8 y no se sirve") {
  NetCore c;
  std::string msg;
  NetRule bad = rule(1, "*");
  bad.body = {'h', 'o', 'l', 'a'};
  CHECK(c.setRule(std::move(bad), msg) == 6);
  REQUIRE(c.setRule(rule(1, "*/config"), msg) == 0);
  int tag = 0;
  REQUIRE(c.track(7, &tag, true, false));
  std::vector<NetEvent> ev;
  c.markAmbiguous(7, ev);
  c.markAmbiguous(7, ev);
  CHECK(ev.size() == 1);
  write(c, 7, kReq, ev);
  CHECK(ev.size() == 2);
  uint8_t b[8];
  NetCore::ReadOut o;
  CHECK_FALSE(c.onRead(7, b, 8, o));
}

TEST_CASE("netcore: tope de conexiones desaloja la mas vieja ociosa") {
  NetCore c;
  std::string msg;
  REQUIRE(c.setRule(rule(1, "*/config"), msg) == 0);
  static int tags[NetCore::kMaxConns + 1];
  for (size_t i = 0; i <= NetCore::kMaxConns; i++) REQUIRE(c.track(i + 1, &tags[i], true, false));
  CHECK(c.conns() == NetCore::kMaxConns);
  CHECK(c.tag(1) == nullptr);
  CHECK(c.released().size() == 1);
}
