#include <cstring>
#include <string>
#include <vector>

#include "doctest.h"
#include "emitter.h"
#include "memwire.h"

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

// Parsea el payload de una trama de comando completa (u32 len | type | payload).
bool parse(const char* frame, insp::MemCmd& out, size_t cut = 0) {
  auto f = hex(frame);
  return insp::parseMemCmd(f[4], f.data() + 5, f.size() - 5 - cut, out);
}

struct R {  // lector minimo para decodificar la copia en los tests
  const std::vector<uint8_t>& b;
  size_t o;
  uint32_t u32() { uint32_t v = b[o] | b[o + 1] << 8 | b[o + 2] << 16 | static_cast<uint32_t>(b[o + 3]) << 24; o += 4; return v; }
  uint16_t u16() { uint16_t v = static_cast<uint16_t>(b[o] | b[o + 1] << 8); o += 2; return v; }
  std::string str() { uint32_t n = u32(); std::string s(b.begin() + o, b.begin() + o + n); o += n; return s; }
};
}  // namespace

using namespace insp;

TEST_CASE("REPLY_STATUS dorado") {
  std::vector<uint8_t> b;
  WireWriter w(b);
  writeReplyStatus(w, 7, 0, 3, 16, "ok");
  CHECK(b == hex("18000000 0c 07000000 00 03000000 1000000000000000 02000000 6f6b"));
}

TEST_CASE("AGENT_CAPS dorado") {
  std::vector<uint8_t> b;
  WireWriter w(b);
  writeAgentCaps(w, 3);
  CHECK(b == hex("05000000 0b 03000000"));
}

TEST_CASE("HEAP_OBJECT dorado") {
  std::vector<uint8_t> b;
  WireWriter w(b);
  beginHeapObject(w, 2, 5, "La;", 9, 16, kArrayLenNone, 0, 1);
  w.str("x"); w.str("I"); w.valueInt(7);
  w.end();
  CHECK(b == hex("39000000 0e 02000000 0500000000000000 03000000 4c613b 09000000 1000000000000000 ffffffff 00000000 0100 "
                 "01000000 78 01000000 49 02 07000000"));
}

TEST_CASE("HEAP_OBJECT con cola de duenos de campo") {
  std::vector<uint8_t> b;
  WireWriter w(b);
  beginHeapObject(w, 2, 5, "La;", 9, 16, kArrayLenNone, 0, 2);
  w.str("x"); w.str("I"); w.valueInt(7);
  w.str("d"); w.str("I"); w.valueInt(8);
  writeFieldOwners(w, {"La;", "Lb;"});
  w.end();
  // cola: k=2, "La;", "Lb;", indices 0 y 1
  CHECK(std::vector<uint8_t>(b.end() - 20, b.end()) ==
        hex("0200 03000000 4c613b 03000000 4c623b 0000 0100"));
}

TEST_CASE("HEAP_OBJECT vista de estaticos dorada") {
  std::vector<uint8_t> b;
  WireWriter w(b);
  beginHeapObject(w, 5, (1ull << 62) | 3, "La;", 9, 7, kArrayLenStatics, 0, 1);
  w.str("MODO"); w.str("Ljava/lang/String;"); w.valueString("prueba", 100);
  w.end();
  CHECK(b == hex("54000000 0e 05000000 0300000000000040 03000000 4c613b 09000000 0700000000000000 feffffff 00000000 0100 "
                 "04000000 4d4f444f 12000000 4c6a6176612f6c616e672f537472696e673b 08 00 06000000 707275656261"));
}

TEST_CASE("ALLOC_STATS dorado") {
  std::vector<uint8_t> b;
  WireWriter w(b);
  writeAllocStats(w, 3, 0, 1, 64, 2, 3, 4, 0, {{"La;", 5, 6}}, {{"La;", 5, 6, {{"La;", "m", 7, 9}}}});
  CHECK(b == hex("79000000 10 03000000 00 0100000000000000 40000000 0200000000000000 0300000000000000 0400000000000000 "
                 "0000000000000000 0100 03000000 4c613b 0500000000000000 0600000000000000 0100 03000000 4c613b "
                 "0500000000000000 0600000000000000 01 03000000 4c613b 01000000 6d 07000000 09000000"));
}

TEST_CASE("HEAP_FIND parsea") {
  MemCmd c;
  REQUIRE(parse("15000000 87 01000000 03000000 4c613b c8000000 03 2a000000", c));
  CHECK(c.type == CMD_HEAP_FIND);
  CHECK(c.reqId == 1);
  CHECK(c.classSig == "La;");
  CHECK(c.max == 200);
  CHECK(c.flags == 3);
  CHECK(c.hash == 42);
  REQUIRE(parse("15000000 87 02000000 03000000 4c613b 00000000 08 00000000", c));  // clases
  CHECK(c.flags == FIND_CLASSES);
}

TEST_CASE("HEAP_FIND texto parsea") {
  MemCmd c;
  REQUIRE(parse("1a000000 87 04000000 00000000 64000000 04 00000000 07 01 02000000 6678", c));
  CHECK(c.reqId == 4);
  CHECK(c.classSig.empty());
  CHECK(c.max == 100);
  CHECK(c.flags == FIND_TEXT);
  CHECK(c.where == 7);
  CHECK(c.mode == MODE_CI);
  CHECK(c.pattern == "fx");
}

TEST_CASE("HEAP_FIND texto: patron vacio, > 256 bytes o cola corta se rechaza") {
  MemCmd c;
  CHECK_FALSE(parse("18000000 87 04000000 00000000 64000000 04 00000000 07 01 00000000", c));  // vacio
  CHECK_FALSE(parse("1a000000 87 04000000 00000000 64000000 04 00000000 07 01 03000000 6678", c));  // n > bytes
  CHECK_FALSE(parse("1a000000 87 04000000 00000000 64000000 04 00000000 07 01 02000000 6678", c, 1));  // cola corta
  CHECK_FALSE(parse("1a000000 87 04000000 00000000 64000000 04 00000000 07 01 01000000 6678", c));  // bytes de sobra
  CHECK_FALSE(parse("15000000 87 04000000 00000000 64000000 04 00000000", c));  // falta la cola de texto
  std::vector<uint8_t> p = hex("04000000 00000000 64000000 04 00000000 07 01 01010000");  // n = 257
  p.insert(p.end(), 257, 'a');
  CHECK_FALSE(parseMemCmd(CMD_HEAP_FIND, p.data(), p.size(), c));
  p = hex("04000000 00000000 64000000 04 00000000 07 01 00010000");  // n = 256 cabe
  p.insert(p.end(), 256, 'a');
  CHECK(parseMemCmd(CMD_HEAP_FIND, p.data(), p.size(), c));
  CHECK(c.pattern.size() == 256);
}

TEST_CASE("otros comandos de memoria parsean") {
  MemCmd c;
  REQUIRE(parse("07000000 86 09000000 2c01", c));
  CHECK(c.reqId == 9);
  CHECK(c.top == 300);
  REQUIRE(parse("15000000 88 02000000 0500000000000000 ffffffff 00000000", c));
  CHECK(c.handle == 5);
  CHECK(c.index == kIndexSelf);
  CHECK(c.from == 0);
  REQUIRE(parse("0f000000 89 03000000 0500000000000000 6400", c));
  CHECK(c.handle == 5);
  CHECK(c.max == 100);
  REQUIRE(parse("0d000000 8a 04000000 40000000 10270000", c));
  CHECK(c.sampleEvery == 64);
  CHECK(c.maxMs == 10000);
  REQUIRE(parse("05000000 8b 05000000", c));
  CHECK(c.reqId == 5);
}

TEST_CASE("CLASSES parsea: modo retorno y modo interfaz") {
  MemCmd c;
  // modo retorno (1): reqId 7, inApp 1, from 0, limit 200, query "[B"
  REQUIRE(parse("13000000 a4 07000000 01 01 00000000 c800 02000000 5b42", c));
  CHECK(c.type == CMD_CLASSES);
  CHECK(c.reqId == 7);
  CHECK(c.mode == 1);  // MODE_RETURNS
  CHECK(c.all == 1);  // inApp
  CHECK(c.from == 0);
  CHECK(c.max == 200);  // limit
  CHECK(c.classSig == "[B");
  // modo interfaz (0): from 5, inApp 0, query "okhttp3.Interceptor"
  REQUIRE(parse("24000000 a4 03000000 00 00 05000000 c800 13000000 6f6b68747470332e496e746572636570746f72", c));
  CHECK(c.mode == 0);  // MODE_IMPLEMENTS
  CHECK(c.all == 0);
  CHECK(c.from == 5);
  CHECK(c.classSig == "okhttp3.Interceptor");
  // modo asignable (2): clase o interfaz por nombre
  REQUIRE(parse("13000000 a4 07000000 02 01 00000000 c800 02000000 5b42", c));
  CHECK(c.mode == 2);  // MODE_ASSIGNABLE
  // modo declares (3): nombre de metodo exacto
  REQUIRE(parse("13000000 a4 07000000 03 01 00000000 c800 02000000 5b42", c));
  CHECK(c.mode == 3);  // MODE_DECLARES
  // modo anotado (4): el filtro viaja en query
  REQUIRE(parse("13000000 a4 07000000 04 01 00000000 c800 02000000 5b42", c));
  CHECK(c.mode == 4);
  REQUIRE(parse("13000000 a4 07000000 05 01 00000000 c800 02000000 5b42", c));
  CHECK(c.mode == 5);  // MODE_ALL
  REQUIRE(parse("13000000 a4 07000000 06 01 00000000 c800 02000000 5b42", c));
  CHECK(c.mode == 6);  // MODE_NAME
  // mode > 6 se rechaza; cola corta/sobrante se rechaza
  CHECK_FALSE(parse("13000000 a4 07000000 07 01 00000000 c800 02000000 5b42", c));
  CHECK_FALSE(parse("13000000 a4 07000000 01 01 00000000 c800 02000000 5b42", c, 1));
}

TEST_CASE("reqId 0 o trama corta se rechazan") {
  MemCmd c;
  CHECK_FALSE(parse("07000000 86 00000000 2c01", c));
  CHECK_FALSE(parse("05000000 8b 00000000", c));
  CHECK_FALSE(parse("06000000 86 09000000 2c", c));
  CHECK_FALSE(parse("04000000 86 090000", c));
  CHECK_FALSE(parse("09000000 86 09000000 2c01 00", c));  // sobra
  for (size_t k = 1; k <= 20; k++) CHECK_FALSE(parse("15000000 87 01000000 03000000 4c613b c8000000 03 2a000000", c, k));
  uint8_t none = 0;
  CHECK_FALSE(parseMemCmd(0x85, &none, 0, c));  // no es de memoria
}

TEST_CASE("copia dorada") {
  std::vector<uint8_t> b;
  CopyWriter cw(b, 1 << 16);
  WireWriter* w = cw.root("ret", 0);
  REQUIRE(w);
  w->valueObject("La;", 1);
  cw.beginNodes();
  REQUIRE(cw.node("La;", 1, kArrayLenNone, 3));
  w = cw.field("x", "I", 0xFFFF);
  REQUIRE(w);
  w->valueInt(7);
  w = cw.field("s", "Ljava/lang/String;", 0xFFFF);
  REQUIRE(w);
  w->valueString("k", 100);
  w = cw.field("yo", "La;", 0);
  REQUIRE(w);
  w->valueObject("La;", 1);
  cw.endNode(3);
  CHECK(cw.finish(0, 1) == 122);
  CHECK(b == hex("01 00 03000000 726574 0000 09 03000000 4c613b 01000000 0100 03000000 4c613b 01000000 ffffffff 0300 "
                 "01000000 78 01000000 49 ffff 02 07000000 01000000 73 12000000 4c6a6176612f6c616e672f537472696e673b "
                 "ffff 08 00 01000000 6b 02000000 796f 03000000 4c613b 0000 09 03000000 4c613b 01000000"));
}

TEST_CASE("CopyWriter con tope de 64 bytes: no pasa, endNode parchea y la copia decodifica") {
  std::vector<uint8_t> b;
  CopyWriter cw(b, 64);
  WireWriter* w = cw.root("ret", 0);
  REQUIRE(w);
  w->valueObject("La;", 1);  // 7 + 4 + 8 (valor) -> 23 bytes con la cabecera
  cw.beginNodes();           // 25
  REQUIRE(cw.node("La;", 1, kArrayLenNone, 4));  // 42
  w = cw.field("x", "I", 0xFFFF);                 // 5 + 5 + 2 + 5 = 17 -> 59
  REQUIRE(w);
  w->valueInt(7);
  w = cw.field("s", "Ljava/lang/String;", 0xFFFF);  // la cabecera no cabe: nullptr
  CHECK(w == nullptr);
  CHECK(cw.field("y", "I", 0xFFFF) == nullptr);
  CHECK_FALSE(cw.node("Lb;", 2, kArrayLenNone, 1));  // no cabe otro nodo
  cw.endNode(2);
  size_t n = cw.finish(1, 1);
  CHECK(n == b.size());
  CHECK(n == 59);
  R r{b, 0};
  CHECK(b[0] == 1);
  CHECK(b[1] == (1 | kCopyCut));  // banderas parcheadas + corte
  r.o = 2;
  CHECK(r.str() == "ret");
  CHECK(r.u16() == 0);
  r.o += 1 + 4 + 3 + 4;  // value raiz
  CHECK(r.u16() == 1);   // nNodos real
  CHECK(r.str() == "La;");
  r.u32(); r.u32();
  CHECK(r.u16() == 1);  // nCampos parcheado: solo x
  CHECK(r.str() == "x");
  CHECK(r.str() == "I");
  CHECK(r.u16() == 0xFFFF);
  CHECK(b[r.o] == 2);
  CHECK(r.o + 5 == b.size());
}

TEST_CASE("CopyWriter: raiz que no cabe -> sin copia; raiz primitiva sin nodos") {
  std::vector<uint8_t> b;
  CopyWriter small(b, 8);
  CHECK(small.root("ret", 0xFFFF) == nullptr);
  CHECK(small.finish(0, 0) == 0);
  CHECK(b.empty());
  CopyWriter cw(b, 64);
  cw.root("ret", 0xFFFF)->valueInt(1);
  CHECK(cw.finish(0, 0) == 2 + 7 + 2 + 5 + 2);
  CopyWriter big(b = {}, 20);
  big.root("ret", 0xFFFF)->valueString("una cadena demasiado larga para el tope", 100);
  CHECK(big.finish(0, 0) == 0);
  CHECK(b.empty());
}

TEST_CASE("CopyWriter: el value que se pasa del tope se deshace y la copia sigue valida") {
  std::vector<uint8_t> b;
  CopyWriter cw(b, 80);
  cw.root("ret", 0)->valueObject("La;", 1);
  cw.beginNodes();
  REQUIRE(cw.node("La;", 1, kArrayLenNone, 2));
  cw.field("x", "I", 0xFFFF)->valueInt(7);
  WireWriter* w = cw.field("y", "I", 0xFFFF);  // la cabecera cabe (72), el value no
  REQUIRE(w);
  w->valueString("una cadena larga que se pasa del tope", 100);
  CHECK_FALSE(cw.node("Lbbbbbbbbbbbbbbbbbbbbbbbbbbb;", 2, kArrayLenNone, 1));
  CHECK(cw.finish(1, 1) == 59);
  CHECK(b.size() == 59);
  CHECK(b[1] == (1 | kCopyCut));
  R r{b, 2 + 7 + 2 + 12 + 2 + 7 + 8};
  CHECK(r.u16() == 1);  // solo x
}

TEST_CASE("CopyWriter: la raiz exacta al tope deja lugar a nNodos o no hay copia") {
  std::vector<uint8_t> b;
  CopyWriter cw(b, 20);  // cabecera 11 + STRING "abc" 9 = 20: nNodos (2) ya no cabe
  cw.root("ret", 0xFFFF)->valueString("abc", 100);
  CHECK(cw.finish(0, 0) == 0);
  CHECK(b.empty());
  CopyWriter ok(b, 22);
  ok.root("ret", 0xFFFF)->valueString("abc", 100);
  CHECK(ok.finish(0, 0) == 22);
  CHECK(b[1] == 0);
}

TEST_CASE("writeAllocStats recorta a los topes de u8 y a 1 MiB por trama") {
  std::vector<uint8_t> b;
  WireWriter w(b);
  MemSite site{"A", 1, 1, std::vector<MemFrame>(300, MemFrame{"C", "m", 1})};
  writeAllocStats(w, 1, 0, 0, 64, 0, 0, 0, 0, {}, {site});
  size_t o = 4 + 1 + 4 + 1 + 8 + 4 + 8 * 4 + 2 + 2 + (4 + 1 + 16);
  CHECK(b[o] == 255);  // frames recortados al u8
  b.clear();
  std::vector<MemRow> rows(70000, MemRow{"A", 1, 1});
  writeAllocStats(w, 1, 0, 0, 64, 0, 0, 0, 0, rows, {site});
  CHECK(b.size() <= kMemReplyMaxBytes);
  size_t n = 4 + 1 + 4 + 1 + 8 + 4 + 8 * 4;
  CHECK((b[n] | b[n + 1] << 8) < 0xFFFF);
  CHECK((b[n] | b[n + 1] << 8) > 40000);
}

TEST_CASE("parseMemCmd: MODULES y NATIVE_READ") {
  MemCmd c;
  uint8_t m[4] = {1, 0, 0, 0};
  CHECK(parseMemCmd(CMD_MODULES, m, 4, c));
  uint8_t r[16] = {1, 0, 0, 0, 0x34, 0x12, 0, 0, 0, 0, 0, 0, 0x10, 0, 0, 0};
  REQUIRE(parseMemCmd(CMD_NATIVE_READ, r, 16, c));
  CHECK(c.handle == 0x1234);
  CHECK(c.max == 16);
  CHECK_FALSE(parseMemCmd(CMD_NATIVE_READ, r, 15, c));
}

TEST_CASE("parseMemCmd: HANDLE_READ") {
  MemCmd c;
  // reqId 1, handle 0x1234, offset 0x40, len 0x1000
  uint8_t r[20] = {1, 0, 0, 0, 0x34, 0x12, 0, 0, 0, 0, 0, 0, 0x40, 0, 0, 0, 0, 0x10, 0, 0};
  REQUIRE(parseMemCmd(CMD_HANDLE_READ, r, 20, c));
  CHECK(c.handle == 0x1234);
  CHECK(c.from == 0x40);
  CHECK(c.max == 0x1000);
  CHECK_FALSE(parseMemCmd(CMD_HANDLE_READ, r, 19, c));  // trama corta
}

TEST_CASE("parseMemCmd: NATIVE_FIND") {
  MemCmd c;
  // reqId 1, max 5, modulo "lib" (u32 3), patron de 2 bytes
  uint8_t ok[] = {1, 0, 0, 0, 5, 0, 3, 0, 0, 0, 'l', 'i', 'b', 2, 0, 0xAA, 0xBB};
  REQUIRE(parseMemCmd(CMD_NATIVE_FIND, ok, sizeof ok, c));
  CHECK(c.max == 5);
  CHECK(c.classSig == "lib");
  CHECK(c.pattern == std::string("\xAA\xBB", 2));
  CHECK_FALSE(parseMemCmd(CMD_NATIVE_FIND, ok, sizeof ok - 1, c));
  uint8_t empty[] = {1, 0, 0, 0, 5, 0, 0, 0, 0, 0, 0, 0};  // patron de largo 0
  CHECK_FALSE(parseMemCmd(CMD_NATIVE_FIND, empty, sizeof empty, c));
}

TEST_CASE("parseMemCmd: PIN (modo 1 fijar, 2 soltar, 3 soltar todos)") {
  MemCmd c;
  uint8_t p[] = {1, 0, 0, 0, 1, 0x34, 0x12, 0, 0, 0, 0, 0, 0};
  REQUIRE(parseMemCmd(CMD_PIN, p, sizeof p, c));
  CHECK(c.flags == 1);
  CHECK(c.handle == 0x1234);
  p[4] = 3;
  CHECK(parseMemCmd(CMD_PIN, p, sizeof p, c));
  p[4] = 4;
  CHECK_FALSE(parseMemCmd(CMD_PIN, p, sizeof p, c));
  uint8_t z[] = {1, 0, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0};
  CHECK_FALSE(parseMemCmd(CMD_PIN, z, sizeof z, c));  // unpin con handle 0 no vale: solo el modo 3 suelta todos
  z[4] = 1;
  CHECK_FALSE(parseMemCmd(CMD_PIN, z, sizeof z, c));
  z[4] = 3;
  CHECK(parseMemCmd(CMD_PIN, z, sizeof z, c));
  p[4] = 1;
  CHECK_FALSE(parseMemCmd(CMD_PIN, p, sizeof p - 1, c));
}

TEST_CASE("REPLY_STATUS: cursor opcional como cola u32 (scannedTo); sin cursor la trama de siempre") {
  std::vector<uint8_t> a, b;
  { insp::WireWriter w(a); insp::writeReplyStatus(w, 7, 5, 0, 16, "ok"); }
  { insp::WireWriter w(b); insp::writeReplyStatus(w, 7, 5, 0, 16, "ok", 4000); }
  CHECK(a == hex("18000000 0c 07000000 05 00000000 1000000000000000 02000000 6f6b"));
  CHECK(b == hex("1c000000 0c 07000000 05 00000000 1000000000000000 02000000 6f6b a00f0000"));
}

TEST_CASE("parseMemCmd: NATIVE_FIND cola opcional from/to/after") {
  MemCmd c;
  uint8_t base[] = {1, 0, 0, 0, 5, 0, 3, 0, 0, 0, 'l', 'i', 'b', 2, 0, 0xAA, 0xBB};
  REQUIRE(parseMemCmd(CMD_NATIVE_FIND, base, sizeof base, c));  // trama vieja: sin cola
  CHECK(c.addrFrom == 0); CHECK(c.addrTo == 0); CHECK(c.addrAfter == 0);
  uint8_t full[sizeof base + 24];
  std::memcpy(full, base, sizeof base);
  uint64_t v[3] = {0x1000, 0x2000, 0x1800};
  std::memcpy(full + sizeof base, v, 24);
  REQUIRE(parseMemCmd(CMD_NATIVE_FIND, full, sizeof full, c));
  CHECK(c.addrFrom == 0x1000); CHECK(c.addrTo == 0x2000); CHECK(c.addrAfter == 0x1800);
  CHECK_FALSE(parseMemCmd(CMD_NATIVE_FIND, full, sizeof full - 1, c));  // cola a medias
}

TEST_CASE("parseMemCmd: DEX_SCAN max 1..64, flags bit0 = all, from/to") {
  MemCmd c;
  uint8_t ok[4 + 2 + 1 + 16] = {1, 0, 0, 0, 5, 0, 1};
  uint64_t v[2] = {0x1000, 0x2000};
  std::memcpy(ok + 7, v, 16);
  REQUIRE(parseMemCmd(CMD_DEX_SCAN, ok, sizeof ok, c));
  CHECK(c.max == 5); CHECK(c.all == 1); CHECK(c.addrFrom == 0x1000); CHECK(c.addrTo == 0x2000);
  CHECK_FALSE(parseMemCmd(CMD_DEX_SCAN, ok, sizeof ok - 1, c));
  ok[4] = 0;
  CHECK_FALSE(parseMemCmd(CMD_DEX_SCAN, ok, sizeof ok, c));  // max 0
  ok[4] = 65;
  CHECK_FALSE(parseMemCmd(CMD_DEX_SCAN, ok, sizeof ok, c));
}
