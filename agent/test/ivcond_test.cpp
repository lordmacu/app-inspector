#include <cstdlib>
#include <fstream>
#include <string>

#include "doctest.h"
#include "ivcond.h"

using namespace insp;

namespace {
Cond P(const std::string& t) {
  Cond c; std::string err;
  REQUIRE_MESSAGE(parseCond(t, c, err), t << " -> " << err);
  return c;
}
ReadValue I(int64_t v) { ReadValue r; r.kind = ReadValue::Int; r.i = v; return r; }
ReadValue S(const char* s) { ReadValue r; r.kind = ReadValue::String; r.s = s; return r; }
ReadValue K(ReadValue::Kind k) { ReadValue r; r.kind = k; return r; }
}  // namespace

// tools/native-test.ps1 sube conditions.txt a INSPECTOR_TEST_DATA (los mismos casos que ConditionTextTest de Kotlin).
TEST_CASE("conditions.txt: los ok parsean y los bad no") {
  const char* dir = std::getenv("INSPECTOR_TEST_DATA");
  std::string path = std::string(dir ? dir : "/data/local/tmp/agent_test_data") + "/conditions.txt";
  std::ifstream in(path);
  REQUIRE_MESSAGE(in.good(), "falta " << path);
  int ok = 0, bad = 0;
  for (std::string line; std::getline(in, line);) {
    if (!line.empty() && line.back() == '\r') line.pop_back();
    Cond c; std::string err;
    if (line.rfind("ok ", 0) == 0) { ok++; CHECK_MESSAGE(parseCond(line.substr(3), c, err), line << " -> " << err); }
    else if (line.rfind("bad", 0) == 0 && (line.size() == 3 || line[3] == ' ')) {
      bad++; CHECK_MESSAGE(!parseCond(line.size() > 4 ? line.substr(4) : "", c, err), line);
    }
  }
  CHECK(ok >= 20); CHECK(bad >= 40);
}

TEST_CASE("condicion vacia = sin condicion") {
  Cond c = P("  ");
  CHECK(c.empty);
  CHECK(evalCond(c, K(ReadValue::Unreadable)) == Tri::True);
}

TEST_CASE("estructura parseada") {
  Cond c = P("this.a:La/B;.b:I != 3");
  CHECK(c.origin.isThis); CHECK(c.neq);
  REQUIRE(c.origin.path.size() == 2);
  CHECK(c.origin.path[0].name == "a"); CHECK(c.origin.path[0].sig == "La/B;"); CHECK(c.origin.path[1].sig == "I");
  CHECK(c.literal.kind == IV_INT); CHECK(c.literal.i == 3);
  Cond d = P("arg2==9999999999");
  CHECK_FALSE(d.origin.isThis); CHECK(d.origin.argIndex == 2); CHECK(d.literal.kind == IV_LONG);
  Cond e = P("arg0==\"a\\\"b\"");
  CHECK(e.literal.kind == IV_STRING); CHECK(e.literal.s == "a\"b");
}

TEST_CASE("arg0 == 21 con INT 21 -> True") {
  CHECK(evalCond(P("arg0 == 21"), I(21)) == Tri::True);
  CHECK(evalCond(P("arg0 == 21"), I(22)) == Tri::False);
  CHECK(evalCond(P("arg0 != 21"), I(22)) == Tri::True);
  CHECK(evalCond(P("arg0 != 21"), I(21)) == Tri::False);
  ReadValue l; l.kind = ReadValue::Long; l.i = 9999999999LL;
  CHECK(evalCond(P("arg0==9999999999"), l) == Tri::True);
  ReadValue d; d.kind = ReadValue::Double; d.d = 21.0;
  CHECK(evalCond(P("arg0==21"), d) == Tri::True);
  ReadValue b; b.kind = ReadValue::Bool; b.i = 1;
  CHECK(evalCond(P("arg0==true"), b) == Tri::True);
  CHECK(evalCond(P("arg0==false"), b) == Tri::False);
  CHECK(evalCond(P("arg0==1"), b) == Tri::Unknown);   // tipos que no se comparan
}

TEST_CASE("this.nombre:Ljava/lang/String; != \"x\"") {
  Cond c = P("this.nombre:Ljava/lang/String; != \"x\"");
  CHECK(evalCond(c, S("y")) == Tri::True);
  CHECK(evalCond(c, S("x")) == Tri::False);
  CHECK(evalCond(c, K(ReadValue::Null)) == Tri::True);
  CHECK(evalCond(c, I(3)) == Tri::Unknown);
}

TEST_CASE("origen ilegible -> Unknown") {
  for (const char* t : {"arg0==1", "arg0!=1", "arg0==null", "arg0==\"x\"", "arg0==true"}) {
    CHECK(evalCond(P(t), K(ReadValue::Unreadable)) == Tri::Unknown);
  }
}

TEST_CASE("null == null") {
  CHECK(evalCond(P("arg0==null"), K(ReadValue::Null)) == Tri::True);
  CHECK(evalCond(P("arg0!=null"), K(ReadValue::Null)) == Tri::False);
  CHECK(evalCond(P("arg0==null"), K(ReadValue::Object)) == Tri::False);
  CHECK(evalCond(P("arg0!=null"), S("x")) == Tri::True);
  CHECK(evalCond(P("arg0==null"), I(0)) == Tri::Unknown);
}
