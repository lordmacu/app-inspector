#include "doctest.h"
#include "steps.h"

using namespace insp;

namespace {
int mA, mB;
StepState st(uint8_t mode) { return StepState{mode, 5, 10, &mA}; }
}  // namespace

TEST_CASE("por encima: misma profundidad y linea distinta -> Stop") {
  CHECK(stepDecide(st(kStepOver), 5, &mA, 11) == StepAction::Stop);
  CHECK(stepDecide(st(kStepOver), 5, &mA, 10) == StepAction::Continue);
}
TEST_CASE("por encima: mas profundo -> Continue") {
  CHECK(stepDecide(st(kStepOver), 6, &mB, 1) == StepAction::Continue);
  CHECK(stepDecide(st(kStepOver), 7, &mA, 99) == StepAction::Continue);
}
TEST_CASE("dentro: entra a otro metodo -> Stop") {
  CHECK(stepDecide(st(kStepInto), 6, &mB, 1) == StepAction::Stop);
  CHECK(stepDecide(st(kStepInto), 5, &mA, 11) == StepAction::Stop);   // y si no entra, como por encima
  CHECK(stepDecide(st(kStepInto), 5, &mA, 10) == StepAction::Continue);
}
TEST_CASE("salir: profundidad menor -> Stop") {
  CHECK(stepDecide(st(kStepOut), 4, &mB, 3) == StepAction::Stop);
  CHECK(stepDecide(st(kStepOut), 5, &mA, 11) == StepAction::Continue);
  CHECK(stepDecide(st(kStepOut), 6, &mB, 1) == StepAction::Continue);
}
TEST_CASE("vuelve al llamador en por encima -> Stop") {
  CHECK(stepDecide(st(kStepOver), 4, &mB, 20) == StepAction::Stop);
  CHECK(stepDecide(st(kStepOver), 5, &mB, 10) == StepAction::Stop);   // otro metodo a la misma profundidad
}
