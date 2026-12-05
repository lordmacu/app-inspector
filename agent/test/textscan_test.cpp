#include <string>
#include <vector>

#include "doctest.h"
#include "textscan.h"

using namespace insp;

namespace {
MemCmd cmd(const std::string& pat, uint8_t where = 7, uint8_t mode = 0) {
  MemCmd c;
  c.type = CMD_HEAP_FIND;
  c.pattern = pat;
  c.where = where;
  c.mode = mode;
  return c;
}
Needle need(const std::string& pat, uint8_t where = 7, uint8_t mode = 0) {
  Needle n;
  std::string err;
  REQUIRE(prepareNeedle(cmd(pat, where, mode), n, err));
  return n;
}
std::vector<uint16_t> u16(const std::u16string& s) { return {s.begin(), s.end()}; }
std::vector<uint8_t> bytes(const std::string& s) { return {s.begin(), s.end()}; }
}  // namespace

TEST_CASE("String: coincidencia en UTF-16 con la posicion correcta") {
  Needle n = need("correo");
  auto s = u16(u"mi correo-fx@ejemplo.test");
  CHECK(findInChars(n, s.data(), s.size()) == 3);
  auto t = u16(u"nada");
  CHECK(findInChars(n, t.data(), t.size()) == -1);
  Needle e = need(u8"ñandú");  // no ASCII
  auto z = u16(u"x ñandú y");
  CHECK(findInChars(e, z.data(), z.size()) == 2);
}

TEST_CASE("sin distinguir mayusculas: ASCII y Latin-1 (CORREO <-> correo, \xC3\x81 <-> \xC3\xA1)") {
  Needle n = need("correo", 7, MODE_CI);
  auto s = u16(u"MI CORREO");
  CHECK(findInChars(n, s.data(), s.size()) == 3);
  Needle a = need("\xC3\xA1rbol", 7, MODE_CI);  // "árbol"
  auto z = u16(u"el ÁRBOL");
  CHECK(findInChars(a, z.data(), z.size()) == 3);
  Needle cs = need("correo");
  CHECK(findInChars(cs, s.data(), s.size()) == -1);
  auto b = bytes("xx CORREO yy");
  CHECK(findInBytes(n, b.data(), b.size()) == 3);
}

TEST_CASE("byte[]: encuentra UTF-8, UTF-16LE y UTF-16BE") {
  Needle n = need("correo");
  auto u8 = bytes("--correo");
  CHECK(findInBytes(n, u8.data(), u8.size()) == 2);
  std::vector<uint8_t> le = {9, 'c', 0, 'o', 0, 'r', 0, 'r', 0, 'e', 0, 'o', 0};
  CHECK(findInBytes(n, le.data(), le.size()) == 1);
  std::vector<uint8_t> be = {9, 9, 0, 'c', 0, 'o', 0, 'r', 0, 'r', 0, 'e', 0, 'o'};
  CHECK(findInBytes(n, be.data(), be.size()) == 2);
  auto none = bytes("corr");
  CHECK(findInBytes(n, none.data(), none.size()) == -1);
}

TEST_CASE("crudo: 636f72 en un byte[] binario, y no en un String") {
  std::string raw = "\x63\x6f\x72";
  Needle n = need(raw, WHERE_BYTES | WHERE_STRING, MODE_RAW);
  CHECK(n.where == WHERE_BYTES);
  std::vector<uint8_t> b = {0, 1, 0x63, 0x6f, 0x72, 0xff};
  CHECK(findInBytes(n, b.data(), b.size()) == 2);
  auto s = u16(u"correo");
  CHECK(findInChars(n, s.data(), s.size()) == -1);
  Needle bad;
  std::string err;
  CHECK_FALSE(prepareNeedle(cmd(raw, WHERE_STRING, MODE_RAW), bad, err));
  CHECK_FALSE(err.empty());
}

TEST_CASE("patron vacio, > 256 bytes o UTF-8 invalido: rechazado con motivo") {
  Needle n;
  std::string err;
  CHECK_FALSE(prepareNeedle(cmd(""), n, err));
  CHECK_FALSE(err.empty());
  err.clear();
  CHECK_FALSE(prepareNeedle(cmd(std::string(257, 'a')), n, err));
  CHECK_FALSE(err.empty());
  err.clear();
  CHECK_FALSE(prepareNeedle(cmd("\xC3\x28"), n, err));
  CHECK_FALSE(err.empty());
  CHECK_FALSE(prepareNeedle(cmd("\xED\xA0\x80"), n, err));  // sustituto
  CHECK(prepareNeedle(cmd(std::string(256, 'a')), n, err));
}

TEST_CASE("HitTable llena: add devuelve false y nada se pisa") {
  HitTable t(2);
  CHECK(t.add({5, 0, 1, 2}));
  CHECK(t.add({3, 1, 4, 2}));
  CHECK_FALSE(t.add({9, 2, 0, 0}));
  CHECK(t.size() == 2);
  CHECK(t.at(0).tag == 5);
  CHECK(t.at(1).pos == 4);
}

TEST_CASE("indexOfTag tras ordenar") {
  HitTable t(5);
  for (jlong g : {50, 10, 30, 20, 40}) t.add({g, 0, 0, 0});
  t.sortByTag();
  CHECK(t.indexOfTag(10) == 0);
  CHECK(t.indexOfTag(50) == 4);
  CHECK(t.indexOfTag(30) == 2);
  CHECK(t.indexOfTag(35) == -1);
  CHECK(t.indexOfTag(0) == -1);
  CHECK(HitTable(1).indexOfTag(1) == -1);
}

TEST_CASE("HitRefs: 8 por coincidencia, el resto contado") {
  HitRefs r(2);
  for (int i = 0; i < 11; i++) CHECK(r.add(0, 2, 100 + i, i) == (i < 8));
  CHECK(r.count(0) == 8);
  CHECK(r.overflow(0) == 3);
  CHECK(r.at(0, 7).referrer == 107);
  CHECK(r.at(0, 0).referrer == 100);
  CHECK(r.count(1) == 0);
  CHECK(r.overflow(1) == 0);
  CHECK(r.add(1, 3, 7, -1));
  CHECK(r.at(1, 0).kind == 3);
}

TEST_CASE("appendMutf8: NUL, 2 y 3 bytes") {
  std::string s;
  uint16_t u[] = {'a', 0, 0xE1, 0x20AC};
  appendMutf8(s, u, 4);
  CHECK(s == "a\xC0\x80\xC3\xA1\xE2\x82\xAC");
}

TEST_CASE("appendUtf8Std: NUL de un byte y emoji (par suplente) de 4 bytes, no CESU-8") {
  std::string s;
  // "a", NUL, á (U+00E1), € (U+20AC), 😀 (U+1F600 = par suplente D83D DE00)
  uint16_t u[] = {'a', 0, 0xE1, 0x20AC, 0xD83D, 0xDE00};
  appendUtf8Std(s, u, 6);
  CHECK(s == std::string("a\x00\xC3\xA1\xE2\x82\xAC\xF0\x9F\x98\x80", 11));  // total = 11 bytes de UTF-8 estandar
  // "total" y los trozos cuadran con UTF-8 estandar: NUL = 1 byte (no C0 80), emoji = 4 bytes (no 2x3 de CESU-8)
  CHECK(s.size() == 11);
  // un trozo que cruza el borde del emoji (offset 8, en medio de sus 4 bytes) se reensambla correcto
  std::string a = s.substr(0, 9), b = s.substr(9);  // 9 + 2
  CHECK(a + b == s);
  CHECK(static_cast<unsigned char>(s[7]) == 0xF0);  // el emoji empieza en el byte 7
}

TEST_CASE("byte[] UTF-16LE con prefijo ASCII: la posicion no se corre un byte (BE solo si LE no coincide)") {
  Needle n = need("co");
  std::vector<uint8_t> le = {'m', 0, ' ', 0, 'c', 0, 'o', 0};  // "m co" en LE
  uint8_t enc = 9;
  int32_t len = 0;
  CHECK(findInBytesEnc(n, le.data(), le.size(), &enc, &len) == 4);
  CHECK(enc == kEncUtf16le);
  CHECK(len == 4);
  std::vector<uint8_t> be = {0, 'm', 0, ' ', 0, 'c', 0, 'o'};
  CHECK(findInBytesEnc(n, be.data(), be.size(), &enc, &len) == 4);
  CHECK(enc == kEncUtf16be);
  auto u8 = bytes("xco");
  CHECK(findInBytesEnc(n, u8.data(), u8.size(), &enc, &len) == 1);
  CHECK(enc == kEncUtf8);
  CHECK(len == 2);
}

TEST_CASE("byte[]: ci sobre UTF-16, Latin-1 ci en LE y coincidencia al final del arreglo") {
  Needle n = need("correo", 7, MODE_CI);
  std::vector<uint8_t> le;
  for (char c : std::string("--CORREO")) { le.push_back(static_cast<uint8_t>(c)); le.push_back(0); }
  CHECK(findInBytes(n, le.data(), le.size()) == 4);  // al final exacto del arreglo
  std::vector<uint8_t> be;
  for (char c : std::string("-CORREO")) { be.push_back(0); be.push_back(static_cast<uint8_t>(c)); }
  CHECK(findInBytes(n, be.data(), be.size()) == 2);
  Needle a = need("\xC3\xA1rbol", 7, MODE_CI);  // "árbol"
  std::vector<uint8_t> l1 = {'x', 0, 0xC1, 0, 'R', 0, 'B', 0, 'O', 0, 'L', 0};  // "xÁRBOL" en LE
  CHECK(findInBytes(a, l1.data(), l1.size()) == 2);
  auto end = bytes("ab");
  Needle e = need("ab");
  CHECK(findInBytes(e, end.data(), end.size()) == 0);
  auto shortb = bytes("a");
  CHECK(findInBytes(e, shortb.data(), shortb.size()) == -1);
}

TEST_CASE("UTF-16BE seguido de otro caracter: posicion par y codificacion BE (no LE+1)") {
  Needle n = need("co");
  std::vector<uint8_t> be = {0, 'c', 0, 'o', 0, 'x'};  // "cox" en BE: LE coincidiria en 1
  uint8_t enc = 9;
  int32_t len = 0;
  CHECK(findInBytesEnc(n, be.data(), be.size(), &enc, &len) == 0);
  CHECK(enc == kEncUtf16be);
  std::vector<uint8_t> le = {'m', 0, 'c', 0, 'o', 0, 'x', 0};  // "mcox" en LE: BE coincidiria en 1
  CHECK(findInBytesEnc(n, le.data(), le.size(), &enc, &len) == 2);
  CHECK(enc == kEncUtf16le);
}

TEST_CASE("tope de reloj dentro de un arreglo grande: vence, devuelve -1 y marca expired") {
  Needle n = need("aaaaaaaaab", 7, MODE_CI);
  n.deadlineNs = 1;  // ya vencido
  std::vector<uint16_t> big(300000, u'a');
  CHECK(findInChars(n, big.data(), big.size()) == -1);
  CHECK(n.expired);
  auto p = bytes("ab");
  CHECK(findInBytes(n, p.data(), p.size()) == -1);  // ya vencido: nada mas se busca
  Needle ok = need("ab", 7, MODE_CI);
  ok.deadlineNs = ~0ull;
  CHECK(findInChars(ok, big.data(), big.size()) == -1);
  CHECK_FALSE(ok.expired);
}

// Heap simulado de 1 M de objetos con reloj falso: saltar un objeto ya visto cuesta kSkipCost y mirar uno nuevo kScanCost.
// Replica textObjCb con el TextWalk real. Plazos: pagina = 300 k objetos nuevos, salto = su propio plazo.
namespace {
constexpr uint64_t kSkipCost = 100, kScanCost = 1000;
struct Page { uint64_t scannedTo; bool cut, skipStalled; int64_t hit; };
Page walkPage(uint64_t from, uint64_t total, uint64_t walkBudget, uint64_t skipBudget, int64_t matchAt, uint64_t skipCost = kSkipCost) {
  uint64_t clock = 0;
  auto now = [&] { return clock; };
  TextWalk w;
  w.cur.from = from;
  w.begin(0, skipBudget);
  int64_t hit = -1;
  bool cut = false;
  for (uint64_t i = 1; i <= total; i++) {
    clock += w.cur.visited < from ? skipCost : kScanCost;  // el objeto i es "ya visto" si i <= from
    WalkStep st = w.onObject(now, walkBudget);
    if (st == WalkStep::Abort) { cut = true; break; }
    if (st == WalkStep::Skip) continue;
    if (static_cast<int64_t>(i) == matchAt) hit = static_cast<int64_t>(i);
  }
  return {w.cur.scannedTo(), cut, cut && w.cur.skipping(), hit};
}
}  // namespace

TEST_CASE("TextWalk: heap grande en paginas con el salto cobrado, la coincidencia tardia sale al continuar") {
  uint64_t after = 0;
  int pages = 0;
  int64_t found = -1;
  for (;;) {
    Page p = walkPage(after, 1'000'000, 300'000 * kScanCost, 200'000'000, 800'000);
    pages++;
    if (p.hit >= 0) found = p.hit;
    if (!p.cut) break;
    CHECK_FALSE(p.skipStalled);
    CHECK(p.scannedTo > after);  // cada pagina avanza aunque re-salte el prefijo: nunca cuelga
    after = p.scannedTo;
    REQUIRE(pages < 20);
  }
  CHECK(found == 800'000);
  CHECK(pages == 4);
}

TEST_CASE("TextWalk: regresion I1, el salto no gasta el plazo de la pagina") {
  // 900 k objetos ya vistos cuestan 90 M (> plazo de pagina de 50 M): si el salto gastara el plazo de la pagina, no habria
  // progreso. Con plazo propio (200 M) la pagina mira ~50 k objetos nuevos.
  Page p = walkPage(900'000, 1'000'000, 50'000'000, 200'000'000, -1);
  CHECK(p.cut);
  CHECK_FALSE(p.skipStalled);
  CHECK(p.scannedTo > 940'000);
  CHECK(p.scannedTo < 960'000);
}

TEST_CASE("TextWalk: el salto que no cabe en su plazo aborta sin progreso y sin cursor") {
  Page p = walkPage(900'000, 1'000'000, 300'000 * kScanCost, 1'000'000, -1);  // salto: 1 M de plazo, cuesta 90 M
  CHECK(p.cut);
  CHECK(p.skipStalled);
  CHECK(p.scannedTo == 900'000);  // nunca por debajo de from
}

TEST_CASE("TextWalk: sin coincidencias termina") {
  uint64_t after = 0;
  int pages = 0;
  for (;;) {
    Page p = walkPage(after, 500'000, 200'000 * kScanCost, 200'000'000, -1);
    pages++;
    REQUIRE(pages < 20);
    if (!p.cut) { CHECK(p.hit == -1); break; }
    CHECK(p.scannedTo > after);
    after = p.scannedTo;
  }
  CHECK(pages == 3);
}

TEST_CASE("WalkCursor: abortar en el objeto k deja scannedTo = k-1 (se repite), nunca por debajo de from") {
  WalkCursor c;
  c.from = 10;
  for (int i = 0; i < 3; i++) c.onObject();  // vence durante el salto: sin progreso, pero sin retroceder
  CHECK(c.scannedTo() == 10);
  WalkCursor d;
  for (int i = 0; i < 5; i++) d.onObject();  // objeto 5 en curso (tabla llena) -> 4 enteros
  CHECK(d.scannedTo() == 4);
  CHECK_FALSE(d.skipping());
}
