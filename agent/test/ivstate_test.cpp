#include <vector>

#include "doctest.h"
#include "ivstate.h"

using namespace insp;

namespace {
// Partes falsas: 2 reglas, 1 punto, 1 regla de red, ALPN encendido, 1 hilo en pausa.
size_t gRules, gBps, gNet, gAlpn, gNative, gParked;
std::vector<int> gResumeReasons, gOrder;
void install() {
  ivResetPartsForTest();
  gRules = 2; gBps = 1; gNet = 1; gAlpn = 1; gNative = 1; gParked = 1;
  gResumeReasons.clear();
  gOrder.clear();
  ivRegisterPart(IvPartKind::Rules, {[] { return gRules; }, [](jvmtiEnv*, uint8_t) { gRules = 0; gOrder.push_back(0); }});
  ivRegisterPart(IvPartKind::Breakpoints, {[] { return gBps; }, [](jvmtiEnv*, uint8_t) { gBps = 0; gOrder.push_back(1); }});
  ivRegisterPart(IvPartKind::NetRules, {[] { return gNet; }, [](jvmtiEnv*, uint8_t) { gNet = 0; gOrder.push_back(2); }});
  ivRegisterPart(IvPartKind::Alpn, {[] { return gAlpn; }, [](jvmtiEnv*, uint8_t) { gAlpn = 0; gOrder.push_back(3); }});
  ivRegisterPart(IvPartKind::NativeHooks, {[] { return gNative; }, [](jvmtiEnv*, uint8_t) { gNative = 0; gOrder.push_back(4); }});
  ivRegisterPart(IvPartKind::Parked, {[] { return gParked; }, [](jvmtiEnv*, uint8_t r) {
    gParked = 0; gResumeReasons.push_back(r); gOrder.push_back(5);
    throw 1;  // una parte que falla no corta la limpieza
  }});
}
}  // namespace

TEST_CASE("clearAll deja el estado vacío y pide reanudar todos") {
  install();
  IvSnapshot before = ivSnapshot();
  CHECK(before.rules == 2); CHECK(before.breakpoints == 1); CHECK(before.netRules == 1); CHECK(before.parked == 1);
  CHECK(before.alpnDegrading);
  ivClearAll(nullptr, kIvReasonClearAll);
  IvSnapshot s = ivSnapshot();
  CHECK(s.rules == 0); CHECK(s.breakpoints == 0); CHECK(s.netRules == 0); CHECK(s.parked == 0);
  CHECK_FALSE(s.alpnDegrading);
  CHECK(gResumeReasons == std::vector<int>{2});
  CHECK(gNative == 0);  // los ganchos nativos también se quitan (antes undo-all los dejaba)
  CHECK(gOrder == std::vector<int>{0, 1, 2, 3, 4, 5});  // reanudar al final: nada vuelve a pausar
  ivResetPartsForTest();
}

TEST_CASE("desconexión usa motivo 3") {
  install();
  ivClearAll(nullptr, kIvReasonDisconnected);
  CHECK(gResumeReasons == std::vector<int>{3});
  CHECK(ivSnapshot().rules == 0);
  ivResetPartsForTest();
  IvSnapshot e = ivSnapshot();  // sin partes: todo en cero
  CHECK(e.rules == 0); CHECK_FALSE(e.alpnDegrading);
}
