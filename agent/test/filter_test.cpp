#include "doctest.h"
#include "filter.h"

TEST_CASE("filter preset") {
  auto f = insp::Filter::appPreset();
  CHECK(f.matches("Lcom/arkiv/X;"));
  CHECK_FALSE(f.matches("Landroidx/compose/A;"));
  CHECK_FALSE(f.matches("Ljava/lang/String;"));
}
TEST_CASE("filter include/exclude") {
  insp::Filter f; f.set({"com.a."}, {"com.a.b."});
  CHECK(f.matches("Lcom/a/C;"));
  CHECK_FALSE(f.matches("Lcom/a/b/C;"));
  CHECK_FALSE(f.matches("Lorg/z/C;"));
}
TEST_CASE("filter ignora prefijos vacios") {
  insp::Filter f; f.set({}, {""});
  CHECK(f.matches("Lcom/a/C;"));
  f.set({"", "com.a."}, {});
  CHECK(f.matches("Lcom/a/C;"));
  CHECK_FALSE(f.matches("Lorg/z/C;"));
}
