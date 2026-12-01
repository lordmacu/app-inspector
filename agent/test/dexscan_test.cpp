#include <cstdint>
#include <vector>

#include "dexscan.h"
#include "doctest.h"

namespace {

// Bytes little-endian de una secuencia de unidades de codigo de 16 bits.
std::vector<uint8_t> code(std::initializer_list<uint16_t> units) {
  std::vector<uint8_t> b;
  for (uint16_t u : units) { b.push_back(static_cast<uint8_t>(u)); b.push_back(static_cast<uint8_t>(u >> 8)); }
  return b;
}

std::vector<insp::ReturnSite> scan(const std::vector<uint8_t>& b) { return insp::findReturns(b.data(), b.size()); }

}  // namespace

TEST_CASE("const/4 + return v0 -> un sitio I reg 0") {
  auto r = scan(code({0x0012, 0x000f}));  // const/4 v0, #0 ; return v0
  REQUIRE(r.size() == 1);
  CHECK(r[0].location == 1);
  CHECK(r[0].reg == 0);
  CHECK(r[0].kind == 'I');
}

TEST_CASE("return-void") {
  auto r = scan(code({0x0000, 0x000e}));  // nop ; return-void
  REQUIRE(r.size() == 1);
  CHECK(r[0].location == 1);
  CHECK(r[0].reg == 0);
  CHECK(r[0].kind == 'V');
}

TEST_CASE("return-wide") {
  // const-wide/16 v2, #7 (2 unidades) ; return-wide v2
  auto r = scan(code({0x0216, 0x0007, 0x0210}));
  REQUIRE(r.size() == 1);
  CHECK(r[0].location == 2);
  CHECK(r[0].reg == 2);
  CHECK(r[0].kind == 'J');
}

TEST_CASE("return-object") {
  // iget-object v0, v1, field@3 (22c: 2 unidades) ; return-object v0
  auto r = scan(code({0x1054, 0x0003, 0x0011}));
  REQUIRE(r.size() == 1);
  CHECK(r[0].location == 2);
  CHECK(r[0].reg == 0);
  CHECK(r[0].kind == 'L');
}

TEST_CASE("packed-switch con payload despues de un return") {
  // 0: packed-switch v0, +6 (31t, 3 unidades)
  // 3: const/4 v0, #1 ; 4: return v0 ; 5: nop (alineacion)
  // 6: payload packed-switch: ident 0x0100, size=2, first_key (2 unidades), targets 2x2 unidades = 8 unidades
  //    los targets tienen 0x000f / 0x0011 adentro: no deben confundirse con return/return-object.
  // 14: return-object v3
  auto r = scan(code({0x002b, 0x0006, 0x0000, 0x0112, 0x000f, 0x0000,
                      0x0100, 0x0002, 0x0000, 0x0000, 0x000f, 0x0000, 0x0011, 0x0000,
                      0x0311}));
  REQUIRE(r.size() == 2);
  CHECK(r[0].location == 4);
  CHECK(r[0].kind == 'I');
  CHECK(r[1].location == 14);
  CHECK(r[1].reg == 3);
  CHECK(r[1].kind == 'L');
}

TEST_CASE("sparse-switch y fill-array-data se saltan") {
  // 0: return-void
  // 1: sparse-switch payload: 0x0200, size=1, keys 1x2, targets 1x2 -> 2 + 4 = 6 unidades (keys con 0x000e)
  // 7: fill-array-data payload: 0x0300, width=1, size=3 (u32) -> 4 + (3*1+1)/2 = 6 unidades (datos 0x0e 0x0f 0x10)
  // 13: return v5
  auto r = scan(code({0x000e,
                      0x0200, 0x0001, 0x000e, 0x0000, 0x000f, 0x0000,
                      0x0300, 0x0001, 0x0003, 0x0000, 0x0f0e, 0x0010,
                      0x050f}));
  REQUIRE(r.size() == 2);
  CHECK(r[0].location == 0);
  CHECK(r[0].kind == 'V');
  CHECK(r[1].location == 13);
  CHECK(r[1].reg == 5);
  CHECK(r[1].kind == 'I');
}

TEST_CASE("instrucciones largas: invoke 35c, const-wide 51l, invoke-polymorphic 45cc") {
  // 0: invoke-static {}, meth@0 (3) ; 3: const-wide v0, #0x000f000f000f000f (5) ; 8: invoke-polymorphic (4)
  // 12: return-wide v0
  auto r = scan(code({0x0071, 0x0000, 0x0000,
                      0x0018, 0x000f, 0x000f, 0x000f, 0x000f,
                      0x00fa, 0x000f, 0x0000, 0x000f,
                      0x0010}));
  REQUIRE(r.size() == 1);
  CHECK(r[0].location == 12);
  CHECK(r[0].kind == 'J');
}

TEST_CASE("codigo truncado o vacio no revienta") {
  CHECK(scan(code({})).empty());
  CHECK(insp::findReturns(nullptr, 0).empty());
  auto odd = code({0x000e});
  odd.push_back(0x0f);  // byte suelto al final
  CHECK(insp::findReturns(odd.data(), odd.size()).size() == 1);
  CHECK(scan(code({0x0071, 0x0000})).empty());          // invoke cortado
  CHECK(scan(code({0x0100, 0x7fff, 0x0000})).empty());   // payload que se sale del codigo
}

TEST_CASE("0x73 return-void-no-barrier cuenta como return-void") {
  auto r = scan(code({0x0073}));
  REQUIRE(r.size() == 1);
  CHECK(r[0].kind == 'V');
}

TEST_CASE("opcode quick 0xe9 (invoke-virtual-quick, 3 unidades) no desalinea") {
  // 0: invoke-virtual-quick con operandos 0x000f/0x0011 ; 3: return v1
  auto r = scan(code({0x00e9, 0x000f, 0x0011, 0x010f}));
  REQUIRE(r.size() == 1);
  CHECK(r[0].location == 3);
  CHECK(r[0].reg == 1);
}

TEST_CASE("const/16 v1, #0x100: el operando 0x0100 no es un payload") {
  // 0: const/16 v1, #0x100 ; 2: return v1
  auto r = scan(code({0x0113, 0x0100, 0x010f}));
  REQUIRE(r.size() == 1);
  CHECK(r[0].location == 2);
  CHECK(r[0].kind == 'I');
}

TEST_CASE("fill-array-data con largo enorme no revienta (se compara en 64 bits)") {
  CHECK(scan(code({0x000e, 0x0300, 0xffff, 0xffff, 0xffff})).size() == 1);
}

TEST_CASE("isBranchTarget: bucles a la location 0") {
  // 0: nop ; 1: goto -1 (a 0)
  auto loop = code({0x0000, 0xff28});
  CHECK(insp::isBranchTarget(loop.data(), loop.size(), 0));
  // 0: if-eqz v0, +4 (a 4) ; 2: goto/16 -2 (a 0) ; 4: return-void  -> 0 y 4 son destinos; 3 no
  auto g16 = code({0x0038, 0x0004, 0x0029, 0xfffe, 0x000e});
  CHECK(insp::isBranchTarget(g16.data(), g16.size(), 0));
  CHECK(insp::isBranchTarget(g16.data(), g16.size(), 4));
  CHECK_FALSE(insp::isBranchTarget(g16.data(), g16.size(), 3));
  // goto/32 +0 (a si mismo, en 0)
  auto g32 = code({0x002a, 0x0000, 0x0000});
  CHECK(insp::isBranchTarget(g32.data(), g32.size(), 0));
  // sin saltos
  auto plain = code({0x0012, 0x000f});
  CHECK_FALSE(insp::isBranchTarget(plain.data(), plain.size(), 0));
  // 2: packed-switch v0, +4 (payload en 6) con destinos -2 (a 0) y +3 (a 5)
  auto sw = code({0x0000, 0x0000, 0x002b, 0x0004, 0x0000, 0x000e,
                  0x0100, 0x0002, 0x0000, 0x0000, 0xfffe, 0xffff, 0x0003, 0x0000});
  CHECK(insp::isBranchTarget(sw.data(), sw.size(), 0));
  CHECK(insp::isBranchTarget(sw.data(), sw.size(), 5));
  CHECK_FALSE(insp::isBranchTarget(sw.data(), sw.size(), 1));
  // sparse-switch: 0: sparse-switch v0, +4 (payload en 4) ; 3: return-void ; payload: 1 clave, destino 0 (a 0)
  auto sp = code({0x002c, 0x0004, 0x0000, 0x000e, 0x0200, 0x0001, 0x0007, 0x0000, 0x0000, 0x0000});
  CHECK(insp::isBranchTarget(sp.data(), sp.size(), 0));
}
