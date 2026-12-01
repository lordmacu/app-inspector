#include "budget.h"
#include "doctest.h"

using namespace insp;

TEST_CASE("RateWindow: el cupo 101 se rechaza y la ventana se reinicia al pasar 1 s") {
  RateWindow w(100);
  const uint64_t t0 = 5ull * 1000000000ull;
  int ok = 0;
  for (int i = 0; i < 100; i++) ok += w.take(t0 + static_cast<uint64_t>(i)) ? 1 : 0;
  CHECK(ok == 100);
  CHECK_FALSE(w.take(t0 + 1000));                         // el 101 dentro de la misma ventana
  CHECK_FALSE(w.take(t0 + 999999999ull));                 // todavia dentro de 1 s
  CHECK(w.take(t0 + 1000000000ull));                      // ventana nueva
  int ok2 = 1;
  for (int i = 0; i < 150; i++) ok2 += w.take(t0 + 1000000001ull + static_cast<uint64_t>(i)) ? 1 : 0;
  CHECK(ok2 == 100);
}

TEST_CASE("RateWindow: tope 1 y primera llamada con reloj en 0") {
  RateWindow w(1);
  CHECK(w.take(1000000000ull));
  CHECK_FALSE(w.take(1000000001ull));
}

TEST_CASE("RateWindow: un reloj anterior al inicio de la ventana no la reinicia") {
  RateWindow w(2);
  const uint64_t t0 = 10ull * 1000000000ull;
  CHECK(w.take(t0));
  CHECK(w.take(t0 + 5));
  CHECK_FALSE(w.take(t0 - 1000));  // lectura vieja de otro hilo: sin reinicio, sin cupo extra
  CHECK_FALSE(w.take(t0 - 2000000000ull));
  CHECK(w.take(t0 + 1000000000ull));  // la ventana siguiente si
}
