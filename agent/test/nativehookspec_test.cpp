#include "doctest.h"
#include "nativehookspec.h"

using namespace insp;

TEST_CASE("parseHexPattern: válido, espacios, impar, no-hex, tope") {
  std::vector<uint8_t> out;
  CHECK(parseHexPattern("deadbeef", out));
  CHECK(out == std::vector<uint8_t>{0xde, 0xad, 0xbe, 0xef});
  CHECK(parseHexPattern("de ad be ef", out));
  CHECK(out.size() == 4);
  CHECK(parseHexPattern("00", out));
  CHECK_FALSE(parseHexPattern("", out));
  CHECK_FALSE(parseHexPattern("abc", out));   // impar
  CHECK_FALSE(parseHexPattern("gg", out));     // no hex
  CHECK_FALSE(parseHexPattern("0xff", out));   // la 'x' no es hex
  std::string long129(130, 'a');               // 65 bytes > 64
  CHECK_FALSE(parseHexPattern(long129, out));
  std::string max128(128, 'a');                // 64 bytes = tope
  CHECK(parseHexPattern(max128, out));
  CHECK(out.size() == 64);
}

TEST_CASE("parseDumpSpec: vacío = x0..x7, lista, deref, errores") {
  std::vector<DumpReg> out;
  std::string err;
  CHECK(parseDumpSpec("", out, err));
  CHECK(out.size() == 8);
  CHECK(out[0].reg == 0);
  CHECK(out[7].reg == 7);
  CHECK(out[0].bytes == 0);

  CHECK(parseDumpSpec("x0:32,x1:16", out, err));
  CHECK(out.size() == 2);
  CHECK(out[0].reg == 0);
  CHECK(out[0].bytes == 32);
  CHECK(out[1].reg == 1);
  CHECK(out[1].bytes == 16);

  CHECK(parseDumpSpec("x3", out, err));  // sin deref
  CHECK(out.size() == 1);
  CHECK(out[0].reg == 3);
  CHECK(out[0].bytes == 0);

  CHECK(parseDumpSpec("x0:256", out, err));  // tope de deref
  CHECK(out[0].bytes == 256);

  CHECK_FALSE(parseDumpSpec("x8:16", out, err));   // registro fuera de rango
  CHECK_FALSE(parseDumpSpec("y0:16", out, err));   // no es xN
  CHECK_FALSE(parseDumpSpec("x0:257", out, err));  // deref > 256
  CHECK_FALSE(parseDumpSpec("x0:", out, err));     // deref vacío
}

TEST_CASE("parseLoc: patrón, absoluta, módulo+offset") {
  NhookLoc p = parseLoc("deadbeef");
  CHECK(p.ok);
  CHECK(p.kind == NhookLocKind::Pattern);
  CHECK(p.pattern.size() == 4);

  NhookLoc a = parseLoc("0x7f12340000");
  CHECK(a.ok);
  CHECK(a.kind == NhookLocKind::Absolute);
  CHECK(a.value == 0x7f12340000ULL);

  NhookLoc o = parseLoc("+0x1a2c");
  CHECK(o.ok);
  CHECK(o.kind == NhookLocKind::ModuleOffset);
  CHECK(o.value == 0x1a2c);

  CHECK_FALSE(parseLoc("0xzz").ok);
  CHECK_FALSE(parseLoc("abc").ok);  // patrón impar
}

static const char* kMaps =
    "1000-2000 r-xp 00000000 00:00 0 /data/app/libfoo.so\n"
    "2000-3000 r--p 00001000 00:00 0 /data/app/libfoo.so\n"
    "3000-4000 r-xp 00002000 00:00 0 /data/app/libfoo.so\n"
    "5000-6000 r-xp 00000000 00:00 0 /system/lib64/libbar.so\n"
    "6000-7000 rw-p 00000000 00:00 0 [anon]\n";

TEST_CASE("execRegionsInRanges: solo las 'x' dentro del rango del módulo, recortadas") {
  auto r = execRegionsInRanges(kMaps, {{0x1000, 0x4000}});
  REQUIRE(r.size() == 2);
  CHECK(r[0] == std::make_pair<uint64_t, uint64_t>(0x1000, 0x2000));
  CHECK(r[1] == std::make_pair<uint64_t, uint64_t>(0x3000, 0x4000));
  auto c = execRegionsInRanges(kMaps, {{0x1800, 0x3800}});  // recorta los extremos
  REQUIRE(c.size() == 2);
  CHECK(c[0].first == 0x1800);
  CHECK(c[1].second == 0x3800);
  CHECK(execRegionsInRanges(kMaps, {{0x9000, 0xa000}}).empty());
  CHECK(execRegionsInRanges(kMaps, {}).empty());
}

TEST_CASE("rangeExecutable: cae en una región 'x'") {
  CHECK(rangeExecutable(kMaps, 0x1000, 4));
  CHECK(rangeExecutable(kMaps, 0x3500, 1));
  CHECK_FALSE(rangeExecutable(kMaps, 0x2000, 1));   // r-- no es ejecutable
  CHECK_FALSE(rangeExecutable(kMaps, 0x1fff, 2));   // cruza dos regiones
  CHECK_FALSE(rangeExecutable(kMaps, 0x9000, 1));   // no mapeado
  CHECK_FALSE(rangeExecutable(kMaps, 0x1000, 0));   // len 0
}

TEST_CASE("findPattern: offsets de las coincidencias") {
  const uint8_t buf[] = {0x11, 0x04, 0x00, 0x1e, 0x04, 0x00, 0x1e, 0x99};
  const uint8_t pat[] = {0x04, 0x00, 0x1e};
  auto hits = findPattern(buf, sizeof buf, pat, sizeof pat);
  REQUIRE(hits.size() == 2);
  CHECK(hits[0] == 1);
  CHECK(hits[1] == 4);
  CHECK(findPattern(buf, sizeof buf, pat, 0).empty());
  const uint8_t none[] = {0xaa, 0xbb};
  CHECK(findPattern(buf, sizeof buf, none, sizeof none).empty());
}

TEST_CASE("parseDumpSpec modo hardware: x0..x30, sp, pc") {
  std::vector<DumpReg> out;
  std::string err;
  CHECK(parseDumpSpec("x8:16,x30,sp:32,pc", out, err, kNhookMaxRegHw));
  REQUIRE(out.size() == 4);
  CHECK(out[0].reg == 8);
  CHECK(out[1].reg == 30);
  CHECK(out[2].reg == 31);
  CHECK(out[3].reg == 32);
  CHECK_FALSE(parseDumpSpec("x31", out, err, kNhookMaxRegHw));
  CHECK_FALSE(parseDumpSpec("sp", out, err));  // inline no admite sp
  CHECK_FALSE(parseDumpSpec("x10", out, err));
}

TEST_CASE("parseDumpSpec: deref encadenado xN->+OFF->+OFF:bytes") {
  std::vector<DumpReg> out;
  std::string err;
  CHECK(parseDumpSpec("x2->+0xc10:256", out, err, kNhookMaxRegHw));
  REQUIRE(out.size() == 1);
  CHECK(out[0].reg == 2);
  CHECK(out[0].hops == std::vector<int64_t>{0xc10});
  CHECK(out[0].bytes == 256);

  CHECK(parseDumpSpec("x0->+12->+0:64,x24,x0:256", out, err, kNhookMaxRegHw));
  REQUIRE(out.size() == 3);
  CHECK(out[0].hops == std::vector<int64_t>{12, 0});
  CHECK(out[0].bytes == 64);
  CHECK(out[1].reg == 24);
  CHECK(out[1].hops.empty());
  CHECK(out[1].bytes == 0);
  CHECK(out[2].hops.empty());
  CHECK(out[2].bytes == 256);

  CHECK(parseDumpSpec("x0->+1->+2->+3->+4:8", out, err, kNhookMaxRegHw));
  CHECK(out[0].hops.size() == 4);

  CHECK_FALSE(parseDumpSpec("x2->+0xc10", out, err, kNhookMaxRegHw));
  CHECK(err.find("flecha") != std::string::npos);
  CHECK_FALSE(parseDumpSpec("x0->:256", out, err, kNhookMaxRegHw));
  CHECK(err.find("vac") != std::string::npos);
  CHECK_FALSE(parseDumpSpec("x2->+zz:256", out, err, kNhookMaxRegHw));
  CHECK(err.find("offset") != std::string::npos);
  CHECK_FALSE(parseDumpSpec("x0->+1->+2->+3->+4->+5:8", out, err, kNhookMaxRegHw));
  CHECK(err.find("4 saltos") != std::string::npos);
}

TEST_CASE("nhookAddrProblem: alineación de instrucción y tramo parcheado ejecutable") {
  CHECK(nhookAddrProblem(kMaps, 0x1000, false, 4).empty());
  CHECK(nhookAddrProblem(kMaps, 0x1001, false, 4).find("alineada") != std::string::npos);  // a mitad de instrucción arm64
  CHECK(nhookAddrProblem(kMaps, 0x1002, true, 4).find("alineada") != std::string::npos);   // hw tampoco: redondearía
  CHECK_FALSE(nhookAddrProblem(kMaps, 0x1ff8, false, 4).empty());  // inline reescribe 16 B: cruza a la región r--
  CHECK(nhookAddrProblem(kMaps, 0x1ffc, true, 4).empty());         // hw no reescribe: basta la instrucción
  CHECK_FALSE(nhookAddrProblem(kMaps, 0x2000, true, 4).empty());   // no ejecutable
  CHECK(nhookAddrProblem(kMaps, 0x1001, false, 1).empty());        // x86_64: longitud variable, no se puede exigir
}
