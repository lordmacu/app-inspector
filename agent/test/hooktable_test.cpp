#include <cstring>
#include <set>
#include <string>
#include <utility>
#include <vector>

#include "doctest.h"
#include "hooktable.h"
#include "sig.h"

using namespace insp;

TEST_CASE("la tabla de ganchos se valida") {
  size_t n = 0;
  const HookSpec* t = hookTable(&n);
  REQUIRE(t != nullptr);
  REQUIRE(n > 0);
  CHECK(n < 0xFFFF);  // hookId es u16
  std::set<std::string> seen;
  for (size_t i = 0; i < n; i++) {
    const HookSpec& h = t[i];
    INFO("gancho " << i << ": " << (h.cls ? h.cls : "?") << "." << (h.method ? h.method : "?"));
    ParsedSig p;
    CHECK(parseSignature(h.sig, p));  // firma bien formada
    std::string why;
    CHECK_MESSAGE(validateHook(h, why), why);
    std::string whyTable;
    CHECK_MESSAGE(validateHook(t, i, whyTable), whyTable);  // incluye: sin duplicados en TODA la tabla
    CHECK(std::strncmp(h.name, kUnavailablePrefix, std::strlen(kUnavailablePrefix)) != 0);
    CHECK(seen.insert(std::string(h.cls) + "." + h.method + h.sig).second);  // sin duplicados
  }
}

TEST_CASE("la tabla trae el gancho de prueba sobre Steps.render con RET") {
  size_t n = 0;
  const HookSpec* t = hookTable(&n);
  bool found = false;
  for (size_t i = 0; i < n; i++) {
    if (std::strcmp(t[i].cls, "com/lordmacu/fixture/flow/Steps") == 0 && std::strcmp(t[i].method, "render") == 0) {
      found = true;
      CHECK(std::strcmp(t[i].sig, "(Lcom/lordmacu/fixture/flow/Token;)Ljava/lang/String;") == 0);
      CHECK(t[i].onReturn.n == 1);
      CHECK(t[i].onReturn.steps[0].op == StepOp::Ret);
    }
  }
  CHECK(found);
}

TEST_CASE("validateHook(tabla, i) rechaza (clase, metodo, firma) repetidos") {
  const HookSpec t[] = {
      {"java/io/InputStream", "read", "([BII)I", "red", "a", {}, {RET()}},
      {"java/io/InputStream", "read", "()I", "red", "b", {}, {RET()}},      // otra firma: vale
      {"java/io/InputStream", "read", "([BII)I", "eventos", "c", {}, {}},  // repetido (aunque cambie el resto)
  };
  std::string why;
  CHECK(validateHook(t, 0, why));
  CHECK(validateHook(t, 1, why));
  CHECK_FALSE(validateHook(t, 2, why));
  CHECK(why.find("duplicado del gancho 0") != std::string::npos);
}

TEST_CASE("splitSignature") {
  std::vector<std::string> p;
  std::string r;
  REQUIRE(splitSignature("(I[BLjava/lang/String;[[Lcom/x/Y;J)V", p, r));
  CHECK(p == std::vector<std::string>{"I", "[B", "Ljava/lang/String;", "[[Lcom/x/Y;", "J"});
  CHECK(r == "V");
  REQUIRE(splitSignature("()[B", p, r));
  CHECK(p.empty());
  CHECK(r == "[B");
  CHECK_FALSE(splitSignature("(I", p, r));
  CHECK_FALSE(splitSignature("(I)VX", p, r));
  CHECK_FALSE(splitSignature(nullptr, p, r));
}

TEST_CASE("validateHook rechaza entradas mal armadas") {
  std::string why;
  auto bad = [&](HookSpec h) { return !validateHook(h, why); };
  const char* c = "java/io/InputStream";
  CHECK_FALSE(bad({c, "read", "([BII)I", "red", "read", {}, {RET_BYTES_FROM_ENTRY(0, 1)}}));
  CHECK_FALSE(bad({c, "read", "([BII)I", "red", "read", {ARG_BYTES(0, 1, 2), THIS_ID()}, {RET()}}));
  CHECK(bad({c, "read", "([BII", "red", "read", {}, {}}));                      // firma mal formada
  CHECK(bad({"java.io.InputStream", "read", "()I", "red", "read", {}, {}}));    // clase con puntos
  CHECK(bad({"Ljava/io/InputStream;", "read", "()I", "red", "read", {}, {}}));  // clase como firma
  CHECK(bad({c, "read", "()I", "", "read", {}, {}}));                           // sin categoria
  CHECK(bad({c, "read", "(I)I", "red", "read", {ARG(1)}, {}}));                 // ARG fuera de rango
  CHECK(bad({c, "read", "(I)I", "red", "read", {RET()}, {}}));                  // RET en la entrada
  CHECK(bad({c, "read", "([BII)I", "red", "read", {ARG_BYTES(1, 1, 2)}, {}}));  // ARG_BYTES sobre un int
  CHECK(bad({c, "read", "([BJI)I", "red", "read", {ARG_BYTES(0, 1, 2)}, {}}));  // offset long
  CHECK(bad({c, "read", "([BII)J", "red", "read", {}, {RET_BYTES_FROM_ENTRY(0, 1)}}));  // no devuelve int
  CHECK(bad({c, "read", "([BII)I", "red", "read", {RET_BYTES_FROM_ENTRY(0, 1)}, {}}));  // en la entrada
  CHECK(bad({c, "read", "(I)V", "red", "read", {FIELD(0, "fd", "I")}, {}}));    // FIELD sobre un int
  CHECK(bad({c, "read", "()V", "red", "read", {FIELD(-1, "fd", "Q")}, {}}));    // firma de campo mala
  CHECK(bad({c, "read", "()V", "red", "read", {THIS_ID(), THIS_ID()}, {}}));    // THIS_ID repetido
  CHECK(bad({c, "read", "()V", "red", "read",
             {THIS_ID(), ARG(0), ARG(0), ARG(0), ARG(0), ARG(0), ARG(0), ARG(0), ARG(0)}, {}}));  // > kMaxSteps
  CHECK_FALSE(bad({c, "read", "()V", "red", "read", {FIELD(-1, "impl", "Ljava/net/SocketImpl;")}, {THIS_ID()}}));
}

TEST_CASE("presupuesto por trama: los BYTES se recortan para que el HOOK siempre quepa en el ring") {
  const size_t ring = 128 * 1024, max = 64 * 1024, header = 4096;
  CHECK(hookValueCap(max, 0, ring) == max);  // sin valores variables / uno solo: el tope de LIMITS
  CHECK(hookValueCap(max, 1, ring) == max);
  CHECK(hookValueCap(100, 2, ring) == 100);  // un LIMITS chico manda
  for (int n = 2; n <= 8; n++) {
    size_t cap = hookValueCap(max, n, ring);
    INFO("n=" << n);
    CHECK(cap < max);
    CHECK(cap * static_cast<size_t>(n) + header < ring);  // n valores llenos + cabeceras caben
  }
}

TEST_CASE("la tabla trae los ganchos de eventos con las categorias y nombres del brief") {
  size_t n = 0;
  const HookSpec* t = hookTable(&n);
  std::set<std::string> names;
  for (size_t i = 0; i < n; i++) names.insert(t[i].name);
  for (const char* want : {"prefs.put", "prefs.get", "prefs.commit", "sql.exec", "log", "intent.start", "intent.broadcast",
                           "intent.service", "crypto.init", "crypto.final", "dex.load", "lib.load", "exception.throw",
                           "exception.catch"})
    CHECK_MESSAGE(names.count(want) == 1, want);
  // Log.println_native es nativo: no se engancha.
  for (size_t i = 0; i < n; i++) CHECK(std::strcmp(t[i].method, "println_native") != 0);
  // Los dos ganchos de excepciones son virtuales (sin metodo).
  for (size_t i = 0; i < n; i++)
    if (std::strncmp(t[i].name, "exception.", 10) == 0) CHECK(t[i].virt);
}

TEST_CASE("validateHook: pasos de eventos") {
  std::string why;
  auto bad = [&](HookSpec h) { return !validateHook(h, why); };
  const char* c = "android/database/sqlite/SQLiteConnection";
  CHECK_FALSE(bad({c, "execute", "(Ljava/lang/String;[Ljava/lang/Object;)V", "sql", "sql.exec", {},
                   {ARG(0), ENTRY_ARG_TEXT(1), ELAPSED_US()}}));
  CHECK(bad({c, "execute", "(Ljava/lang/String;[Ljava/lang/Object;)V", "sql", "sql.exec", {ELAPSED_US()}, {}}));      // en la entrada
  CHECK(bad({c, "execute", "(Ljava/lang/String;I)V", "sql", "sql.exec", {}, {ENTRY_ARG_TEXT(0)}}));                   // no es Object[]
  CHECK(bad({c, "execute", "(Ljava/lang/String;)V", "sql", "sql.exec", {INTENT_EXTRAS(1)}, {}}));                     // fuera de rango
  CHECK_FALSE(bad({c, "execute", "(Ljava/lang/String;)V", "sql", "sql.exec", {CONST_INT(4), FIELD(0, "a.b.c", "Ljava/lang/String;")}, {}}));
  CHECK_FALSE(bad({"", "throw", "()V", "exception", "exception.throw", {}, {}, true}));
}

TEST_CASE("pasos de eventos nuevos: CONST_INT de 32 bits, OUTCOME, ARG/FIELD en el retorno, offset -1") {
  CHECK(CONST_INT(100000).n == 100000);
  std::string why;
  auto bad = [&](HookSpec h) { return !validateHook(h, why); };
  const char* c = "android/app/SharedPreferencesImpl";
  CHECK_FALSE(bad({c, "getInt", "(Ljava/lang/String;I)I", "prefs", "prefs.get", {}, {ARG(0), RET(), FIELD(-1, "mFile.path", "Ljava/lang/String;")}}));
  CHECK(bad({c, "getInt", "(Ljava/lang/String;I)I", "prefs", "prefs.get", {OUTCOME()}, {}}));                        // en la entrada
  CHECK(bad({c, "getInt", "(Ljava/lang/String;I)I", "prefs", "prefs.get", {ENTRY_ARG_TEXT(0)}, {}}));                // en la entrada
  CHECK(bad({c, "getInt", "(Ljava/lang/String;I)I", "prefs", "prefs.get", {}, {ENTRY_ARG_TEXT(0)}}));                // no es Object[]
  CHECK_FALSE(bad({c, "x", "([BII[B)I", "crypto", "crypto.update", {}, {ARG_BYTES(0, 1, 2), RET_BYTES_FROM_ENTRY(3, -1)}}));
  CHECK_FALSE(bad({c, "x", "([Ljava/nio/ByteBuffer;)V", "dex", "dex.load", {BUFFER_BYTES(0)}, {}}));
}

TEST_CASE("validateHook: INTENT_EXTRAS y BUFFER_BYTES solo en onEntry") {
  std::string why;
  auto bad = [&](HookSpec h) { return !validateHook(h, why); };
  const char* c = "android/app/ContextImpl";
  CHECK_FALSE(bad({c, "m", "(Landroid/content/Intent;)V", "intent", "intent.start", {INTENT_EXTRAS(0)}, {}}));
  CHECK(bad({c, "m", "(Landroid/content/Intent;)V", "intent", "intent.start", {}, {INTENT_EXTRAS(0)}}));
  CHECK(bad({c, "m", "(Ljava/nio/ByteBuffer;)V", "dex", "dex.load", {}, {BUFFER_BYTES(0)}}));
}
