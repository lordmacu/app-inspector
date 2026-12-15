#include "doctest.h"
#include "filter.h"

TEST_CASE("filter preset") {
  auto f = insp::Filter::appPreset();
  CHECK(f.matches("Lcom/arkiv/X;"));
  CHECK_FALSE(f.matches("Landroidx/compose/A;"));
  CHECK_FALSE(f.matches("Ljava/lang/String;"));
  CHECK_FALSE(f.matches("Lorg/apache/harmony/dalvik/ddmc/DdmServer;"));
  CHECK_FALSE(f.matches("Lorg/apache/http/A;"));
  CHECK_FALSE(f.matches("Lorg/xmlpull/v1/XmlPullParserFactory;"));
  CHECK_FALSE(f.matches("Lorg/xml/sax/A;"));
  CHECK_FALSE(f.matches("Lorg/w3c/dom/A;"));
  CHECK_FALSE(f.matches("Lgov/nist/javax/sip/A;"));
  CHECK_FALSE(f.matches("Lmiui/content/res/ThemeZipFile;"));  // ruido MIUI del Redmi
  CHECK_FALSE(f.matches("Lmiuix/animation/A;"));
  CHECK_FALSE(f.matches("L$Proxy0;"));
  CHECK(f.matches("Lorg/apache/commons/A;"));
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
TEST_CASE("filter exclude de clase sin paquete coincide solo con esa clase") {
  insp::Filter f; f.set({}, {"a;", "b."});
  CHECK_FALSE(f.matches("La;"));
  CHECK(f.matches("Lab;"));
  CHECK(f.matches("Lapp/X;"));
  CHECK(f.matches("Lau/Y;"));
  CHECK_FALSE(f.matches("Lb/a;"));
}
TEST_CASE("filter: gana el prefijo mas largo entre include y exclude") {
  insp::Filter f; f.set({"com.google.android.exoplayer."}, insp::Filter::appExclude());
  CHECK(f.matches("Lcom/google/android/exoplayer/Player;"));   // include explicito vence al preset com.google.
  CHECK_FALSE(f.matches("Lcom/google/gson/Gson;"));             // fuera del include
  CHECK_FALSE(f.matches("Lcom/arkiv/X;"));                      // con include, lo demas no coincide
  insp::Filter g; g.set({"com.a.", "com.a.b.c."}, {"com.a.b."});
  CHECK(g.matches("Lcom/a/X;"));
  CHECK_FALSE(g.matches("Lcom/a/b/X;"));  // exclude mas largo que com.a.
  CHECK(g.matches("Lcom/a/b/c/X;"));      // include mas largo que el exclude
  insp::Filter t; t.set({"com.a."}, {"com.a."});
  CHECK_FALSE(t.matches("Lcom/a/X;"));    // empate: gana el exclude
}

TEST_CASE("filter igualdad: mismo contenido es igual, distinto no") {
  insp::Filter a, b, c;
  a.set({"com.a."}, {"com.a.b."});
  b.set({"com.a."}, {"com.a.b."});
  c.set({"com.a."}, {});
  CHECK(a == b);
  CHECK_FALSE(a == c);
}
