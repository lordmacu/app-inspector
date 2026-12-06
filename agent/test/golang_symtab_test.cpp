#include "doctest.h"
#include "golang_symtab.h"

#include <cstring>
#include <vector>

using namespace insp;

namespace {
void putU32(std::vector<uint8_t>& b, size_t off, uint32_t v) { std::memcpy(b.data() + off, &v, 4); }
void putU64(std::vector<uint8_t>& b, size_t off, uint64_t v) { std::memcpy(b.data() + off, &v, 8); }
void putStr(std::vector<uint8_t>& b, size_t off, const char* s) { std::memcpy(b.data() + off, s, std::strlen(s) + 1); }

// pclntab Go 1.20 (magic 0xfffffff1): functab de pares uint32, entryoff relativo a textStart, _func.entryOff/nameOff u32.
std::vector<uint8_t> buildV118() {
  std::vector<uint8_t> b(300, 0);
  putU32(b, 0, 0xfffffff1U);
  b[6] = 1;  // minLC
  b[7] = 8;  // ptrSize
  putU64(b, 8, 2);          // nfunc
  putU64(b, 16, 1);         // nfiles
  putU64(b, 24, 0x400000);  // textStart
  putU64(b, 32, 200);       // funcnameOffset
  putU64(b, 40, 0);         // cuOffset
  putU64(b, 48, 0);         // filetabOffset
  putU64(b, 56, 0);         // pctabOffset
  putU64(b, 64, 72);        // pclnOffset (functab); los funcoff son RELATIVOS a este offset, no al inicio del pclntab
  // functab: nfunc+1 entradas de 8 B {entryoff u32, funcoff u32}; en 72..96 (3 entradas)
  putU32(b, 72, 0);    putU32(b, 76, 24);  // func0 en 0x400000, _func en pclnOff(72)+24 = 96
  putU32(b, 80, 0x30); putU32(b, 84, 36);  // func1 en 0x400030, _func en pclnOff(72)+36 = 108
  putU32(b, 88, 0x60); putU32(b, 92, 0);   // centinela: textEnd 0x400060
  // _func: entryOff u32, nameOff u32
  putU32(b, 96, 0);     putU32(b, 100, 0);   // func0 nameOff 0
  putU32(b, 108, 0x30); putU32(b, 112, 10);  // func1 nameOff 10
  putStr(b, 200, "main.main");            // en funcnameOffset(200), 10 B con el null
  putStr(b, 210, "crypto/sha256.block");  // en 200 + 10
  return b;
}

// pclntab Go 1.16/1.17 (magic 0xfffffffa): sin textStart, functab de pares uintptr, _func.entry uintptr + nameOff u32.
std::vector<uint8_t> buildV116() {
  std::vector<uint8_t> b(300, 0);
  putU32(b, 0, 0xfffffffaU);
  b[6] = 1;
  b[7] = 8;
  putU64(b, 8, 1);     // nfunc
  putU64(b, 16, 0);    // nfiles
  putU64(b, 24, 200);  // funcnameOffset
  putU64(b, 32, 0);    // cuOffset
  putU64(b, 40, 0);    // filetabOffset
  putU64(b, 48, 0);    // pctabOffset
  putU64(b, 56, 64);   // pclnOffset; funcoff relativo a este offset
  // functab: 2 entradas de 16 B {entry u64, funcoff u64}; en 64..96
  putU64(b, 64, 0x500000); putU64(b, 72, 32);    // func0 en 0x500000, _func en pclnOff(64)+32 = 96
  putU64(b, 80, 0x500040); putU64(b, 88, 0);     // centinela: textEnd 0x500040
  putU64(b, 96, 0x500000); putU32(b, 104, 0);    // _func.entry (ptrSize), nameOff u32 en +8
  putStr(b, 200, "runtime.main");
  return b;
}
}  // namespace

TEST_CASE("goParsePclntab: Go 1.18+ (textStart + functab u32)") {
  auto b = buildV118();
  GoPcln t = goParsePclntab(b.data(), b.size());
  REQUIRE(t.ok);
  REQUIRE(t.funcs.size() == 2);
  CHECK(t.funcs[0].entry == 0x400000);
  CHECK(t.funcs[0].name == "main.main");
  CHECK(t.funcs[1].entry == 0x400030);
  CHECK(t.funcs[1].name == "crypto/sha256.block");
  CHECK(t.textEnd == 0x400060);
}

TEST_CASE("goParsePclntab: Go 1.16/1.17 (functab uintptr, entry absoluto)") {
  auto b = buildV116();
  GoPcln t = goParsePclntab(b.data(), b.size());
  REQUIRE(t.ok);
  REQUIRE(t.funcs.size() == 1);
  CHECK(t.funcs[0].entry == 0x500000);
  CHECK(t.funcs[0].name == "runtime.main");
  CHECK(t.textEnd == 0x500040);
}

TEST_CASE("goFuncAt: la funcion que contiene el pc, o vacio fuera del .text") {
  GoPcln t = goParsePclntab(buildV118().data(), 300);
  REQUIRE(t.ok);
  CHECK(goFuncAt(t, 0x400000) == "main.main");
  CHECK(goFuncAt(t, 0x40002f) == "main.main");
  CHECK(goFuncAt(t, 0x400030) == "crypto/sha256.block");
  CHECK(goFuncAt(t, 0x40005f) == "crypto/sha256.block");
  CHECK(goFuncAt(t, 0x400060).empty());  // == textEnd: fuera
  CHECK(goFuncAt(t, 0x3fffff).empty());  // antes de la primera
}

TEST_CASE("goParsePclntab: magic desconocido, pad roto, ptrSize != 8 -> no ok (fallback a +0xOFF)") {
  auto b = buildV118();
  auto bad = b;
  putU32(bad, 0, 0xfffffffbU);  // Go <= 1.15: no soportado
  CHECK_FALSE(goParsePclntab(bad.data(), bad.size()).ok);
  bad = b;
  bad[4] = 1;  // pad no cero
  CHECK_FALSE(goParsePclntab(bad.data(), bad.size()).ok);
  bad = b;
  bad[7] = 4;  // ptrSize 4 (32 bits): no soportado
  CHECK_FALSE(goParsePclntab(bad.data(), bad.size()).ok);
  CHECK_FALSE(goParsePclntab(b.data(), 4).ok);  // buffer demasiado corto
  CHECK_FALSE(goParsePclntab(nullptr, 0).ok);
}

TEST_CASE("goParsePclntab: funcoff que hace DAR LA VUELTA al offset -> no ok (la guarda, no el off+4>n del parser base)") {
  auto b = buildV116();
  // nameAt = pclnOff(64) + funcoff + 8. Con funcoff = 2^64-74, nameAt = 2^64-2 y nameAt+4 da la vuelta a 2 (< n): el
  // chequeo `off+4 > n` de rdU32 (parser base) lo deja pasar y leeria fuera; solo la guarda `funcoff > n` lo rechaza.
  putU64(b, 72, 0xFFFFFFFFFFFFFFB6ULL);  // 2^64 - 74
  CHECK_FALSE(goParsePclntab(b.data(), b.size()).ok);
}

TEST_CASE("goParsePclntab: pclnOff disparatado -> no ok, valida el functab ANTES de la 1ª lectura (sin leer fuera)") {
  // Un candidato posterior malformado (lo alcanza goScanPclntab) con pclnOff enorme: la 1ª lectura del functab se haria en
  // pclnOff y el off+8>n de rdU64 DA LA VUELTA (no detecta el desborde) -> leeria fuera y colgaria el proceso inspeccionado.
  auto b = buildV116();
  putU64(b, 56, 0xFFFFFFFFFFFFFFFCULL);  // pclnOff en V116 (offset 56): e+8 daria la vuelta a 4 (< n)
  CHECK_FALSE(goParsePclntab(b.data(), b.size()).ok);
  auto v = buildV118();
  putU64(v, 64, 0xFFFFFFFFFFFFFFFCULL);  // pclnOff en V118 (offset 64)
  CHECK_FALSE(goParsePclntab(v.data(), v.size()).ok);
}

TEST_CASE("goScanPclntab: reanuda tras un header que casa la firma pero no parsea") {
  auto good = buildV118();
  // Header falso delante: firma válida pero nfunc disparatado -> goParsePclntab falla; el real va justo después.
  std::vector<uint8_t> fake(72, 0);
  putU32(fake, 0, 0xfffffff1U);
  fake[6] = 1;
  fake[7] = 8;
  putU64(fake, 8, 0xFFFFFFFFULL);  // nfunc absurdo -> !ok (nfunc > n/8)
  std::vector<uint8_t> buf(fake.begin(), fake.end());
  buf.insert(buf.end(), good.begin(), good.end());
  GoPcln t = goScanPclntab(buf.data(), buf.size());
  REQUIRE(t.ok);  // no abandonó el buffer en el header falso
  CHECK(t.funcs.size() == 2);
  CHECK(t.funcs[1].name == "crypto/sha256.block");
  CHECK_FALSE(goScanPclntab(nullptr, 0).ok);
}

TEST_CASE("goScanPclntab: tabla valida cortada por el final reporta el offset de su cabecera (para reintentar desde ahi)") {
  std::vector<uint8_t> buf(64, 0xAB);  // relleno antes de la tabla
  auto good = buildV118();
  buf.insert(buf.end(), good.begin(), good.end());
  // Buffer cortado a mitad de la tabla (como un trozo topado a 64 MiB): la cabecera en 64 es valida pero el functab no cabe.
  size_t cut = 64 + 80;
  size_t at = 0;
  GoPcln t = goScanPclntab(buf.data(), cut, &at);
  CHECK_FALSE(t.ok);
  CHECK(at == 64);  // el llamador reintenta leyendo desde esta direccion con una ventana completa
  // Con el buffer entero (el reintento) parsea.
  size_t at2 = 0;
  GoPcln full = goScanPclntab(buf.data(), buf.size(), &at2);
  REQUIRE(full.ok);
  CHECK(full.funcs.size() == 2);
}

TEST_CASE("goFindPclntab: localiza el pcHeader por firma dentro de un buffer mayor") {
  auto pcln = buildV118();
  std::vector<uint8_t> rodata(64, 0xAB);  // relleno antes
  rodata.insert(rodata.end(), pcln.begin(), pcln.end());
  CHECK(goFindPclntab(rodata.data(), rodata.size()) == 64);
  std::vector<uint8_t> noise(128, 0x11);
  CHECK(goFindPclntab(noise.data(), noise.size()) == SIZE_MAX);
}
