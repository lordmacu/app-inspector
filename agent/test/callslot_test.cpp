#include "callslot.h"

#include "doctest.h"

using namespace insp;

TEST_CASE("termina a tiempo: Reply") {
  CallSlot s;
  CHECK(s.tryBegin(7, 1000));
  uint32_t id = 0;
  CHECK_FALSE(s.expireIfDue(500, id));  // antes del vencimiento
  CHECK(s.finish(7) == CallSlot::Finish::Reply);
  // El casillero quedo libre: otra llamada arranca.
  CHECK(s.tryBegin(8, 2000));
}

// Review Focus 1
TEST_CASE("vence: responde 12 una vez y descarta el resultado tardío") {
  CallSlot s;
  REQUIRE(s.tryBegin(3, 1000));
  uint32_t id = 0;
  CHECK(s.expireIfDue(1000, id));  // nowMs == deadline ya vence
  CHECK(id == 3);
  uint32_t id2 = 99;
  CHECK_FALSE(s.expireIfDue(5000, id2));  // una sola vez
  CHECK(id2 == 99);
  // El resultado llega tarde: se descarta.
  CHECK(s.finish(3) == CallSlot::Finish::LateDiscard);
  // Y ahora si se puede empezar otra.
  CHECK(s.tryBegin(4, 2000));
}

// Review Focus 1
TEST_CASE("ocupado mientras sigue corriendo") {
  CallSlot s;
  REQUIRE(s.tryBegin(1, 1000));
  CHECK_FALSE(s.tryBegin(2, 1000));  // en curso
  uint32_t id = 0;
  REQUIRE(s.expireIfDue(1500, id));
  CHECK_FALSE(s.tryBegin(2, 1000));  // vencido pero el hilo todavia corre: sigue ocupado
  s.finish(1);
  CHECK(s.tryBegin(2, 1000));  // recien libre
}

TEST_CASE("finish de un reqId que no es el actual no libera") {
  CallSlot s;
  REQUIRE(s.tryBegin(5, 1000));
  CHECK(s.finish(6) == CallSlot::Finish::LateDiscard);  // reqId ajeno: no responde ni cierra
  CHECK_FALSE(s.tryBegin(7, 1000));
  CHECK(s.finish(5) == CallSlot::Finish::Reply);
  CHECK(s.tryBegin(7, 1000));
}

TEST_CASE("c1 vencida, c2 empieza, c1 termina: no responde ni libera a c2") {
  CallSlot s;
  REQUIRE(s.tryBegin(1, 1000));
  uint32_t id = 0;
  REQUIRE(s.expireIfDue(1500, id));
  CHECK_FALSE(s.tryBegin(2, 3000));  // c1 sigue en el main: c2 se rechaza (ocupado)
  CHECK(s.finish(1) == CallSlot::Finish::LateDiscard);
  REQUIRE(s.tryBegin(2, 3000));
  CHECK(s.finish(1) == CallSlot::Finish::LateDiscard);  // c1 de nuevo (tardia): no cierra a c2
  CHECK_FALSE(s.tryBegin(3, 3000));
  CHECK(s.finish(2) == CallSlot::Finish::Reply);
}
