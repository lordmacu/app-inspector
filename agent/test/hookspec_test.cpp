#include <cctype>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <string>

#include "doctest.h"
#include "hookspec.h"

using namespace insp;

// hooklines.txt: `\xHH` (dos digitos hex) se decodifica a ese byte antes de parsear (casos con NUL y controles); la
// misma regla aplica HookLineTest de Kotlin. La gramatica no usa '\', asi que no hay ambiguedad.
std::string decodeEscapes(const std::string& l) {
  std::string o;
  for (size_t i = 0; i < l.size(); i++) {
    if (l[i] == '\\' && i + 3 < l.size() && l[i + 1] == 'x' && std::isxdigit(static_cast<unsigned char>(l[i + 2])) &&
        std::isxdigit(static_cast<unsigned char>(l[i + 3]))) {
      o += static_cast<char>(std::stoi(l.substr(i + 2, 2), nullptr, 16));
      i += 3;
    } else {
      o += l[i];
    }
  }
  return o;
}

// tools/native-test.ps1 sube hooklines.txt a INSPECTOR_TEST_DATA (los mismos casos que HookLineTest de Kotlin).
TEST_CASE("hooklines.txt: los ok parsean y los bad no") {
  const char* dir = std::getenv("INSPECTOR_TEST_DATA");
  std::string path = std::string(dir ? dir : "/data/local/tmp/agent_test_data") + "/hooklines.txt";
  std::ifstream in(path);
  REQUIRE_MESSAGE(in.good(), "falta " << path);
  int ok = 0, bad = 0;
  for (std::string line; std::getline(in, line);) {
    if (!line.empty() && line.back() == '\r') line.pop_back();
    line = decodeEscapes(line);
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

TEST_CASE("entradas hostiles: sin crash y una linea rechazada no crece el almacen") {
  HookSpec h{};
  std::string err;
  auto rejected = [&](const std::string& line) {
    size_t before = hookStoreBytes();
    bool ok = parseHookLine(line, h, err);
    CHECK(hookStoreBytes() == before);
    return !ok;
  };
  CHECK(rejected(std::string(64 * 1024, 'x')));                                     // 64 KiB sin |
  CHECK(rejected("Lx/A;|" + std::string(64 * 1024, 'm') + "|()V|c|c.n|this|bad"));  // 64 KiB y retorno invalido
  CHECK(rejected("Lx/A;|m|()V|c|c.n|this" + std::string(100000, ',') + "|"));         // 100 000 comas
  std::string many = "this";
  for (int i = 0; i < 100000; i++) many += ",this";
  CHECK(rejected("Lx/A;|m|()V|c|c.n|" + many + "|"));
  CHECK(rejected("Lx/A;|m|(I)V|c|c.n|arg99999999999|"));
  CHECK(rejected("Lx/A;|m|(I)V|c|c.n|arg-1|"));
  const char nulCls[] = "Lx/A\0junk;|m|()V|c|c.n|this|";  // NUL embebido
  CHECK(rejected(std::string(nulCls, sizeof nulCls - 1)));
  const char nulSig[] = "Lx/A;|m|()V\0abc|c|c.n|this|";
  CHECK(rejected(std::string(nulSig, sizeof nulSig - 1)));
  CHECK(rejected("Lx/A;|ma\xc3\xb1" "ana|()V|c|c.n|this|"));  // UTF-8 en el metodo
  CHECK(rejected("Lx/A\tB;|m|()V|c|c.n|this|"));              // control
  // 10 000 dimensiones: parsea (o no) sin crash ni recursion.
  std::string dims(10000, '[');
  parseHookLine("Lx/A;|m|(" + dims + "I)V|c|c.n||", h, err);
  parseHookLine("Lx/A;|m|()V|c|c.n|this.f:" + dims + "I|", h, err);
  CHECK(rejected("Lx/A;|m|()" + dims + "|c|c.n||"));
  // UTF-8 en la clase: como en Kotlin, la clase admite cualquier caracter salvo ; | . [ espacio coma, / vacio y controles.
  REQUIRE_MESSAGE(parseHookLine("Lx/A\xc3\xb1o;|m|()V|c|c.n|this|", h, err), err);
  CHECK(std::string(h.cls) == "x/A\xc3\xb1o");
}

TEST_CASE("almacen de ganchos acotado: lleno -> la linea falla sin internar nada") {
  HookSpec h{};
  std::string err;
  REQUIRE(parseHookLine("Lx/A;|m|()V|c|c.n|this|", h, err));
  size_t used = hookStoreBytes();
  hookStoreSetCapForTest(used + 100);
  CHECK_FALSE(parseHookLine("Lx/A;|" + std::string(200, 'q') + "|()V|c|c.n|this|", h, err));
  CHECK(err == "almacén de ganchos lleno");
  CHECK(hookStoreBytes() == used);
  CHECK(parseHookLine("Lx/A;|m|()V|c|c.n|this|", h, err));  // ya internadas: no ocupa mas
  CHECK(hookStoreBytes() == used);
  CHECK(parseHookLine("Lx/A;|q|()V|c|c.n|this|", h, err));  // "q" + NUL caben en lo que queda
  CHECK(hookStoreBytes() == used + 2);
  hookStoreSetCapForTest(kHookStoreCap);
  CHECK(kHookStoreCap == 512 * 1024);
}

TEST_CASE("parseHookLineTemp valida sin gastar almacén; internHook interna") {
  const char* line = "Lt4/Temp;|soloTemp|(I)V|screen|t4.temp|this,arg0,this.mT4:I|";
  size_t before = hookStoreBytes();
  HookSpec h{};
  HookTemp tmp;
  std::string err;
  REQUIRE(parseHookLineTemp(line, h, tmp, err));
  CHECK(hookStoreBytes() == before);
  CHECK(std::string(h.cls) == "t4/Temp");
  CHECK(std::string(h.sig) == "(I)V");
  CHECK(std::string(h.onEntry.steps[2].field) == "mT4");
  CHECK_FALSE(parseHookLineTemp("Lt4/Temp;|x|(I)V|screen|t4.temp|arg1|", h, tmp, err));
  REQUIRE(parseHookLineTemp(line, h, tmp, err));
  REQUIRE(internHook(h, err));
  CHECK(hookStoreBytes() > before);
  const char* cls = h.cls;
  tmp.clear();
  CHECK(std::string(cls) == "t4/Temp");  // ya no depende de tmp
}

TEST_CASE("capture: pasos de copia, firma * y opciones") {
  HookSpec h{};
  std::string err;
  REQUIRE_MESSAGE(parseHookLine("Lcom/lordmacu/fixture/mem/Sesion;|iniciar|*|capture|cap.Sesion.iniciar|this*1,args*3|ret*3|"
                                "nodos=128,ms=2,porSeg=20",
                                h, err),
                  err);
  CHECK(std::string(h.cls) == "com/lordmacu/fixture/mem/Sesion");
  CHECK(std::string(h.sig) == "*");
  CHECK(std::string(h.category) == "capture");
  REQUIRE(h.onEntry.n == 2);
  CHECK(h.onEntry.steps[0].op == StepOp::Copy);
  CHECK(h.onEntry.steps[0].a == static_cast<int8_t>(CopyFrom::This));
  CHECK(h.onEntry.steps[0].b == 1);
  CHECK(h.onEntry.steps[1].op == StepOp::Copy);
  CHECK(h.onEntry.steps[1].a == static_cast<int8_t>(CopyFrom::Args));
  CHECK(h.onEntry.steps[1].b == 3);
  REQUIRE(h.onReturn.n == 1);
  CHECK(h.onReturn.steps[0].op == StepOp::Copy);
  CHECK(h.onReturn.steps[0].a == static_cast<int8_t>(CopyFrom::Ret));
  CHECK(h.onReturn.steps[0].b == 3);
  REQUIRE(h.capture != nullptr);
  CHECK(h.capture->nodes == 128);
  CHECK(h.capture->ms == 2);
  CHECK(h.capture->perSec == 20);
  CHECK(h.capture->fields == 64);
  CHECK(h.capture->elems == 32);
  CHECK(h.capture->bytes == 16384);
  CHECK(h.capture->burst == 1000);  // por defecto: freno por llamadas al maximo (el limite real es el presupuesto de bytes)
  CHECK_FALSE(h.capture->off);
  // argN con su indice; una linea normal no lleva opciones.
  REQUIRE_MESSAGE(parseHookLine("Lx/A;|m|*|capture|cap.m|arg2*4|ret*1|off", h, err), err);
  CHECK(h.onEntry.steps[0].a == static_cast<int8_t>(CopyFrom::Arg));
  CHECK(h.onEntry.steps[0].c == 2);
  CHECK(h.capture->off);
  REQUIRE_MESSAGE(parseHookLine("Lx/A;|m|()V|c|c.n|this|", h, err), err);
  CHECK(h.capture == nullptr);
}

TEST_CASE("capture: opcion nostack apaga la pila; sin ella queda encendida; nostack=1 es error") {
  HookSpec h{};
  std::string err;
  REQUIRE_MESSAGE(parseHookLine("Lx/A;|m|*|capture|cap.m|this*1||nodos=1,nostack", h, err), err);
  CHECK(h.capture->noStack);
  REQUIRE_MESSAGE(parseHookLine("Lx/A;|m|*|capture|cap.m|this*1||nodos=1", h, err), err);
  CHECK_FALSE(h.capture->noStack);
  CHECK_FALSE(parseHookLine("Lx/A;|m|*|capture|cap.m|this*1||nostack=1", h, err));
}

TEST_CASE("dos lineas capture del mismo metodo con otros pasos u opciones tienen la misma identidad (clase, metodo, firma)") {
  HookSpec a{}, b{};
  std::string err;
  REQUIRE_MESSAGE(parseHookLine("Lx/A;|m|*|capture|cap.m|this*1|ret*1|nodos=10", a, err), err);
  REQUIRE_MESSAGE(parseHookLine("Lx/A;|m|*|capture|cap.m|args*2||porSeg=5,off", b, err), err);
  CHECK(std::string(a.cls) == b.cls);
  CHECK(std::string(a.method) == b.method);
  CHECK(std::string(a.sig) == b.sig);
  CHECK(a.capture != b.capture);  // opciones distintas: copias propias
  HookSpec table[1] = {a};
  CHECK(findSameHook(table, 1, 0, false, b) == 0);
  HookSpec c{};
  REQUIRE_MESSAGE(parseHookLine("Lx/A;|m|*|capture|cap.m|this*1|ret*1|nodos=10", c, err), err);
  CHECK(c.capture == a.capture);  // las mismas opciones no hacen crecer el almacen
}

TEST_CASE("capture: la identidad lleva el nombre y no coincide con un gancho comun del mismo metodo") {
  HookSpec a{}, other{}, common{}, cap{};
  std::string err;
  REQUIRE_MESSAGE(parseHookLine("Lx/A;|m|*|capture|cap.m|this*1|", a, err), err);
  REQUIRE_MESSAGE(parseHookLine("Lx/A;|m|*|capture|cap.otro|this*1|", other, err), err);
  HookSpec table[1] = {a};
  CHECK(findSameHook(table, 1, 0, false, other) == -1);
  REQUIRE_MESSAGE(parseHookLine("Lx/A;|m|()V|c|c.m|this|", common, err), err);
  REQUIRE_MESSAGE(parseHookLine("Lx/A;|m|()V|capture|cap.m|this*1|", cap, err), err);
  HookSpec t2[1] = {common};
  CHECK(findSameHook(t2, 1, 0, false, cap) == -1);
  HookSpec t3[1] = {cap};
  CHECK(findSameHook(t3, 1, 0, false, common) == -1);
}

TEST_CASE("lineas dinamicas de corrutinas (AsyncHookPlanner): parsean con categoria async") {
  const char* lines[] = {
      "Lkotlinx/coroutines/DispatchedTask;|run|()V|async|async.co.run|this|id",
      "Lkotlinx/coroutines/scheduling/CoroutineScheduler;|dispatch|(Ljava/lang/Runnable;Lkotlinx/coroutines/scheduling/"
      "TaskContext;Z)V|async|async.co.post|arg0|",
      "Lkotlinx/coroutines/scheduling/CoroutineScheduler;|dispatch|(Ljava/lang/Runnable;ZZ)V|async|async.co.post|arg0|",
      "Lkotlinx/coroutines/android/HandlerContext;|dispatch|(Lkotlin/coroutines/CoroutineContext;Ljava/lang/Runnable;)V|"
      "async|async.co.post|arg1|",
  };
  for (const char* l : lines) {
    HookSpec h{};
    std::string err;
    REQUIRE_MESSAGE(parseHookLine(l, h, err), l << " -> " << err);
    CHECK(std::string(h.category) == "async");
    REQUIRE(h.onEntry.n == 1);  // el objeto traspasado, primer valor
    CHECK((h.onEntry.steps[0].op == StepOp::This || h.onEntry.steps[0].op == StepOp::Arg));
  }
  HookSpec run{};
  std::string err;
  REQUIRE(parseHookLine(lines[0], run, err));
  REQUIRE(run.onReturn.n == 1);
  CHECK(run.onReturn.steps[0].op == StepOp::ThisId);
}

TEST_CASE("categoria state: solo pasos de entrada (los presets de contenedores parsean)") {
  HookSpec h{};
  std::string err;
  REQUIRE_MESSAGE(parseHookLine("Lkotlinx/coroutines/flow/StateFlowImpl;|setValue|(Ljava/lang/Object;)V|state|state.flow|arg0,this|",
                                h, err), err);
  CHECK(std::string(h.category) == kStateCategory);
  CHECK(h.onEntry.n == 2);
  CHECK_FALSE(parseHookLine("Lx/A;|m|()I|state|state.x|this|ret", h, err));
  CHECK(err == "la categoria state solo admite pasos de entrada");
}
