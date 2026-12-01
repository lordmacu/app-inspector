#include <cstdlib>
#include <cstring>
#include <fstream>
#include <string>

#include "doctest.h"
#include "hookspec.h"

using namespace insp;

// tools/native-test.ps1 sube hooklines.txt a INSPECTOR_TEST_DATA (los mismos casos que HookLineTest de Kotlin).
TEST_CASE("hooklines.txt: los ok parsean y los bad no") {
  const char* dir = std::getenv("INSPECTOR_TEST_DATA");
  std::string path = std::string(dir ? dir : "/data/local/tmp/agent_test_data") + "/hooklines.txt";
  std::ifstream in(path);
  REQUIRE_MESSAGE(in.good(), "falta " << path);
  int ok = 0, bad = 0;
  for (std::string line; std::getline(in, line);) {
    if (!line.empty() && line.back() == '\r') line.pop_back();
    HookSpec h{};
    std::string err;
    if (line.rfind("ok ", 0) == 0) {
      ok++;
      CHECK_MESSAGE(parseHookLine(line.substr(3), h, err), line << " -> " << err);
    } else if (line.rfind("bad ", 0) == 0) {
      bad++;
      CHECK_MESSAGE(!parseHookLine(line.substr(4), h, err), line);
    }
  }
  CHECK(ok > 0);
  CHECK(bad > 0);
}

TEST_CASE("performClick: ruta de 2 saltos") {
  HookSpec h{};
  std::string err;
  REQUIRE_MESSAGE(parseHookLine("Landroid/view/View;|performClick|()Z|ui|ui.click|this,this.mListenerInfo:Landroid/view/"
                                "View$ListenerInfo;.mOnClickListener:Landroid/view/View$OnClickListener;,this.mID:I|",
                                h, err),
                  err);
  CHECK(std::string(h.cls) == "android/view/View");
  CHECK(std::string(h.method) == "performClick");
  CHECK(std::string(h.sig) == "()Z");
  CHECK(std::string(h.category) == "ui");
  CHECK(std::string(h.name) == "ui.click");
  REQUIRE(h.onEntry.n == 3);
  CHECK(h.onReturn.n == 0);
  CHECK(h.onEntry.steps[0].op == StepOp::This);
  CHECK(h.onEntry.steps[1].op == StepOp::Field);
  CHECK(h.onEntry.steps[1].a == -1);
  CHECK(std::string(h.onEntry.steps[1].field) == "mListenerInfo.mOnClickListener");
  CHECK(std::string(h.onEntry.steps[1].fieldSig) == "Landroid/view/View$OnClickListener;");
  CHECK(h.onEntry.steps[2].op == StepOp::Field);
  CHECK(std::string(h.onEntry.steps[2].field) == "mID");
  CHECK(std::string(h.onEntry.steps[2].fieldSig) == "I");
  CHECK(h.flags == 0);
  CHECK(h.peerArg == -1);
}

TEST_CASE("argN, id y ret") {
  HookSpec h{};
  std::string err;
  REQUIRE_MESSAGE(parseHookLine("Lx/A;|m|(ILx/B;)Z|c|c.n|arg0,arg1.f:Lx/C;.g:J,id|ret,id", h, err), err);
  REQUIRE(h.onEntry.n == 3);
  CHECK(h.onEntry.steps[0].op == StepOp::Arg);
  CHECK(h.onEntry.steps[0].a == 0);
  CHECK(h.onEntry.steps[1].op == StepOp::Field);
  CHECK(h.onEntry.steps[1].a == 1);
  CHECK(std::string(h.onEntry.steps[1].field) == "f.g");
  CHECK(std::string(h.onEntry.steps[1].fieldSig) == "J");
  CHECK(h.onEntry.steps[2].op == StepOp::ThisId);
  REQUIRE(h.onReturn.n == 2);
  CHECK(h.onReturn.steps[0].op == StepOp::Ret);
  CHECK(h.onReturn.steps[1].op == StepOp::ThisId);
  // Las cadenas se internan: la misma linea da los mismos punteros.
  HookSpec h2{};
  REQUIRE(parseHookLine("Lx/A;|m|(ILx/B;)Z|c|c.n|arg0,arg1.f:Lx/C;.g:J,id|ret,id", h2, err));
  CHECK(h2.cls == h.cls);
  CHECK(h2.onEntry.steps[1].field == h.onEntry.steps[1].field);
  // id repetido: cuenta para el tope de 8 pero fija el objId una sola vez.
  REQUIRE_MESSAGE(parseHookLine("Lx/A;|m|()V|c|c.n|this,id,this,id|id,id", h, err), err);
  CHECK(h.onEntry.n == 3);
  CHECK(h.onReturn.n == 1);
}

TEST_CASE("rechaza this en retorno") {
  HookSpec h{};
  std::string err;
  CHECK_FALSE(parseHookLine("Lx/A;|m|()V|c|c.n||this", h, err));
  CHECK_FALSE(parseHookLine("Lx/A;|m|()V|c|c.n||this.a:I", h, err));
  CHECK_FALSE(parseHookLine("Lx/A;|m|(I)V|c|c.n||arg0", h, err));
  CHECK_FALSE(parseHookLine("Lx/A;|m|()Z|c|c.n||ret.campo", h, err));
  CHECK_FALSE(parseHookLine("Lx/A;|m|()Z|c|c.n|ret|", h, err));  // ret solo en el retorno
}

TEST_CASE("tipo de campo arreglo [Ljava/lang/String;") {
  HookSpec h{};
  std::string err;
  REQUIRE_MESSAGE(parseHookLine("Lx/A;|m|()V|c|c.n|this.arr:[Ljava/lang/String;|", h, err), err);
  CHECK(std::string(h.onEntry.steps[0].fieldSig) == "[Ljava/lang/String;");
  CHECK(parseHookLine("Lx/A;|m|()V|c|c.n|this.m:[[I|", h, err));
  CHECK_FALSE(parseHookLine("Lx/A;|m|()V|c|c.n|this.arr:[|", h, err));
  CHECK_FALSE(parseHookLine("Lx/A;|m|()V|c|c.n|this.s:Ljava/lang/String|", h, err));  // sin ;
  CHECK_FALSE(parseHookLine("Lx/A;|m|()V|c|c.n|this.s:java.lang.String|", h, err));
  CHECK_FALSE(parseHookLine("Lx/A;|m|()V|c|c.n|this.a:I.b:I.c:I.d:I|", h, err));      // 4 saltos
  CHECK(parseHookLine("Lx/A;|m|()V|c|c.n|this.a:Lx/B;.b:Lx/C;.c:I|", h, err));       // 3 saltos
}

TEST_CASE("clase mal formada o con punto y coma de menos") {
  HookSpec h{};
  std::string err;
  CHECK_FALSE(parseHookLine("x/A;|m|()V|c|c.n|this|", h, err));
  CHECK_FALSE(parseHookLine("Lx/A|m|()V|c|c.n|this|", h, err));
  CHECK_FALSE(parseHookLine("Lx.A;|m|()V|c|c.n|this|", h, err));
  CHECK_FALSE(parseHookLine("L;|m|()V|c|c.n|this|", h, err));
  CHECK_FALSE(parseHookLine("Lx/A;|m|()V|c|c.n|this", h, err));         // falta un |
  CHECK_FALSE(parseHookLine("Lx/A;|m|()V|Cat|c.n|this|", h, err));      // categoria con mayusculas
  CHECK_FALSE(parseHookLine("Lx/A;|m|(I)V|c|c.n|arg3|", h, err));       // arg3 con 1 parametro
  CHECK_FALSE(parseHookLine("Lx/A;|m|(I)V|c|c.n|arg01|", h, err));      // cero a la izquierda
  CHECK_FALSE(parseHookLine("Lx/A;|m|(I|c|c.n|this|", h, err));         // firma
  CHECK_FALSE(parseHookLine("Lx/A;|m|()V|c|c.n|this,,id|", h, err));    // paso vacio
  CHECK_FALSE(parseHookLine("Lx/A;|m|()V|c|c.n|this,this,this,this,this,this,this,this,this|", h, err));  // 9 pasos
  CHECK(parseHookLine("Lx/A;|getX-impl|()I|c|c.n|this|", h, err));      // nombre Kotlin con guion
}
