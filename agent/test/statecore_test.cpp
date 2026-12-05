#include <algorithm>
#include <string>
#include <vector>

#include "doctest.h"
#include "jvmti.h"
#include "launchcfg.h"
#include "statecore.h"
#include "statewatch.h"

using namespace insp;

namespace {
std::vector<uint8_t> hex(const char* s) {
  std::vector<uint8_t> v; int hi = -1;
  for (; *s; ++s) {
    if (*s == ' ') continue;
    int d = (*s <= '9') ? *s - '0' : (*s | 0x20) - 'a' + 10;
    if (hi < 0) hi = d; else { v.push_back((uint8_t)(hi * 16 + d)); hi = -1; }
  }
  return v;
}
void p32(std::vector<uint8_t>& f, uint32_t v) { for (int i = 0; i < 4; i++) f.push_back(uint8_t(v >> (8 * i))); }
// HOOK con un valor INT: len | 08 | ts | tid | hookId | fase 1 | obj | n=1 | INT v
std::vector<uint8_t> hookWithInt(uint16_t hookId, uint64_t obj, int32_t v) {
  std::vector<uint8_t> f(4, 0);
  f.push_back(0x08);
  for (int i = 0; i < 8; i++) f.push_back(0);
  p32(f, 1);
  f.push_back(uint8_t(hookId)); f.push_back(uint8_t(hookId >> 8));
  f.push_back(1);
  for (int i = 0; i < 8; i++) f.push_back(uint8_t(obj >> (8 * i)));
  f.push_back(1);
  f.push_back(0x02); p32(f, uint32_t(v));
  uint32_t len = uint32_t(f.size() - 4);
  for (int i = 0; i < 4; i++) f[i] = uint8_t(len >> (8 * i));
  return f;
}
int32_t rd(const std::vector<uint8_t>& f, size_t at) {
  return int32_t(f[at] | f[at + 1] << 8 | f[at + 2] << 16 | uint32_t(f[at + 3]) << 24);
}
int32_t firstInt(const std::vector<uint8_t>& f) { return rd(f, 30); }  // tras n (28) y el tag (29)
int32_t lastInt(const std::vector<uint8_t>& f) { return rd(f, f.size() - 4); }
}  // namespace

TEST_CASE("hookFrameAppendInt sobre la trama dorada de HOOK") {
  auto f = hex("25000000 08 0100000000000000 02000000 0300 01 0400000000000000 01 0d 00 02000000 02000000 6869");
  hookFrameAppendInt(f, 7);
  CHECK(f == hex("2a000000 08 0100000000000000 02000000 0300 01 0400000000000000 02 0d 00 02000000 02000000 6869 02 07000000"));
}

TEST_CASE("hookFrameAppendString agrega STRING sin truncar") {
  auto f = hex("25000000 08 0100000000000000 02000000 0300 01 0400000000000000 01 0d 00 02000000 02000000 6869");
  hookFrameAppendString(f, "ab");
  CHECK(f == hex("2d000000 08 0100000000000000 02000000 0300 01 0400000000000000 02 0d 00 02000000 02000000 6869 08 00 02000000 6162"));
}

TEST_CASE("StateWatchTable: misma clave = mismo id; baja y alta reactiva el mismo id; tope") {
  StateWatchTable t(0x7000, 2); uint16_t a, b, c;
  CHECK(t.add({"La;", "x", ""}, a) == StateWatchTable::Add::Added); CHECK(a == 0x7000);
  CHECK(t.add({"La;", "x", ""}, b) == StateWatchTable::Add::Existing); CHECK(b == a);
  CHECK(t.remove(a)); CHECK_FALSE(t.remove(a));
  CHECK_FALSE(t.active(a));
  CHECK(t.add({"La;", "x", ""}, b) == StateWatchTable::Add::Reactivated); CHECK(b == a);
  CHECK(t.active(a));
  CHECK(t.key(a)->b == "x");
  t.add({"La;", "y", ""}, c); CHECK(t.add({"La;", "z", ""}, c) == StateWatchTable::Add::Full);
}

TEST_CASE("StateWatchTable: un alta fallida (drop) no consume id, aunque se repita mas veces que el tope") {
  StateWatchTable t(0x7100, 2); uint16_t id;
  for (int i = 0; i < 3; i++) { REQUIRE(t.add({"", std::to_string(i), "hw4"}, id) == StateWatchTable::Add::Added); CHECK(id == 0x7100); t.drop(id); }
  CHECK_FALSE(t.active(0x7100));
  CHECK(t.add({"", "ok", "hw4"}, id) == StateWatchTable::Add::Added); CHECK(id == 0x7100);
}

TEST_CASE("StateWatchTable: drop de un id que ya no es el ultimo lo desactiva") {
  StateWatchTable t(0x7200, 4); uint16_t a, b, c;
  t.add({"", "A", "hw4"}, a); t.add({"", "B", "hw4"}, b);
  t.drop(a);
  CHECK_FALSE(t.active(a));
  REQUIRE(t.add({"", "C", "hw4"}, c) == StateWatchTable::Add::Added);
  CHECK(c != a); CHECK(c != b);
  CHECK(t.active(b));
}

TEST_CASE("StateWatchTable: una baja real no libera el id (ya emitio): tabla llena = Full") {
  StateWatchTable t(0x7100, 2); uint16_t a, b, c;
  t.add({"", "1", "hw4"}, a); t.add({"", "2", "hw4"}, b);
  CHECK(t.remove(a));
  CHECK(t.add({"", "3", "hw4"}, c) == StateWatchTable::Add::Full);
  CHECK(t.add({"", "1", "hw4"}, c) == StateWatchTable::Add::Reactivated); CHECK(c == a);
}

TEST_CASE("coalescer: 10 000 escrituras en 1 s -> 50 enseguida y la ultima al cerrar la ventana") {
  StateCoalescer co; std::vector<std::vector<uint8_t>> out;
  StateSink sink = [&](const uint8_t* p, size_t n) { out.emplace_back(p, p + n); return true; };
  for (int i = 1; i <= 10000; i++) { auto f = hookWithInt(0x7000, 12, i); co.offer(0x7000, 12, i * 100000ull, f, sink); }
  CHECK(out.size() == 50);
  co.flush(1000100000ull + 1, sink);
  REQUIRE(out.size() == 51);
  CHECK(firstInt(out.back()) == 10000);
  CHECK(lastInt(out.back()) == 10000 - 50 - 1);
  int64_t total = 0; for (auto& f : out) total += 1 + lastInt(f); CHECK(total == 10000);
}

TEST_CASE("coalescer: una escritura tras la ventana saca primero la pendiente vencida") {
  StateCoalescer co; std::vector<std::vector<uint8_t>> out;
  StateSink sink = [&](const uint8_t* p, size_t n) { out.emplace_back(p, p + n); return true; };
  for (int i = 1; i <= 52; i++) { auto f = hookWithInt(0x7000, 1, i); co.offer(0x7000, 1, 1000 + i, f, sink); }
  CHECK(out.size() == 50);
  auto f = hookWithInt(0x7000, 1, 99); co.offer(0x7000, 1, 2000000000ull, f, sink);
  REQUIRE(out.size() == 52);
  CHECK(firstInt(out[50]) == 52); CHECK(lastInt(out[50]) == 1);  // pendiente: 2 escrituras, 1 escondida
  CHECK(firstInt(out[51]) == 99); CHECK(lastInt(out[51]) == 0);
}

TEST_CASE("coalescer: dos campos del mismo objeto por encima del tope -> el ultimo valor de cada uno sale exacto") {
  StateCoalescer co; std::vector<std::vector<uint8_t>> out;
  StateSink sink = [&](const uint8_t* p, size_t n) { out.emplace_back(p, p + n); return true; };
  for (int i = 1; i <= 60; i++) {
    auto a = hookWithInt(0x7000, 7, 1000 + i); co.offer(0x7000, 7, i * 1000ull, a, sink, 0xa1);
    auto b = hookWithInt(0x7000, 7, 2000 + i); co.offer(0x7000, 7, i * 1000ull + 1, b, sink, 0xb2);
  }
  CHECK(out.size() == 100);  // 50 por campo
  co.flush(2 * kStateWindowNs, sink);
  REQUIRE(out.size() == 102);
  std::vector<int32_t> last{firstInt(out[100]), firstInt(out[101])};
  std::sort(last.begin(), last.end());
  CHECK(last == std::vector<int32_t>{1060, 2060});
  CHECK(lastInt(out[100]) == 9); CHECK(lastInt(out[101]) == 9);
  int64_t total = 0; for (auto& f : out) total += 1 + lastInt(f); CHECK(total == 120);
}

TEST_CASE("coalescer: tabla llena -> offer false; clave inactiva 2 ventanas se libera en flush") {
  StateCoalescer co; StateSink sink = [](const uint8_t*, size_t) { return true; };
  for (size_t i = 0; i < kStateKeys; i++) { auto f = hookWithInt(0x7000, i, 1); CHECK(co.offer(0x7000, i, 10, f, sink)); }
  auto f = hookWithInt(0x7000, kStateKeys, 1);
  CHECK_FALSE(co.offer(0x7000, kStateKeys, 20, f, sink));
  co.flush(10 + 2 * kStateWindowNs, sink);
  f = hookWithInt(0x7000, kStateKeys, 1);
  CHECK(co.offer(0x7000, kStateKeys, 10 + 2 * kStateWindowNs, f, sink));
}

TEST_CASE("coalescer: flushWatch saca solo las pendientes de esa vigilancia") {
  StateCoalescer co; std::vector<std::vector<uint8_t>> out;
  StateSink sink = [&](const uint8_t* p, size_t n) { out.emplace_back(p, p + n); return true; };
  for (uint16_t w : {0x7000, 0x7001})
    for (int i = 1; i <= 52; i++) { auto f = hookWithInt(w, 1, i); co.offer(w, 1, 100 + i, f, sink); }
  CHECK(out.size() == 100);
  co.flushWatch(0x7001, sink);
  REQUIRE(out.size() == 101);
  CHECK(firstInt(out.back()) == 52);
  co.flushWatch(0x7001, sink);
  CHECK(out.size() == 101);
}

namespace { std::vector<std::vector<uint8_t>>* gOut; bool grab(const uint8_t* p, size_t n) { gOut->emplace_back(p, p + n); return true; } }
TEST_CASE("stateEmitHooks usa el destino inyectado") {
  std::vector<std::vector<uint8_t>> out; gOut = &out;
  stateSetEmitHooksForTest(grab);
  uint8_t b[2] = {1, 2};
  CHECK(stateEmitHooks(b, 2));
  stateSetEmitHooksForTest(nullptr);
  CHECK(out.size() == 1);
}

TEST_CASE("coalescer: un now que retrocede se trata como dentro de la ventana") {
  StateCoalescer co; std::vector<std::vector<uint8_t>> out;
  StateSink sink = [&](const uint8_t* p, size_t n) { out.emplace_back(p, p + n); return true; };
  for (int i = 1; i <= 50; i++) { auto f = hookWithInt(0x7000, 1, i); co.offer(0x7000, 1, 1000000000ull + i, f, sink); }
  CHECK(out.size() == 50);
  auto f = hookWithInt(0x7000, 1, 51); co.offer(0x7000, 1, 500, f, sink);  // reloj leido antes, llega tarde
  CHECK(out.size() == 50);  // no abre ventana nueva
  co.flush(400, sink);       // el reloj del emisor tambien va atrasado
  CHECK(out.size() == 50);
}

TEST_CASE("estado: nombre del gancho, coincidencia de campos y respuestas") {
  StateCmd c; REQUIRE(parseWatchLine("Lcom/x/Y;|tok|I|", c));
  CHECK(stateHookName(c) == "Lcom/x/Y;.tok:I");
  CHECK(stateFieldMatches(c, "tok", "I"));
  CHECK_FALSE(stateFieldMatches(c, "tok", "J"));
  CHECK_FALSE(stateFieldMatches(c, "otro", "I"));
  REQUIRE(parseWatchLine("Lcom/x/Y;|*||", c));
  CHECK(stateHookName(c) == "Lcom/x/Y;.*");
  CHECK(stateFieldMatches(c, "cualquiera", "J"));
  CHECK(stateReplyOk(0x7000, false).msg == "instalada");
  CHECK(stateReplyOk(0x7001, true).msg == "pendiente: la clase aún no se cargó");
  CHECK(stateReplyOk(0x7001, true).count == 0x7001);
  CHECK(stateReplyNoCap().status == 2);
  CHECK(stateReplyUnknownKind().msg == "tipo de vigilancia no soportado por este agente");
  CHECK(stateReplyNoField(c).msg == "el campo * no está declarado en Lcom/x/Y; (¿lo declara una superclase?)");
  CHECK(stateReplyNoWatch().status == 3);
  CHECK(stateReplyJvmti(99).msg == "error de JVMTI (99)");
  CHECK(stateReplyFull().status == 5);
}

TEST_CASE("estado: tramas REPLY_STATUS y HOOK_DEF de una vigilancia") {
  std::vector<uint8_t> f;
  stateReplyFrame(f, 1, stateReplyNoWatch());
  CHECK(f == hex("2e000000 0c 01000000 03 00000000 0000000000000000 18000000 6e6f206578697374652065736120766967696c616e636961"));
  f.clear();
  stateHookDefFrame(f, 0x7000, "La;.x");
  CHECK(f == hex("15000000 07 0070 05000000 7374617465 05000000 4c613b2e78"));
}

TEST_CASE("estado: linea de log de alta, pendiente y baja; texto del metodo") {
  CHECK(stateWatchLogLine(0x7000, "La;.x", "instalada", 2) == "estado: vigilancia 0x7000 La;.x instalada (2 campos)");
  CHECK(stateWatchLogLine(0x7001, "Lb;.y", "pendiente hasta ClassPrepare", 0) ==
        "estado: vigilancia 0x7001 Lb;.y pendiente hasta ClassPrepare (0 campos)");
  CHECK(stateMethodTextFromSig("Lcom/x/Y;", "set") == "com.x.Y.set");
}

TEST_CASE("estado: una vigilancia pendiente tras contarla se reescanea (carrera con ClassPrepare)") {
  CHECK(stateNeedsRescan(0));
  CHECK_FALSE(stateNeedsRescan(1));
}

namespace {
struct Grab {
  std::vector<std::vector<uint8_t>> out;
  StateSink sink() { return [this](const uint8_t* p, size_t n) { out.emplace_back(p, p + n); return true; }; }
};
}  // namespace

TEST_CASE("estado: HOOK de un cambio de campo de instancia = [nuevo, campo, dueño, escritor] + agrupados del agrupador") {
  std::vector<uint8_t> f; WireWriter w(f);
  stateHookHead(w, 1, 2, 0x7000, 1, 5);
  w.valueInt(7);  // lo que writeReturn escribe para un int
  stateHookTail(w, "n", "La;", 0x10, "a.B.m");
  StateCoalescer co; Grab g;
  REQUIRE(co.offer(0x7000, 5, 100, f, g.sink()));
  REQUIRE(g.out.size() == 1);
  CHECK(g.out[0] == hex("41000000 08 0100000000000000 02000000 0070 01 0500000000000000 05 02 07000000"
                        " 08 00 01000000 6e 09 03000000 4c613b 10000000 08 00 05000000 612e422e6d 02 00000000"));
}

TEST_CASE("estado: lectura inicial de un estatico = fase 0, objeto 0, dueño NULL, escritor vacio") {
  std::vector<uint8_t> f; WireWriter w(f);
  stateHookHead(w, 1, 2, 0x7001, 0, 0);
  w.valueInt(3);
  stateHookTail(w, "s", nullptr, 0, "");
  StateCoalescer co; Grab g;
  REQUIRE(co.offer(0x7001, 0, 100, f, g.sink()));
  REQUIRE(g.out.size() == 1);
  CHECK(g.out[0] == hex("31000000 08 0100000000000000 02000000 0170 00 0000000000000000 05 02 03000000"
                        " 08 00 01000000 73 01 08 00 00000000 02 00000000"));
}

TEST_CASE("estado: dos vigilancias del mismo campo = una copia por vigilancia (hookId propio), cada una con su agrupado") {
  std::vector<uint8_t> f; WireWriter w(f);
  stateHookHead(w, 1, 2, 0x7000, 1, 9);
  w.valueInt(1);
  stateHookTail(w, "n", "La;", 3, "a.B.m");
  std::vector<uint8_t> c(f);
  stateHookSetWatch(c, 0x7001);
  StateCoalescer co; Grab g;
  REQUIRE(co.offer(0x7001, 9, 100, c, g.sink()));
  REQUIRE(co.offer(0x7000, 9, 100, f, g.sink()));
  REQUIRE(g.out.size() == 2);
  CHECK(g.out[0][17] == 0x01); CHECK(g.out[0][18] == 0x70);
  CHECK(g.out[1][17] == 0x00); CHECK(g.out[1][18] == 0x70);
  g.out[0][17] = 0x00;
  CHECK(g.out[0] == g.out[1]);
  CHECK(g.out[0][28] == 5);
}

TEST_CASE("estado: la lectura inicial solo con flag 1, alta nueva o reactivada y algo armado") {
  CHECK(stateWantsInitial(STATE_FLAG_INITIAL, true, 1));
  CHECK_FALSE(stateWantsInitial(0, true, 1));
  CHECK_FALSE(stateWantsInitial(STATE_FLAG_INITIAL, false, 1));  // ya existia: no se relee
  CHECK_FALSE(stateWantsInitial(STATE_FLAG_INITIAL, true, 0));   // clase sin cargar: no hay que leer
}

TEST_CASE("estado: el HOOK_DEF se registra una vez por id y nombre (quitar y volver a vigilar no llena el registro)") {
  CHECK(stateDefNeeded(false, "", "La;.f"));         // id nuevo
  CHECK_FALSE(stateDefNeeded(true, "La;.f", "La;.f"));  // reactivada: mismo id, mismo nombre
  CHECK(stateDefNeeded(true, "La;.f", "Lb;.g"));     // id devuelto y reusado por otra vigilancia
}

TEST_CASE("estado: gancho de contenedor = la entrada (fase 0) sale como cambio (fase 1) con escritor y agrupados") {
  std::vector<uint8_t> f; WireWriter w(f);
  w.begin(MSG_HOOK); w.u64(1); w.u32(2); w.u16(0x4000); w.u8(0); w.u64(9); w.u8(2);
  w.valueInt(3);            // arg0: el valor nuevo
  w.valueObject("La;", 1);  // this: el contenedor dueño
  w.end();
  stateContainerFrame(f, "a.B.c");
  StateCoalescer co; Grab g;
  REQUIRE(co.offer(0x4000, 9, 100, f, g.sink()));
  REQUIRE(g.out.size() == 1);
  CHECK(g.out[0] == hex("3a000000 08 0100000000000000 02000000 0040 01 0900000000000000 04 02 03000000"
                        " 09 03000000 4c613b 01000000 08 00 05000000 612e422e63 02 00000000"));
}
TEST_CASE("estado: escritor de un contenedor = primer llamador de otra clase; si no hay, el ultimo leido") {
  auto pick = [](std::vector<bool> v) { return stateWriterIndex(int(v.size()), [&](int i) { return bool(v[i]); }); };
  CHECK(pick({false}) == 0);                // la app llama directo al metodo enganchado
  CHECK(pick({true, false, false}) == 1);   // setValue -> updateState: se salta el marco de StateFlowImpl
  CHECK(pick({true, true, false}) == 2);
  CHECK(pick({true, true, true}) == 2);     // todos de la misma clase: el ultimo leido
  CHECK(pick({}) == -1);                    // sin llamadores
  int asked = 0;
  CHECK(stateWriterIndex(kStateWriterFrames, [&](int i) { asked++; return i < 2; }) == 2);
  CHECK(asked == 3);  // pregunta en orden y solo hasta decidir
}

namespace {
// Objetos de la misma cubeta del agrupador, uno por vigilancia (mismo campo).
std::vector<uint64_t> sameBucket(const std::vector<uint16_t>& watches) {
  std::vector<uint64_t> objs;
  size_t b = stateKeyBucket(watches[0], 1, 0);
  for (uint16_t w : watches) {
    uint64_t o = 1;
    while (stateKeyBucket(w, o, 0) != b) o++;
    objs.push_back(o);
  }
  return objs;
}
}  // namespace

TEST_CASE("coalescer: claves de la misma cubeta no se mezclan; la ranura liberada se reutiliza limpia") {
  std::vector<uint16_t> ws{0x7000, 0x7001, 0x7002};
  std::vector<uint64_t> os = sameBucket(ws);
  StateCoalescer co; Grab g;
  for (size_t k = 0; k < 3; k++)
    for (int i = 1; i <= 52; i++) { auto f = hookWithInt(ws[k], os[k], int32_t(1000 * k + i)); REQUIRE(co.offer(ws[k], os[k], 10 + i, f, g.sink())); }
  REQUIRE(g.out.size() == 150);   // 50 por clave; cada una con 2 escondidas
  co.flushWatch(0x7001, g.sink());  // la del medio de la cadena
  REQUIRE(g.out.size() == 151);
  CHECK(firstInt(g.out[150]) == 1052); CHECK(lastInt(g.out[150]) == 1);
  for (size_t k : {0, 2}) {  // las otras siguen pasadas de tope en su ventana: no salen enseguida
    auto f = hookWithInt(ws[k], os[k], int32_t(1000 * k + 53)); REQUIRE(co.offer(ws[k], os[k], 100, f, g.sink()));
  }
  CHECK(g.out.size() == 151);
  auto f = hookWithInt(0x7001, os[1], 7); REQUIRE(co.offer(0x7001, os[1], 100, f, g.sink()));  // ranura nueva: sale ya
  REQUIRE(g.out.size() == 152);
  CHECK(firstInt(g.out[151]) == 7); CHECK(lastInt(g.out[151]) == 0);
  co.flush(10 + 2 * kStateWindowNs, g.sink());
  REQUIRE(g.out.size() == 154);
  std::vector<int32_t> last{firstInt(g.out[152]), firstInt(g.out[153])};
  std::sort(last.begin(), last.end());
  CHECK(last == std::vector<int32_t>{53, 2053});
  CHECK(lastInt(g.out[152]) == 2); CHECK(lastInt(g.out[153]) == 2);
}

TEST_CASE("coalescer: un sink que rechaza no es tabla llena (el descarte ya lo conto emit: no se suma HotCap)") {
  StateCoalescer co; StateSink no = [](const uint8_t*, size_t) { return false; };
  auto f = hookWithInt(0x7000, 1, 1);
  CHECK(co.offer(0x7000, 1, 10, f, no));
}

TEST_CASE("coalescer: una pendiente que el sink rechaza sigue pendiente y sale despues con su cuenta") {
  StateCoalescer co; Grab g; bool accept = true;
  StateSink sink = [&](const uint8_t* p, size_t n) { if (!accept) return false; g.out.emplace_back(p, p + n); return true; };
  for (int i = 1; i <= 53; i++) { auto f = hookWithInt(0x7000, 1, i); co.offer(0x7000, 1, 100 + i, f, sink); }
  REQUIRE(g.out.size() == 50);
  accept = false;
  co.flush(2 * kStateWindowNs, sink);
  accept = true;
  co.flush(2 * kStateWindowNs + 1, sink);
  REQUIRE(g.out.size() == 51);
  CHECK(firstInt(g.out[50]) == 53); CHECK(lastInt(g.out[50]) == 2);
  CHECK(g.out[50][28] == 2);  // un solo INT agrupados aunque el primer intento fallara
}

TEST_CASE("coalescer: con la pendiente rechazada en una ventana nueva, la escritura nueva no se le adelanta") {
  StateCoalescer co; Grab g; bool accept = true;
  StateSink sink = [&](const uint8_t* p, size_t n) { if (!accept) return false; g.out.emplace_back(p, p + n); return true; };
  for (int i = 1; i <= 52; i++) { auto f = hookWithInt(0x7000, 1, i); co.offer(0x7000, 1, 100 + i, f, sink); }
  accept = false;
  auto f = hookWithInt(0x7000, 1, 53); CHECK(co.offer(0x7000, 1, 2 * kStateWindowNs, f, sink));
  accept = true;
  co.flush(2 * kStateWindowNs + 1, sink);
  REQUIRE(g.out.size() == 51);
  CHECK(firstInt(g.out[50]) == 53); CHECK(lastInt(g.out[50]) == 2);  // 51 y 52 quedan contadas
  int64_t total = 0; for (auto& x : g.out) total += 1 + lastInt(x); CHECK(total == 53);
}

TEST_CASE("coalescer: flushWatch con el sink rechazando deja la pendiente para el proximo flush") {
  StateCoalescer co; Grab g; bool accept = true;
  StateSink sink = [&](const uint8_t* p, size_t n) { if (!accept) return false; g.out.emplace_back(p, p + n); return true; };
  for (int i = 1; i <= 52; i++) { auto f = hookWithInt(0x7000, 1, i); co.offer(0x7000, 1, 100 + i, f, sink); }
  accept = false;
  co.flushWatch(0x7000, sink);
  accept = true;
  co.flush(2 * kStateWindowNs, sink);
  REQUIRE(g.out.size() == 51);
  CHECK(firstInt(g.out[50]) == 52); CHECK(lastInt(g.out[50]) == 1);
}

TEST_CASE("hookFrameAppend*: con n = 255 no agrega (el contador u8 no da la vuelta)") {
  auto f = hookWithInt(0x7000, 1, 1);
  f[28] = 255;
  auto before = f;
  hookFrameAppendInt(f, 7);
  hookFrameAppendString(f, "x");
  CHECK(f == before);
}

TEST_CASE("coalescer: empty() mientras no quede ninguna clave (el emisor vacia aunque se apague todo)") {
  StateCoalescer co; Grab g;
  CHECK(co.empty());
  auto f = hookWithInt(0x7000, 1, 1); co.offer(0x7000, 1, 10, f, g.sink());
  CHECK_FALSE(co.empty());
  co.flush(10 + 2 * kStateWindowNs, g.sink());
  CHECK(co.empty());
  for (int i = 1; i <= 52; i++) { auto x = hookWithInt(0x4000, 2, i); co.offer(0x4000, 2, 100 + i, x, g.sink()); }
  CHECK_FALSE(co.empty());
  co.flushWatch(0x4000, g.sink());
  CHECK(co.empty());
}

namespace {
jlong gTagNow, gTagRace;
int gTagGets, gTagSets;
// Otro hilo etiqueta el objeto justo despues de nuestra primera lectura.
jvmtiError JNICALL fakeGetTag(jvmtiEnv*, jobject, jlong* t) {
  *t = gTagNow;
  if (gTagGets++ == 0 && gTagRace) gTagNow = gTagRace;
  return JVMTI_ERROR_NONE;
}
jvmtiError JNICALL fakeSetTag(jvmtiEnv*, jobject, jlong t) { gTagSets++; gTagNow = t; return JVMTI_ERROR_NONE; }
}  // namespace

TEST_CASE("stateTag: si otro hilo etiqueta el objeto a la vez, se usa su etiqueta y no se pisa") {
  jvmtiInterface_1_ fns{};
  fns.GetTag = fakeGetTag; fns.SetTag = fakeSetTag;
  _jvmtiEnv env{}; env.functions = &fns;
  jobject o = reinterpret_cast<jobject>(uintptr_t(0x10));
  gTagNow = 0; gTagRace = 42; gTagGets = gTagSets = 0;
  CHECK(stateTag(&env, o) == 42);
  CHECK(gTagSets == 0);
  CHECK(gTagNow == 42);
  gTagNow = 0; gTagRace = 0; gTagGets = gTagSets = 0;  // sin carrera: una etiqueta nueva y estable
  jlong t = stateTag(&env, o);
  CHECK(t != 0); CHECK(gTagNow == t); CHECK(gTagSets == 1);
  CHECK(stateTag(&env, o) == t); CHECK(gTagSets == 1);
}

TEST_CASE("lectura inicial: el callback de heap no pasa del tope aunque la VM lo siga llamando tras ABORT") {
  StateInitCtx c;
  jint last = 0;
  for (int i = 0; i < kStateInitialMax + 5; i++) { jlong tag = 100 + i; last = stateInitialCb(0, 0, &tag, 0, &c); }
  CHECK(c.n == kStateInitialMax);
  CHECK(last == JVMTI_VISIT_ABORT);
  CHECK(c.tags[kStateInitialMax - 1] == 100 + kStateInitialMax - 1);
  jlong fresh = 0;
  StateInitCtx d;
  stateInitialCb(0, 0, &fresh, 0, &d);
  CHECK(fresh != 0); CHECK(d.tags[0] == fresh);  // un objeto sin etiqueta recibe una (persistente, como stateTag)
}

TEST_CASE("cfg: las lineas watch de un cfg real llegan a stateWatch; invalidas y rechazadas quedan en el log") {
  LaunchConfig cfg = parseLaunchConfig(
      "hook Lcom/x/Y;|go|()V|demo|x.go||\nwatch Lcom/x/Y;|token|Ljava/lang/String;|\nwatch Lcom/x/Z;|*||\nwatch roto\nframeworks on\n");
  REQUIRE(cfg.watches.size() == 3);
  std::vector<StateCmd> seen;
  std::vector<std::string> log = stateApplyCfgWatches(cfg.watches, [&](const StateCmd& c) {
    seen.push_back(c);
    return c.field == "*" ? stateReplyNoField(c) : stateReplyOk(0x7000, true);
  });
  REQUIRE(seen.size() == 2);
  CHECK(seen[0].type == CMD_STATE_WATCH); CHECK(seen[0].kind == STATE_KIND_FIELD); CHECK(seen[0].known);
  CHECK(seen[0].cls == "Lcom/x/Y;"); CHECK(seen[0].field == "token"); CHECK(seen[0].sig == "Ljava/lang/String;");
  CHECK(seen[0].flags == 0);
  CHECK(seen[1].cls == "Lcom/x/Z;"); CHECK(seen[1].field == "*"); CHECK(seen[1].sig.empty());
  CHECK(log == std::vector<std::string>{
                   "estado: cfg watch Lcom/x/Z;|*||: el campo * no está declarado en Lcom/x/Z; (¿lo declara una superclase?)",
                   "estado: cfg watch roto: linea invalida"});
}
