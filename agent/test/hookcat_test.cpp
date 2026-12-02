#include "doctest.h"
#include "hooks.h"

using namespace insp;

// Categorias activables (fase 6): que hace hooksSetCategoryEnabled con cada armado de la categoria.
TEST_CASE("instalado y categoría apagada → Clear") {
  CHECK(bpActionFor(true, true, false) == BpAction::Clear);
}

TEST_CASE("instalado sin breakpoint y categoría encendida → Set") {
  CHECK(bpActionFor(true, false, true) == BpAction::Set);
}

TEST_CASE("ya puesto y categoría encendida → None") {
  CHECK(bpActionFor(true, true, true) == BpAction::None);
  CHECK(bpActionFor(true, false, false) == BpAction::None);  // ya quitado y categoria apagada
}

TEST_CASE("no instalado → None") {
  for (bool bp : {false, true})
    for (bool on : {false, true}) CHECK(bpActionFor(false, bp, on) == BpAction::None);
}
