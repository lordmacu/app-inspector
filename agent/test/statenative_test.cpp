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
