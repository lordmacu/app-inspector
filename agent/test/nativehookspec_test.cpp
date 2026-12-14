#include "doctest.h"
#include "nativehookspec.h"

#include <cstring>
#include <map>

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

  CHECK(parseDumpSpec("x0:8192", out, err));  // tope de deref
  CHECK(out[0].bytes == 8192);

  CHECK_FALSE(parseDumpSpec("x8:16", out, err));   // registro fuera de rango
  CHECK_FALSE(parseDumpSpec("y0:16", out, err));   // no es xN
  CHECK_FALSE(parseDumpSpec("x0:8193", out, err));  // deref > 8192
  CHECK_FALSE(parseDumpSpec("x0:", out, err));     // deref vacío
}

TEST_CASE("parseDumpSpec: token `ret` (captura-en-retorno) solo con hw (maxReg alto)") {
  std::vector<DumpReg> out;
  std::string err;
  CHECK(parseDumpSpec("x0,x1:16,ret", out, err, kNhookMaxRegHw));  // hw: x0, x1:16 y el centinela ret
  REQUIRE(out.size() == 3);
  CHECK(out[0].reg == 0);
  CHECK(out[1].reg == 1);
  CHECK(out[1].bytes == 16);
  CHECK(out[2].reg == kNhookRetReg);
  CHECK(out[2].bytes == 0);
  CHECK(parseDumpSpec("ret", out, err, kNhookMaxRegHw));  // ret suelto vale en hw
  REQUIRE(out.size() == 1);
  CHECK(out[0].reg == kNhookRetReg);
  CHECK_FALSE(parseDumpSpec("x0,ret", out, err));  // sin maxReg alto (x0..x7, inline/ default): ret no vale
  CHECK(err.find("ret") != std::string::npos);
}

TEST_CASE("parseDumpSpec: opcion `max=N` (presupuesto/ritmo a medida) convive con los registros") {
  std::vector<DumpReg> out;
  std::string err;
  uint32_t me = 999;
  CHECK(parseDumpSpec("max=4096,x0,x1:8192,x2", out, err, kNhookMaxRegHw, &me));  // token de opcion + registros
  CHECK(me == 4096u);
  REQUIRE(out.size() == 3);  // max= no cuenta como registro
  CHECK(out[0].reg == 0);
  CHECK(out[1].reg == 1);
  CHECK(out[1].bytes == 8192);
  CHECK(out[2].reg == 2);
  me = 0;
  CHECK(parseDumpSpec("max=100", out, err, kNhookMaxRegHw, &me));  // solo la opcion: registros por defecto x0..x7
  CHECK(me == 100u);
  CHECK(out.size() == static_cast<size_t>(kNhookMaxReg) + 1);
  me = 0;
  CHECK(parseDumpSpec("x0,x1", out, err, kNhookMaxRegHw, &me));  // sin max=: queda en 0 (el llamador usa el defecto)
  CHECK(me == 0u);
  CHECK_FALSE(parseDumpSpec("max=0,x0", out, err, kNhookMaxRegHw, &me));   // 0 no vale
  CHECK_FALSE(parseDumpSpec("max=abc,x0", out, err, kNhookMaxRegHw, &me));  // no numerico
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

TEST_CASE("parseLoc: símbolo por nombre (con sym: o desnudo si no es hex)") {
  NhookLoc s = parseLoc("SHA256_Init");
  CHECK(s.ok);
  CHECK(s.kind == NhookLocKind::Symbol);
  CHECK(s.symbol == "SHA256_Init");
  CHECK(parseLoc("_ZN4bssl3FooEv").symbol == "_ZN4bssl3FooEv");
  CHECK(parseLoc("zz").kind == NhookLocKind::Symbol);
  NhookLoc h = parseLoc("deadbeef");  // solo hex: sigue siendo patrón
  CHECK(h.kind == NhookLocKind::Pattern);
  NhookLoc f = parseLoc("sym:face");  // un símbolo de solo letras hex, explícito
  CHECK(f.ok);
  CHECK(f.kind == NhookLocKind::Symbol);
  CHECK(f.symbol == "face");
  CHECK_FALSE(parseLoc("SHA256 Init").ok);
  CHECK_FALSE(parseLoc("sym:a-b").ok);
}

TEST_CASE("parseLoc: insn:FAMILIA -> InsnPattern (solo sha256)") {
  NhookLoc s = parseLoc("insn:sha256");
  CHECK(s.ok);
  CHECK(s.kind == NhookLocKind::InsnPattern);
  CHECK(s.symbol == "sha256");
  CHECK_FALSE(parseLoc("insn:md5").ok);
  CHECK(parseLoc("insn:md5").err.find("familia") != std::string::npos);
  CHECK_FALSE(parseLoc("insn:").ok);
}

TEST_CASE("isSha256Insn: las 4 familias (con Rn/Rd/Rm libres) sí; otras no") {
  CHECK(isSha256Insn(0x5E004000u));  // SHA256H  v0,v0,v0
  CHECK(isSha256Insn(0x5E005000u));  // SHA256H2
  CHECK(isSha256Insn(0x5E006000u));  // SHA256SU1
  CHECK(isSha256Insn(0x5E282800u));  // SHA256SU0
  CHECK(isSha256Insn(0x5E054083u));  // SHA256H  v3,v4,v5 (Rm=5,Rn=4,Rd=3)
  CHECK(isSha256Insn(0x5E282AE5u));  // SHA256SU0 v5,v23
  CHECK_FALSE(isSha256Insn(0xD503201Fu));  // NOP
  CHECK_FALSE(isSha256Insn(0xA9007BFDu));  // STP x29,x30
  CHECK_FALSE(isSha256Insn(0x5E285800u));  // SHA1 family (otra), no SHA256
}

namespace {
// Vuelca palabras de 32 bits a bytes little-endian para los fixtures de findInsnRoutine.
std::vector<uint8_t> words(std::initializer_list<uint32_t> ws) {
  std::vector<uint8_t> b;
  for (uint32_t w : ws) { b.push_back(w & 0xff); b.push_back((w >> 8) & 0xff); b.push_back((w >> 16) & 0xff); b.push_back((w >> 24) & 0xff); }
  return b;
}
constexpr uint32_t NOP = 0xD503201Fu, STP = 0xA9BF7BFDu, RET = 0xD65F03C0u, SUBSP = 0xD10043FFu;
constexpr uint32_t H = 0x5E004000u, H2 = 0x5E005000u, SU0 = 0x5E282800u, SU1 = 0x5E006000u;
}  // namespace

TEST_CASE("findInsnRoutine: retrocede al prólogo STP x29,x30 y devuelve la ENTRADA") {
  auto b = words({NOP, STP, NOP, NOP, SU0, H, H2, SU1, RET});  // prólogo en la palabra 1
  auto r = findInsnRoutine(b.data(), b.size(), "sha256");
  REQUIRE(r.size() == 1);
  CHECK(r[0] == 1 * 4);
  CHECK(findInsnRoutine(b.data(), b.size(), "md5").empty());  // familia desconocida
}

TEST_CASE("findInsnRoutine: SUB sp como prólogo (asm con reserva de pila)") {
  auto b = words({NOP, SUBSP, SU0, H, H2, RET});
  auto r = findInsnRoutine(b.data(), b.size(), "sha256");
  REQUIRE(r.size() == 1);
  CHECK(r[0] == 1 * 4);
}

TEST_CASE("findInsnRoutine: sin frame, la entrada es tras el RET anterior") {
  auto b = words({RET, NOP, NOP, SU0, H, H2, SU1, RET});  // sin STP/SUB antes del bloque: entra en la palabra 1 (tras el RET)
  auto r = findInsnRoutine(b.data(), b.size(), "sha256");
  REQUIRE(r.size() == 1);
  CHECK(r[0] == 1 * 4);
}

TEST_CASE("findInsnRoutine: una rutina con dos clusters (mismo prólogo) da UNA sola entrada, no un duplicado") {
  std::vector<uint32_t> ws{STP, SU0, H, H2};  // rutina única: prólogo en 0, cluster 1 en 1..3
  for (int i = 0; i < 20; i++) ws.push_back(NOP);  // separación > ventana: dos clusters distintos…
  for (uint32_t w : {SU0, H, H2}) ws.push_back(w);  // …cluster 2 (palabra 24), sin RET entre medias: mismo prólogo
  ws.push_back(RET);
  std::vector<uint8_t> b;
  for (uint32_t w : ws) { b.push_back(w & 0xff); b.push_back((w >> 8) & 0xff); b.push_back((w >> 16) & 0xff); b.push_back((w >> 24) & 0xff); }
  auto r = findInsnRoutine(b.data(), b.size(), "sha256");
  REQUIRE(r.size() == 1);  // sin dedup serían dos entradas iguales (0 y 0) y maxHits=1 la rechazaría como ambigua
  CHECK(r[0] == 0 * 4);
}

TEST_CASE("findInsnRoutine: ventana con <3 de la familia no cuenta; ninguna da vacío") {
  auto few = words({STP, SU0, H, RET});  // solo 2 de la familia
  CHECK(findInsnRoutine(few.data(), few.size(), "sha256").empty());
  auto none = words({NOP, NOP, STP, NOP, RET});
  CHECK(findInsnRoutine(none.data(), none.size(), "sha256").empty());
}

TEST_CASE("findInsnRoutine: dos rutinas separadas -> dos entradas distintas") {
  std::vector<uint32_t> ws{STP, SU0, H, H2, RET};  // rutina 1 (palabras 0..4)
  for (int i = 0; i < 20; i++) ws.push_back(NOP);   // separación > ventana (16 palabras)
  for (uint32_t w : {STP, SU0, H, SU1, RET}) ws.push_back(w);  // rutina 2 (palabra 25)
  std::vector<uint8_t> b;
  for (uint32_t w : ws) { b.push_back(w & 0xff); b.push_back((w >> 8) & 0xff); b.push_back((w >> 16) & 0xff); b.push_back((w >> 24) & 0xff); }
  auto r = findInsnRoutine(b.data(), b.size(), "sha256");
  REQUIRE(r.size() == 2);
  CHECK(r[0] == 0 * 4);
  CHECK(r[1] == 25 * 4);
}

TEST_CASE("isReturnInsn: RET / RETAA / RETAB sí; otras no") {
  CHECK(isReturnInsn(0xD65F03C0u));  // RET x30
  CHECK(isReturnInsn(0xD65F0000u));  // RET x0
  CHECK(isReturnInsn(0xD65F0BFFu));  // RETAA
  CHECK(isReturnInsn(0xD65F0FFFu));  // RETAB
  CHECK_FALSE(isReturnInsn(0xD503201Fu));  // NOP
  CHECK_FALSE(isReturnInsn(0x14000000u));  // B
  CHECK_FALSE(isReturnInsn(0xD63F0000u));  // BLR
}

TEST_CASE("findReturns: función real SSL_read (BoringSSL arm64) -> un único RET en +0x50") {
  // Prólogo (PACIASP; STP x29,x30; …) + cuerpo con un solo RET (+0x50) y cola slow-path que hace tail-call (sin RET).
  auto b = words({
      0xd503233f, 0xa9bd7bfd, 0xf9000bf5, 0xa9024ff4, 0x910003fd, 0xf9404c08, 0xb40001e8, 0xd503201f,
      0x70db45a3, 0x52800200, 0x2a1f03e1, 0x52800842, 0x528076c4, 0x940070b6, 0x12800013, 0x2a1303e0,
      0xa9424ff4, 0xf9400bf5, 0xa8c37bfd, 0xd50323bf, 0xd65f03c0, 0x2a0203f3, 0xaa0103f4, 0xaa0003f5,
      0x9400004b, 0x7100041f, 0x5400034b, 0x7100067f, 0x54fffe6b, 0xf9401aa8, 0x2a1303ea, 0xf9404509,
      0xeb0a013f, 0x9a8a3133, 0xb4000289, 0xf9404101, 0xaa1403e0, 0xaa1303e2, 0x9400780d, 0xf9401aa8,
      0xf9404509, 0xeb130129, 0x540001c3, 0xf940410a, 0x8b13014a, 0xa908250a, 0xf9401aa8, 0xf9404509,
      0xb5fffbe9, 0x91014100, 0x97ffd321, 0x17ffffdc, 0x2a0003f3, 0x17ffffda, 0x2a1f03f3, 0x17ffffd8,
      0x940070ff});
  auto r = findReturns(b.data(), b.size(), 0);
  REQUIRE(r.size() == 1);
  CHECK(r[0] == 0x50);
}

TEST_CASE("findReturns: varios RET antes del prólogo de la función siguiente") {
  constexpr uint32_t RETX = 0xD65F03C0u, PACI = 0xD503233Fu, STPFR = 0xA9BF7BFDu;
  auto b = words({STPFR, NOP, RETX, NOP, RETX, PACI /*func 2*/, NOP, RETX});  // func 1: RET en +8 y +16; corta en PACI (+20)
  auto r = findReturns(b.data(), b.size(), 0);
  REQUIRE(r.size() == 2);
  CHECK(r[0] == 8);
  CHECK(r[1] == 16);  // el RET de la func 2 (+28) NO se recoge
}

TEST_CASE("findReturns: sin RET (tail-call puro) -> vacío; cap respetado; entryOff inválido -> vacío") {
  constexpr uint32_t RETX = 0xD65F03C0u, B = 0x14000000u;
  auto tail = words({0xA9BF7BFDu, NOP, B});
  CHECK(findReturns(tail.data(), tail.size(), 0).empty());
  auto many = words({RETX, RETX, RETX, RETX});
  CHECK(findReturns(many.data(), many.size(), 0, 2).size() == 2);  // cap=2
  CHECK(findReturns(many.data(), many.size(), 3).empty());         // entryOff no alineado a 4 byte-index (3)
  CHECK(findReturns(many.data(), many.size(), 1000).empty());      // fuera de rango
}

TEST_CASE("findReturns: trampolín/veneer (BR o B inicial) -> vacío, no recoge RET ajenos") {
  constexpr uint32_t RETX = 0xD65F03C0u;
  // recvfrom de bionic: adrp x17; add x17,x17,#0x104; br x17  (y micro-stubs con RET justo detrás)
  constexpr uint32_t ADRP = 0x9009A311u, ADD = 0x91041231u, BR17 = 0xD61F0220u;
  auto tramp = words({ADRP, ADD, BR17, RETX, RETX, RETX});
  CHECK(findReturns(tramp.data(), tramp.size(), 0).empty());  // BR antes de cualquier RET: no inventa RET de al lado
  // B directo como PRIMERA instrucción = trampolín directo
  auto bfirst = words({0x14000004u, RETX, RETX});
  CHECK(findReturns(bfirst.data(), bfirst.size(), 0).empty());
  // pero un B interno (no inicial), tras una entrada normal, NO lo confunde con trampolín: igual encuentra el RET
  auto normal = words({0xA9BF7BFDu /*stp*/, 0x14000002u /*b interno*/, NOP, RETX});
  CHECK(findReturns(normal.data(), normal.size(), 0).size() == 1);
}

TEST_CASE("findReturns: stub de syscall de bionic (recvfrom real) -> corta en el BTI siguiente, un solo RET") {
  // recvfrom @ libc.so+0xdcbd0 (Redmi): BTI; mov x8,#0xCF; svc; cmn; cneg; b.cond; RET(+0x18); nop; BTI(stub siguiente)
  auto b = words({0xD503245Fu /*bti*/, 0xD28019E8u /*mov x8*/, 0xD4000001u /*svc*/, 0xB140041Fu /*cmn*/,
                  0xDA809400u, 0x54FF67C8u /*b.cond*/, 0xD65F03C0u /*RET*/, 0xD503201Fu /*nop*/,
                  0xD503245Fu /*bti: stub siguiente*/, 0xD28019E8u, 0xD4000001u, 0xD65F03C0u /*RET ajeno*/});
  auto r = findReturns(b.data(), b.size(), 0);
  REQUIRE(r.size() == 1);   // solo el RET de recvfrom; corta en el BTI del stub de al lado
  CHECK(r[0] == 0x18);      // 1(entrada)+1 RET = 2 breakpoints hw -> cabe en el banco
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

TEST_CASE("readRegionsInRanges: las regiones legibles ('r') del módulo, recortadas (para escanear el .gopclntab)") {
  auto r = readRegionsInRanges(kMaps, {{0x1000, 0x4000}});
  REQUIRE(r.size() == 3);  // r-xp, r--p, r-xp: las tres legibles
  CHECK(r[0] == std::make_pair<uint64_t, uint64_t>(0x1000, 0x2000));
  CHECK(r[1] == std::make_pair<uint64_t, uint64_t>(0x2000, 0x3000));
  CHECK(r[2] == std::make_pair<uint64_t, uint64_t>(0x3000, 0x4000));
  auto anon = readRegionsInRanges(kMaps, {{0x6000, 0x7000}});  // rw-p es legible
  REQUIRE(anon.size() == 1);
  CHECK(anon[0].first == 0x6000);
}

TEST_CASE("goScanReads: una lectura por tramo contiguo; trocea solo al pasar del tope; no cruza huecos") {
  // Dos VMAs adyacentes bajo el tope -> UNA sola lectura que las cubre (no una por VMA: evita el reescaneo cuadratico).
  auto r = goScanReads({{0x2000, 0x3000}, {0x1000, 0x2000}}, 64u << 20);  // desordenadas
  REQUIRE(r.size() == 1);
  CHECK(r[0] == std::make_pair<uint64_t, uint64_t>(0x1000, 0x2000));  // lo=0x1000, len 0x2000 (cubre hasta 0x3000)
  // Tramo contiguo mayor que el tope: se trocea en lecturas topadas, contiguas y sin solape; no se pierde ningun byte.
  auto big = goScanReads({{0, 0x3000000}, {0x3000000, 0x6000000}}, 0x4000000);  // 48 MiB + 48 MiB, tope 64 MiB
  REQUIRE(big.size() == 2);
  CHECK(big[0] == std::make_pair<uint64_t, uint64_t>(0, 0x4000000));           // primer trozo topado a 64 MiB
  CHECK(big[1] == std::make_pair<uint64_t, uint64_t>(0x4000000, 0x2000000));   // resto: 16 MiB, contiguo sin solape
  // Hueco: no se cruza.
  auto gap = goScanReads({{0x1000, 0x2000}, {0x3000, 0x4000}}, 64u << 20);
  REQUIRE(gap.size() == 2);
  CHECK(gap[0] == std::make_pair<uint64_t, uint64_t>(0x1000, 0x1000));
  CHECK(gap[1] == std::make_pair<uint64_t, uint64_t>(0x3000, 0x1000));
  // Los trozos de un MISMO tramo quedan CONTIGUOS (endp == lo del siguiente); los de tramos distintos (hueco/fin de span) NO.
  // Asi resolveGoSym distingue un corte de tope (hay continuacion contigua -> puede reintentar, acotado al tramo) del fin de
  // un span (no contiguo -> NO reintentar, para no leer la tabla de otra libreria mapeada despues).
  CHECK(big[0].first + big[0].second == big[1].first);  // corte de tope: contiguo
  CHECK(gap[0].first + gap[0].second != gap[1].first);   // hueco / fin de span: NO contiguo
  CHECK(goScanReads({}, 64u << 20).empty());
  CHECK(goScanReads({{0x1000, 0x2000}}, 0).empty());  // cap 0: vacio (no lecturas de longitud 0 que no avanzan -> bucle infinito)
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
  REQUIRE(out[0].hops.size() == 1);
  CHECK(out[0].hops[0].off == 0xc10);
  CHECK(out[0].hops[0].w == 8);
  CHECK(out[0].bytes == 256);

  CHECK(parseDumpSpec("x0->+12->+0:64,x24,x0:256", out, err, kNhookMaxRegHw));
  REQUIRE(out.size() == 3);
  REQUIRE(out[0].hops.size() == 2);
  CHECK(out[0].hops[0].off == 12);
  CHECK(out[0].hops[1].off == 0);
  CHECK(out[0].bytes == 64);
  CHECK(out[1].reg == 24);
  CHECK(out[1].hops.empty());
  CHECK(out[1].bytes == 0);
  CHECK(out[2].hops.empty());
  CHECK(out[2].bytes == 256);

  CHECK(parseDumpSpec("x0->+1->+2->+3->+4:8", out, err, kNhookMaxRegHw));
  CHECK(out[0].hops.size() == 4);

  CHECK(parseDumpSpec("x2=>+12:16,x3->+0x10=>+0:32", out, err, kNhookMaxRegHw));
  REQUIRE(out.size() == 2);
  CHECK(out[0].hops[0].w == 4);
  CHECK(out[0].hops[0].off == 12);
  REQUIRE(out[1].hops.size() == 2);
  CHECK(out[1].hops[0].w == 8);
  CHECK(out[1].hops[1].w == 4);
  CHECK_FALSE(parseDumpSpec("x2->+8:0", out, err, kNhookMaxRegHw));
  CHECK(err.find(":bytes") != std::string::npos);
  CHECK_FALSE(parseDumpSpec("x2=>+8", out, err, kNhookMaxRegHw));
  CHECK_FALSE(parseDumpSpec("x2=>+1->+2=>+3->+4=>+5:8", out, err, kNhookMaxRegHw));
  CHECK(err.find("4 saltos") != std::string::npos);

  CHECK_FALSE(parseDumpSpec("x2->+0xc10", out, err, kNhookMaxRegHw));
  CHECK(err.find("flecha") != std::string::npos);
  CHECK_FALSE(parseDumpSpec("x0->:256", out, err, kNhookMaxRegHw));
  CHECK(err.find("vac") != std::string::npos);
  CHECK_FALSE(parseDumpSpec("x2->+zz:256", out, err, kNhookMaxRegHw));
  CHECK(err.find("offset") != std::string::npos);
  CHECK_FALSE(parseDumpSpec("x0->+1->+2->+3->+4->+5:8", out, err, kNhookMaxRegHw));
  CHECK(err.find("4 saltos") != std::string::npos);
}

TEST_CASE("parseDumpSpec: offset base REG+OFF antes de la primera flecha") {
  std::vector<DumpReg> out;
  std::string err;
  CHECK(parseDumpSpec("x0+0xc10->+0:256", out, err, kNhookMaxRegHw));
  REQUIRE(out.size() == 1);
  CHECK(out[0].reg == 0);
  CHECK(out[0].base == 0xc10);
  REQUIRE(out[0].hops.size() == 1);
  CHECK(out[0].hops[0].off == 0);
  CHECK(out[0].bytes == 256);

  CHECK(parseDumpSpec("x1+16:32,x2,x3->+8:4", out, err));  // sin flechas = leer en REG+OFF; inline (x0..x7) tambien
  REQUIRE(out.size() == 3);
  CHECK(out[0].base == 16);
  CHECK(out[0].hops.empty());
  CHECK(out[0].bytes == 32);
  CHECK(out[1].base == 0);
  CHECK(out[2].base == 0);

  CHECK(parseDumpSpec("sp+0x10=>+12:8", out, err, kNhookMaxRegHw));
  REQUIRE(out.size() == 1);
  CHECK(out[0].reg == 31);
  CHECK(out[0].base == 0x10);
  REQUIRE(out[0].hops.size() == 1);
  CHECK(out[0].hops[0].w == 4);

  CHECK_FALSE(parseDumpSpec("x0+0x10", out, err, kNhookMaxRegHw));  // offset base sin :bytes
  CHECK(err.find(":bytes") != std::string::npos);
  CHECK_FALSE(parseDumpSpec("x0+0x10:0", out, err, kNhookMaxRegHw));
  CHECK(err.find(":bytes") != std::string::npos);
  for (const char* bad : {"x0+:16", "x0+zz:16", "x0+0x10+8:16", "x0+-1:8", "x0+0x:8", "x0++8->+0:8"}) {
    CAPTURE(bad);
    CHECK_FALSE(parseDumpSpec(bad, out, err, kNhookMaxRegHw));
    CHECK(err.find("offset") != std::string::npos);
  }
  CHECK_FALSE(parseDumpSpec("x0-0x10:8", out, err, kNhookMaxRegHw));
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

TEST_CASE("nhookDefName: el nombre lleva el --dump entero, igual que list, aunque sea largo") {
  CHECK(nhookDefName(0, "libx.so+0x1f0", "") == "nhook#0 libx.so+0x1f0");
  CHECK(nhookDefName(3, "libx.so+0x1f0", "x2=>+12:256") == "nhook#3 libx.so+0x1f0 [x2=>+12:256]");
  std::string spec;
  for (int r = 0; r <= 30; r++) spec += (r ? "," : "") + std::string("x") + std::to_string(r) + "+0xc10->+0x7fffffffffffffff=>+0:8192";
  std::vector<DumpReg> out;
  std::string err;
  REQUIRE(parseDumpSpec(spec, out, err, kNhookMaxRegHw));  // el parser lo admite: el nombre no puede cortarlo
  std::string desc(300, 'm');
  CHECK(nhookDefName(7, desc, spec) == "nhook#7 " + desc + " [" + spec + "]");
}

TEST_CASE("mensajes de error en UTF-8 correcto (sin mojibake)") {
  std::vector<DumpReg> out;
  std::string err;
  CHECK_FALSE(parseDumpSpec("y0:16", out, err));
  CHECK(err == "registro inválido (usa x0..x7)");
  CHECK_FALSE(parseDumpSpec("y0:16", out, err, kNhookMaxRegHw));
  CHECK(err == "registro inválido (usa x0..x30, sp, pc)");
  CHECK_FALSE(parseDumpSpec("x0:", out, err));
  CHECK(err == "tamaño de deref inválido");
  CHECK_FALSE(parseDumpSpec("x0:1a", out, err));
  CHECK(err == "tamaño de deref no numérico");
  CHECK_FALSE(parseDumpSpec("x0:8193", out, err));
  CHECK(err == "deref de más de 8192 bytes");
  CHECK(parseLoc("+0xzz").err == "offset inválido");
  CHECK(parseLoc("+zz").err == "offset inválido");
  CHECK(parseLoc("0xzz").err == "dirección inválida");
  CHECK(parseLoc("abc").err == "patrón inválido (1..64 bytes hex; un símbolo de solo letras hex va con sym:NOMBRE)");
  CHECK(parseLoc("sym:1abc").err == "símbolo inválido");
  CHECK(parseLoc("sym:").err == "símbolo inválido");
  CHECK(nhookAddrProblem(kMaps, 0x1001, false, 4) ==
        "la dirección 0x1001 no está alineada a 4 bytes: cae a mitad de una instrucción y engancharla rompería la app");
  CHECK(nhookAddrProblem(kMaps, 0x2000, true, 4) == "la dirección 0x2000 no cae en una región ejecutable");
}

namespace {
// Memoria falsa por direccion: lo no mapeado devuelve 0 bytes; el byte en `a` vale (a & 0xff) salvo en `ptrs` (punteros de 8 B).
struct FakeMem {
  std::map<uint64_t, uint64_t> ptrs;
  uint64_t unmappedFrom = ~0ULL;
  uint64_t clipAt = ~0ULL;       // la memoria legible acaba aqui: una lectura que la cruza devuelve solo lo que cabe
  mutable size_t maxN = 0;       // mayor lectura pedida (distinta de los saltos de 8 B)
  size_t operator()(uint64_t a, uint8_t* out, size_t n) const {
    if (a >= unmappedFrom || a >= clipAt) return 0;
    if (n != 8 && n > maxN) maxN = n;
    if (a + n > clipAt) n = static_cast<size_t>(clipAt - a);
    auto it = ptrs.find(a);
    if (it != ptrs.end() && (n == 8 || n == 4)) { std::memcpy(out, &it->second, n); return n; }  // n == 4: solo la mitad baja
    for (size_t i = 0; i < n; i++) out[i] = static_cast<uint8_t>((a + i) & 0xff);
    return n;
  }
};
std::function<bool(uint8_t, uint64_t&)> regsOf(std::map<uint8_t, uint64_t> m) {
  return [m](uint8_t r, uint64_t& v) { auto it = m.find(r); if (it == m.end()) return false; v = it->second; return true; };
}
}  // namespace

TEST_CASE("formatDump: sintaxis vieja igual que antes") {
  std::vector<DumpReg> spec{{0, {}, 4}, {3, {}, 0}};
  FakeMem mem;
  CHECK(formatDump(spec, regsOf({{0, 0x1fe}, {3, 0x2a}}), mem) == "x0=0x1fe=[feff0001] x3=0x2a");
  mem.unmappedFrom = 0x100;
  CHECK(formatDump(spec, regsOf({{0, 0x1fe}, {3, 0x2a}}), mem) == "x0=0x1fe=[?] x3=0x2a");
}

TEST_CASE("formatDump: cadena de saltos lee la memoria final; salto no mapeado corta con [?") {
  FakeMem mem;
  mem.ptrs[0x1000] = 0x4ff0;  // deref de x2 = 0x4ff0, + 0x10 -> 0x5000
  mem.ptrs[0x5000] = 0x6000;  // deref de 0x5000 = 0x6000, + 0 -> 0x6000
  std::vector<DumpReg> spec{{2, {{0x10, 8}, {0, 8}}, 3}};
  CHECK(formatDump(spec, regsOf({{2, 0x1000}}), mem) == "x2=0x1000=[000102]");  // 0x6000 -> bytes 00 01 02
  mem.ptrs[0x5000] = 0x9000;
  mem.unmappedFrom = 0x9000;  // el ultimo salto da un puntero al vacio: la lectura final falla
  CHECK(formatDump(spec, regsOf({{2, 0x1000}}), mem) == "x2=0x1000=[?]");
  FakeMem none;
  none.unmappedFrom = 0;  // el primer salto ya no se puede leer
  CHECK(formatDump(spec, regsOf({{2, 0x1000}}), none) == "x2=0x1000=[?]");
}

TEST_CASE("formatDump: deref grande recorta solo el deref y respeta kDumpCap") {
  FakeMem mem;
  std::vector<DumpReg> spec{{0, {}, 0}, {1, {}, 8192}, {2, {}, 0}, {3, {}, 0}};
  std::string d = formatDump(spec, regsOf({{0, 1}, {1, 0x100}, {2, 2}, {3, 3}}), mem);
  CHECK(d.size() <= kDumpCap);
  CHECK(d.find("x0=0x1 ") == 0);
  CHECK(d.find(" x2=0x2 x3=0x3") != std::string::npos);
  CHECK(d.find("...+") != std::string::npos);  // 8192 B = 16384 hex + cabeceras > 16 KiB: debe recortar
}

TEST_CASE("formatDump: varios derefs que pasan de 16 KiB se recortan con marca") {
  FakeMem mem;
  std::vector<DumpReg> spec{{0, {}, 6000}, {1, {}, 6000}, {2, {}, 6000}, {3, {}, 0}};
  std::string d = formatDump(spec, regsOf({{0, 0}, {1, 0}, {2, 0}, {3, 7}}), mem);
  CHECK(d.size() <= kDumpCap);
  CHECK(d.find("...+") != std::string::npos);
  CHECK(d.find(" x3=0x7") != std::string::npos);
  CHECK(d.find("x2=0x0=[") != std::string::npos);  // el ultimo deref aun cabe con marca
}

TEST_CASE("formatDump: el deref final se lee por trozos pequeños (sin buffer grande) y cruza el limite del trozo") {
  FakeMem mem;
  std::vector<DumpReg> spec{{0, {}, 600}};
  std::string d = formatDump(spec, regsOf({{0, 0}}), std::ref(mem));
  std::string want = "x0=0x0=[";
  for (int i = 0; i < 600; i++) { static const char* h = "0123456789abcdef"; want.push_back(h[(i & 0xff) >> 4]); want.push_back(h[i & 0xf]); }
  CHECK(d == want + "]");
  CHECK(mem.maxN <= 256);
  FakeMem cut;
  cut.clipAt = 300;  // el segundo trozo (256..511) se lee a medias: solo se emite lo leido
  std::string c = formatDump(spec, regsOf({{0, 0}}), std::ref(cut));
  CHECK(c == want.substr(0, 8 + 600) + "]");
}

TEST_CASE("formatDump: => lee 4 B (ref de ART, la mitad alta es basura) y suma OFF; -> lee 8 B y suma OFF") {
  FakeMem mem;
  mem.unmappedFrom = 0x100000000ULL;  // una lectura de 8 B con la mitad alta basura apunta al vacio: daria =[?]
  mem.ptrs[0x1000] = 0xdeadbeef00005000ULL;  // slot: ref de 32 bits + basura arriba
  std::vector<DumpReg> w4{{2, {{12, 4}}, 4}};
  CHECK(formatDump(w4, regsOf({{2, 0x1000}}), mem) == "x2=0x1000=[0c0d0e0f]");  // lee en 0x5000 + 12 = 0x500c
  std::vector<DumpReg> w8{{2, {{12, 8}}, 2}};
  mem.ptrs[0x1000] = 0x7000;
  CHECK(formatDump(w8, regsOf({{2, 0x1000}}), mem) == "x2=0x1000=[0c0d]");  // 0x7000 + 12 = 0x700c
  std::vector<DumpReg> mix{{2, {{0x10, 4}, {0, 8}}, 1}};
  mem.ptrs[0x1000] = 0xdeadbeef00004ff0ULL;
  mem.ptrs[0x5000] = 0x6000;
  CHECK(formatDump(mix, regsOf({{2, 0x1000}}), mem) == "x2=0x1000=[00]");  // 0x4ff0+0x10 = 0x5000 -> 0x6000
}

TEST_CASE("formatDump: offset base: *(x0+N) con x0+N->+0, y REG+OFF sin saltos lee en REG+OFF") {
  FakeMem mem;
  mem.ptrs[0x1c10] = 0x5080;  // campo puntero en x0+0xc10
  std::vector<DumpReg> member{{0, {{0, 8}}, 2, 0xc10}};
  CHECK(formatDump(member, regsOf({{0, 0x1000}}), mem) == "x0=0x1000=[8081]");  // lee en 0x5080
  std::vector<DumpReg> flat{{0, {}, 2, 0x10}};
  CHECK(formatDump(flat, regsOf({{0, 0x1000}}), mem) == "x0=0x1000=[1011]");  // lee en 0x1010; la cabecera sigue siendo x0
  mem.ptrs[0x1010] = 0xdeadbeef00005000ULL;
  std::vector<DumpReg> art{{2, {{12, 4}}, 4, 0x10}};
  CHECK(formatDump(art, regsOf({{2, 0x1000}}), mem) == "x2=0x1000=[0c0d0e0f]");  // ref de 32 bits en x2+0x10, datos en +12
}

TEST_CASE("nhookWireId: re-armar una ranura cambia su id de cable; la ranura se recupera del id y no sale de 0x6000..0x6FFF") {
  for (size_t slot = 0; slot < kNhookSlots; slot++)
    for (uint32_t arm = 1; arm < 2000; arm++) {
      uint16_t id = nhookWireId(slot, arm);
      INFO("slot=" << slot << " arm=" << arm << " id=" << id);
      CHECK(id >= kNativeHookWireBase);
      CHECK(id < 0x7000);  // kStateWireBase
      CHECK((id - kNativeHookWireBase) % kNhookSlots == slot);  // los LOGI sacan la ranura asi
      // Un HOOK del armado anterior aun en cola no puede llevar el id del armado nuevo.
      CHECK(nhookWireId(slot, arm + 1) != id);
    }
}

TEST_CASE("moduleMatches: sin / basename exacto; con / sufijo del path") {
  const char* conscrypt = "/apex/com.android.conscrypt/lib64/libcrypto.so";
  const char* applib = "/data/app/~~a==/com.x-y==/lib/arm64/libcrypto.so";
  // Sin '/': basename exacto (como siempre). Ambos libcrypto casan; uno parcial no.
  CHECK(moduleMatches(conscrypt, "libcrypto.so"));
  CHECK(moduleMatches(applib, "libcrypto.so"));
  CHECK_FALSE(moduleMatches(conscrypt, "libcrypto"));
  CHECK_FALSE(moduleMatches(conscrypt, "crypto.so"));  // basename != spec
  // Con '/': sufijo del path completo. Desambigua entre los dos libcrypto.
  CHECK(moduleMatches(conscrypt, "com.android.conscrypt/lib64/libcrypto.so"));
  CHECK(moduleMatches(conscrypt, "conscrypt/lib64/libcrypto.so"));  // componente parcial: sufijo puro
  CHECK_FALSE(moduleMatches(applib, "conscrypt/lib64/libcrypto.so"));
  CHECK(moduleMatches(applib, "arm64/libcrypto.so"));
  CHECK(moduleMatches(conscrypt, conscrypt));  // ruta absoluta entera
  CHECK_FALSE(moduleMatches("/x/myconscrypt/lib64/libcrypto.so", "conscrypt/lib64/libcrypto.so"));  // sin limite / o .
  CHECK(moduleMatches(conscrypt, "/lib64/libcrypto.so"));
  CHECK_FALSE(moduleMatches(conscrypt, "/lib64/libcrypto.sox"));  // no es sufijo
  CHECK_FALSE(moduleMatches("", "libcrypto.so"));
  CHECK_FALSE(moduleMatches(conscrypt, ""));
}

TEST_CASE("systemModulePath / moduleMatchesPrearm: offset con basename suelto no casa libs del sistema") {
  const char* sys = "/apex/com.android.conscrypt/lib64/libcrypto.so";
  const char* app = "/data/app/~~a==/com.x-y==/lib/arm64/libcrypto.so";
  CHECK(systemModulePath(sys));
  CHECK(systemModulePath("/system/lib64/libc.so"));
  CHECK(systemModulePath("/vendor/lib64/x.so"));
  CHECK(systemModulePath("/product/lib64/x.so"));
  CHECK(systemModulePath("/system_ext/lib64/x.so"));
  CHECK_FALSE(systemModulePath(app));
  CHECK_FALSE(systemModulePath("/systemx/lib.so"));
  CHECK_FALSE(moduleMatchesPrearm(sys, "libcrypto.so", true));   // offset/patron: espera a la lib de la app
  CHECK(moduleMatchesPrearm(app, "libcrypto.so", true));
  CHECK(moduleMatchesPrearm(sys, "libcrypto.so", false));        // simbolo: como siempre
  CHECK(moduleMatchesPrearm(sys, "/apex/com.android.conscrypt/lib64/libcrypto.so", true));  // con ruta: explicito
  CHECK(moduleMatchesPrearm(sys, "conscrypt/lib64/libcrypto.so", true));
}

TEST_CASE("findReturns: sin RET propio no se desborda a la función vecina (prólogo/BTI c aun con out vacío)") {
  constexpr uint32_t RETX = 0xD65F03C0u, STPFR = 0xA9BF7BFDu, BTIC = 0xD503245Fu;
  auto a = words({STPFR, NOP, 0x94000010u /*bl*/, STPFR /*vecina*/, NOP, RETX});
  CHECK(findReturns(a.data(), a.size(), 0).empty());
  auto b = words({BTIC, 0xD503233Fu /*paciasp*/, STPFR, NOP, BTIC /*vecina*/, NOP, RETX});
  CHECK(findReturns(b.data(), b.size(), 0).empty());  // prólogo propio (bti c; paciasp; stp) no corta; la vecina sí
}

TEST_CASE("findReturns: shrink-wrapping (salto condicional antes del stp del marco) no corta la función propia") {
  constexpr uint32_t RETX = 0xD65F03C0u, STPFR = 0xA9BF7BFDu, LDPFR = 0xA8C17BFDu, MOVN = 0x12800000u /*mov w0,#-1*/;
  // cbz x0, Lfast(+5); stp; nop; ldp; ret; Lfast: mov; ret; | vecina: stp; ret
  auto a = words({0xB40000A0u /*cbz x0,+5*/, STPFR, NOP, LDPFR, RETX, MOVN, RETX, STPFR /*vecina*/, RETX});
  auto ra = findReturns(a.data(), a.size(), 0);
  REQUIRE(ra.size() == 2);  // antes del fix: vacío (el stp tras el cbz se tomaba por la función siguiente)
  CHECK(ra[0] == 16);
  CHECK(ra[1] == 24);       // y NO el RET de la vecina (+32)
  // cbnz x0, Lwork(+3); mov; ret; Lwork: stp; nop; ldp; ret; | vecina: stp; ret
  auto b = words({0xB5000060u /*cbnz x0,+3*/, MOVN, RETX, STPFR, NOP, LDPFR, RETX, STPFR /*vecina*/, RETX});
  auto rb = findReturns(b.data(), b.size(), 0);
  REQUIRE(rb.size() == 2);  // antes: solo el RET temprano (+8); el stp de Lwork cortaba
  CHECK(rb[0] == 8);
  CHECK(rb[1] == 24);
}

TEST_CASE("findReturns: br de jump-table en el cuerpo y bti j NO son veneer ni frontera") {
  constexpr uint32_t RETX = 0xD65F03C0u, STPFR = 0xA9BF7BFDu, BR = 0xD61F0100u, BTIJ = 0xD503249Fu, BTIJC = 0xD50324DFu;
  auto b = words({STPFR, NOP, NOP, NOP, NOP, BR, BTIJ, NOP, RETX, BTIJ, RETX});
  auto r = findReturns(b.data(), b.size(), 0);
  REQUIRE(r.size() == 2);
  CHECK(r[0] == 32);
  CHECK(r[1] == 40);
  auto c = words({STPFR, NOP, NOP, NOP, NOP, RETX, BTIJC /*bti jc = inicio de otra función*/, RETX});
  CHECK(findReturns(c.data(), c.size(), 0).size() == 1);
}

TEST_CASE("findReturns: tope por defecto = kMaxRetHooks + 1 (para detectar el exceso)") {
  constexpr uint32_t RETX = 0xD65F03C0u;
  auto b = words({RETX, RETX, RETX, RETX, RETX, RETX, RETX, RETX});
  CHECK(findReturns(b.data(), b.size(), 0).size() == kMaxRetHooks + 1);
}
