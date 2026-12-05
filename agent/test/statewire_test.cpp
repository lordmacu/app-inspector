#include <string>
#include <vector>

#include "doctest.h"
#include "statewire.h"

using namespace insp;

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
bool parseWatch(const char* payload, StateCmd& c) {
  auto p = hex(payload);
  return parseStateCmd(CMD_STATE_WATCH, p.data(), p.size(), c) && c.bad.empty();
}
// Motivo de rechazo de una trama bien enmarcada ("" = vale; "<corta>" = mal enmarcada, el servidor cortaria).
std::string why(const std::vector<uint8_t>& p, uint8_t type = CMD_STATE_WATCH) {
  StateCmd c;
  return parseStateCmd(type, p.data(), p.size(), c) ? c.bad : "<corta>";
}
std::string why(const char* payload) { return why(hex(payload)); }
// STATE_WATCH de campo (reqId 1, sin firma).
std::string field(const std::string& cls, const std::string& f, uint8_t flags = 0) {
  std::vector<uint8_t> v{1, 0, 0, 0, STATE_KIND_FIELD};
  for (const std::string& s : {cls, f, std::string()}) {
    for (int i = 0; i < 4; i++) v.push_back(static_cast<uint8_t>(s.size() >> (8 * i)));
    v.insert(v.end(), s.begin(), s.end());
  }
  v.push_back(flags);
  return why(v);
}
}  // namespace

TEST_CASE("STATE_WATCH campo: trama dorada") {  // = protocol.md
  auto f = hex("17000000 9f 01000000 00 03000000 4c613b 01000000 78 00000000 01");
  StateCmd c; REQUIRE(parseStateCmd(f[4], f.data() + 5, f.size() - 5, c));
  CHECK(c.reqId == 1); CHECK(c.kind == STATE_KIND_FIELD); CHECK(c.known);
  CHECK(c.cls == "La;"); CHECK(c.field == "x"); CHECK(c.sig.empty()); CHECK(c.flags == STATE_FLAG_INITIAL);
}

TEST_CASE("STATE_WATCH mal enmarcado corta: reqId 0, bytes de sobra, cortada, largo mayor que la trama") {
  CHECK(why("00000000 00 03000000 4c613b 01000000 78 00000000 01") == "<corta>");     // reqId 0
  CHECK(why("01000000 00 03000000 4c613b 01000000 78 00000000 01 00") == "<corta>");  // bytes de sobra
  CHECK(why("01000000 00 03000000 4c613b 01000000 78 00000000") == "<corta>");        // cortada
  CHECK(why("01000000 00 03000000 4c613b 09000000 78 00000000 01") == "<corta>");     // largo del campo > trama
}

TEST_CASE("STATE_WATCH bien enmarcado con contenido invalido: REPLY 6 con motivo en espanol, no corta") {
  // validos: nombres no calificados de la JVM ($, _, digitos, unicode, parentesis), comodin, 256 bytes
  CHECK(field("La;", "x") == ""); CHECK(field("La;", "$x_1") == ""); CHECK(field("La;", "*") == "");
  CHECK(field("Lcom/app/Sesi\xc3\xb3n;", "\xc3\xb1" "and\xc3\xba") == ""); CHECK(field("La$B;", "token)") == "");
  CHECK(field("La;", std::string(256, 'x')) == "");
  // campo invalido
  for (const std::string& f : {std::string(), std::string("|"), std::string("a.b"), std::string("token:Ljava/lang/String;"),
                               std::string("<init>"), std::string("a["), std::string("a b"), std::string("a\n"), std::string(257, 'x')})
    CHECK_MESSAGE(field("La;", f).find("campo inválido") == 0, f);
  // clase invalida: forma interna Lpaquete/Clase; con tramos validos
  for (const std::string& k : {std::string("a"), std::string("Lcom.app.X;"), std::string("L;"), std::string("La//b;"),
                               std::string("L/a;"), std::string("La/;"), std::string("La b;"), std::string("La|b;")})
    CHECK_MESSAGE(field(k, "x").find("clase inválida") == 0, k);
  CHECK(field("La;", "x", 1) == "");  // INITIAL
  CHECK(field("La;", "x", 2) == "");  // FULL
  CHECK(field("La;", "x", 3) == "");  // INITIAL | FULL
  CHECK(field("La;", "x", 4) == "opciones de vigilancia desconocidas");  // bit no definido
}

TEST_CASE("STATE_WATCH tipo desconocido: se acepta sin leer el resto (known=false)") {
  auto p = hex("01000000 09 deadbeef"); StateCmd c;
  REQUIRE(parseStateCmd(CMD_STATE_WATCH, p.data(), p.size(), c)); CHECK_FALSE(c.known);
  CHECK(c.reqId == 1);
}

TEST_CASE("STATE_WATCH hw: trama dorada") {
  auto f = hex("21000000 9f 01000000 01 07000000 6c6962782e736f 1000000000000000 04000000 00000000");
  StateCmd c; REQUIRE(parseStateCmd(f[4], f.data() + 5, f.size() - 5, c));
  CHECK(c.reqId == 1); CHECK(c.kind == STATE_KIND_NATIVE_HW); CHECK(c.known);
  CHECK(c.module == "libx.so"); CHECK(c.value == 0x10); CHECK(c.len == 4); CHECK(c.periodMs == 0);
}

TEST_CASE("STATE_WATCH sondeo: trama dorada") {
  auto f = hex("1a000000 9f 02000000 02 00000000 00100000f7ffffff 40000000 64000000");
  StateCmd c; REQUIRE(parseStateCmd(f[4], f.data() + 5, f.size() - 5, c));
  CHECK(c.kind == STATE_KIND_NATIVE_POLL); CHECK(c.module.empty()); CHECK(c.value == 0xfffffff700001000ull); CHECK(c.len == 64); CHECK(c.periodMs == 100);
}

TEST_CASE("STATE_WATCH sondeo: largo 4096 y 20 ms valen; 4097, 19 ms, hw de 3 bytes y hw con periodo dan REPLY 6") {
  StateCmd c;
  CHECK(parseWatch("01000000 02 00000000 0000000000000000 00100000 14000000", c));  // 4096, 20
  CHECK(parseWatch("01000000 02 00000000 0000000000000000 01000000 60ea0000", c));  // 1, 60000
  CHECK(why("01000000 02 00000000 0000000000000000 01100000 14000000") == "el sondeo vigila de 1 a 4096 bytes");  // 4097
  CHECK(why("01000000 02 00000000 0000000000000000 00100000 13000000") == "el periodo del sondeo va de 20 a 60000 ms");  // 19 ms
  CHECK(why("01000000 02 00000000 0000000000000000 00100000 c0d40100") == "el periodo del sondeo va de 20 a 60000 ms");  // 120000
  CHECK(why("01000000 02 00000000 0000000000000000 00000000 64000000") == "el sondeo vigila de 1 a 4096 bytes");  // largo 0
  CHECK(why("01000000 01 00000000 0000000000000000 03000000 00000000") == "un watchpoint de hardware vigila 1, 2, 4 u 8 bytes");
  CHECK(why("01000000 01 00000000 0000000000000000 04000000 64000000") == "un watchpoint de hardware no lleva periodo");
  CHECK(parseWatch("01000000 01 00000000 0000000000000000 08000000 00000000", c));
  CHECK(why("01000000 01 00000000 0000000000000000 08000000 00000000 00") == "<corta>");  // sobra
  std::vector<uint8_t> big{1, 0, 0, 0, STATE_KIND_NATIVE_POLL, 129, 0, 0, 0};  // modulo de 129 bytes
  big.insert(big.end(), 129, 'm');
  for (uint8_t b : {0, 0, 0, 0, 0, 0, 0, 0, 4, 0, 0, 0, 100, 0, 0, 0}) big.push_back(b);
  CHECK(why(big) == "nombre de módulo de más de 128 bytes");
}

TEST_CASE("STATE_UNWATCH: trama dorada") {
  auto f = hex("07000000 a0 02000000 0070"); StateCmd c;
  REQUIRE(parseStateCmd(f[4], f.data() + 5, f.size() - 5, c));
  CHECK(c.reqId == 2); CHECK(c.watchId == 0x7000);
  CHECK_FALSE(parseStateCmd(CMD_STATE_UNWATCH, f.data() + 5, f.size() - 6, c));
}

TEST_CASE("STATE_FRAMEWORKS: trama dorada") {
  auto f = hex("06000000 a1 03000000 01"); StateCmd c;
  REQUIRE(parseStateCmd(f[4], f.data() + 5, f.size() - 5, c));
  CHECK(c.reqId == 3); CHECK(c.on == 1);
  auto off = hex("03000000 00");
  REQUIRE(parseStateCmd(CMD_STATE_FRAMEWORKS, off.data(), off.size(), c)); CHECK(c.on == 0);
  CHECK(why(hex("03000000 02"), CMD_STATE_FRAMEWORKS).find("valor inválido") == 0);  // on 2: REPLY 6
  CHECK_FALSE(parseStateCmd(CMD_STATE_FRAMEWORKS, f.data() + 5, f.size() - 6, c));  // cortada
  auto extra = hex("03000000 01 00");
  CHECK_FALSE(parseStateCmd(CMD_STATE_FRAMEWORKS, extra.data(), extra.size(), c));  // bytes de sobra
}

TEST_CASE("linea watch del cfg") {
  StateCmd c;
  REQUIRE(parseWatchLine("Lcom/x/Y;|token||", c));
  CHECK(c.cls == "Lcom/x/Y;"); CHECK(c.field == "token"); CHECK(c.sig.empty()); CHECK(c.flags == 0); CHECK(c.known);
  REQUIRE(parseWatchLine("Lcom/x/Y;|*||", c)); CHECK(c.field == "*");
  REQUIRE(parseWatchLine("Lx;|a|I|", c)); CHECK(c.sig == "I");
  CHECK_FALSE(parseWatchLine("com.x.Y|t||", c)); CHECK_FALSE(parseWatchLine("Lx;|t|", c));
  CHECK_FALSE(parseWatchLine("Lx;|t||i", c));  // 4.a columna: solo vacia o "full"
  REQUIRE(parseWatchLine("Lcom/x/Y;|token||full", c)); CHECK((c.flags & STATE_FLAG_FULL) != 0);  // --full en el cfg
  CHECK_FALSE(parseWatchLine("Lx;||I|", c));
  CHECK_FALSE(parseWatchLine("Lcom.x.Y;|t||", c)); CHECK_FALSE(parseWatchLine("Lx;|<init>||", c));
  CHECK(parseWatchLine("Lx;|\xc3\xb1|I|", c));  // unicode
}

TEST_CASE("STATE_WATCH bordes: hw len 0 y 16 se rechazan, 1 y 2 valen; modulo de 128 vale; UNWATCH con bytes de mas corta; firma de mas de 4096") {
  StateCmd c;
  auto hw = [](uint8_t len) { auto v = hex("01000000 01 00000000 0000000000000000"); for (uint8_t x : {len, uint8_t(0), uint8_t(0), uint8_t(0), uint8_t(0), uint8_t(0), uint8_t(0), uint8_t(0)}) v.push_back(x); return v; };
  for (uint8_t len : {0, 16}) CHECK(why(hw(len)) == "un watchpoint de hardware vigila 1, 2, 4 u 8 bytes");
  for (uint8_t len : {1, 2}) CHECK(why(hw(len)).empty());
  std::vector<uint8_t> m{1, 0, 0, 0, STATE_KIND_NATIVE_POLL, 128, 0, 0, 0};  // modulo de exactamente 128 bytes
  m.insert(m.end(), 128, 'm');
  for (uint8_t b : {0, 0, 0, 0, 0, 0, 0, 0, 4, 0, 0, 0, 100, 0, 0, 0}) m.push_back(b);
  CHECK(why(m).empty());
  CHECK(why(hex("02000000 0070 00"), CMD_STATE_UNWATCH) == "<corta>");  // un byte de mas
  CHECK(why(hex("02000000 0070"), CMD_STATE_UNWATCH).empty());
  auto sigOf = [](size_t n) {
    std::vector<uint8_t> v{1, 0, 0, 0, STATE_KIND_FIELD, 3, 0, 0, 0, 'L', 'a', ';', 1, 0, 0, 0, 'x'};
    for (int i = 0; i < 4; i++) v.push_back(static_cast<uint8_t>(n >> (8 * i)));
    v.insert(v.end(), n, 'I');
    v.push_back(0);
    return v;
  };
  CHECK(why(sigOf(4096)).empty());
  CHECK(why(sigOf(4097)) == "firma inválida");
}
