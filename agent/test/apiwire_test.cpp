#include <string>

#include "apiwire.h"
#include "statewire.h"
#include "doctest.h"

using namespace insp;

namespace {
std::vector<uint8_t> hex(std::string s) {
  std::vector<uint8_t> o;
  std::string h;
  for (char c : s) if (c != ' ') h += c;
  for (size_t i = 0; i + 1 < h.size(); i += 2) o.push_back((uint8_t)std::stoi(h.substr(i, 2), nullptr, 16));
  return o;
}
bool parseFrame(const std::vector<uint8_t>& f, ApiCmd& c) { return parseApiCmd(f[4], f.data() + 5, f.size() - 5, c); }
const char* kCall = "32000000 97 03000000 02 03000000 4c613b 01000000 73 05000000 2849492949 0000000000000000 00000000 02 01 02000000 01 03000000";
const char* kMeth = "0d000000 98 02000000 03000000 4c613b 01";

// Todo prefijo propio del payload se rechaza (sin leer de mas ni crashear).
void cutEveryByte(const std::vector<uint8_t>& f) {
  for (size_t n = 0; n < f.size() - 5; n++) {
    ApiCmd c;
    CHECK_FALSE(parseApiCmd(f[4], f.data() + 5, n, c));
  }
}
}  // namespace

TEST_CASE("CALL dorado parsea") {
  ApiCmd c;
  REQUIRE(parseFrame(hex(kCall), c));
  CHECK(c.type == CMD_CALL); CHECK(c.reqId == 3); CHECK(c.flags == 2); CHECK(c.classSig == "La;"); CHECK(c.method == "s");
  CHECK(c.sig == "(II)I"); CHECK(c.handle == 0); CHECK(c.timeoutMs == 0);
  REQUIRE(c.args.size() == 2);
  CHECK(c.args[0].kind == IV_INT); CHECK(c.args[0].i == 2); CHECK(c.args[1].kind == IV_INT); CHECK(c.args[1].i == 3);
}

TEST_CASE("CLASS_METHODS parsea") {
  ApiCmd c;
  REQUIRE(parseFrame(hex(kMeth), c));
  CHECK(c.type == CMD_CLASS_METHODS); CHECK(c.reqId == 2); CHECK(c.classSig == "La;"); CHECK(c.flags == 1);
}

TEST_CASE("CALL_RESULT dorado") {
  std::vector<uint8_t> o; WireWriter w(o);
  writeCallResultHead(w, 3, 0, 1, 0); w.valueInt(5); w.str(""); w.str(""); w.end();
  CHECK(o == hex("23000000 16 03000000 00 0100000000000000 0000000000000000 02 05000000 00000000 00000000"));
}

TEST_CASE("METHODS dorado") {
  std::vector<uint8_t> o; WireWriter w(o);
  CHECK(writeMethods(w, 2, 0, {{"La;", "s", "(II)I", 9}}) == 1);
  CHECK(o == hex("21000000 17 02000000 00 0100 03000000 4c613b 01000000 73 05000000 2849492949 09000000"));
}

TEST_CASE("METHODS deja fuera lo que no cabe") {
  std::vector<uint8_t> o; WireWriter w(o);
  std::vector<MethodOut> m(10, MethodOut{"La;", "s", "()V", 1});
  size_t n = writeMethods(w, 1, 0, m, 16 + 3 * (16 + 3 + 1 + 3));
  CHECK(n == 3);
  CHECK(o.size() <= 16 + 3 * 23);
}

TEST_CASE("METHODS al tope real de la cola: cabe en 64 KiB y avisa truncado") {
  std::vector<MethodOut> m(5000, MethodOut{"Lcom/example/Clase;", "metodo", "(ILjava/lang/String;)V", 1});
  std::vector<uint8_t> o; WireWriter w(o);
  size_t n = writeMethods(w, 1, 0, m);
  CHECK(n < m.size());
  CHECK(o.size() <= kApiReplyMaxBytes);
  CHECK(o[9] == 5);   // status: truncado
  std::vector<uint8_t> o2; WireWriter w2(o2);
  CHECK(writeMethods(w2, 1, 0, {m[0]}) == 1);
  CHECK(o2[9] == 0);
}

TEST_CASE("cortada en cada byte: trama con boxed y varios argumentos") {
  // CALL reqId 1, flags 0, "La;" "m" "()V", handle 7, timeout 5, 4 args: null, int 9, String "hi", Boxed Integer(3).
  auto f = hex("00000000 97 01000000 00 03000000 4c613b 01000000 6d 03000000 282956 0700000000000000 05000000 04 "
               "00 01 09000000 09 02000000 6869 0b 13000000 4c6a6176612f6c616e672f496e74656765723b 01 03000000");
  ApiCmd c;
  REQUIRE(parseApiCmd(f[4], f.data() + 5, f.size() - 5, c));
  CHECK(c.args.size() == 4);
  CHECK(c.args[3].kind == IV_BOXED);
  cutEveryByte(f);
}

TEST_CASE("cortada en cada byte se rechaza") {
  cutEveryByte(hex(kCall));
  cutEveryByte(hex(kMeth));
}

TEST_CASE("0x96 (GET reservado) se rechaza") {
  ApiCmd c;
  auto f = hex("0c000000 96 01000000 03000000 4c613b");
  CHECK_FALSE(parseApiCmd(0x96, f.data() + 5, f.size() - 5, c));
}

TEST_CASE("reqId 0 se rechaza") {
  ApiCmd c;
  auto f = hex(kCall); f[5] = 0;
  CHECK_FALSE(parseFrame(f, c));
  auto g = hex(kMeth); g[5] = 0;
  CHECK_FALSE(parseFrame(g, c));
}

TEST_CASE("sobrantes, banderas, timeout y UTF-8 invalidos se rechazan") {
  ApiCmd c;
  auto f = hex(kCall); f.push_back(0);
  CHECK_FALSE(parseFrame(f, c));                                   // byte de mas
  f = hex(kCall); f[9] = 0x20;
  CHECK_FALSE(parseFrame(f, c));                                   // flag desconocida
  f = hex(kCall); f[9] = 8;
  CHECK(parseFrame(f, c));                                         // API_PIN (fijar el resultado)
  f = hex(kCall); f[5 + 4 + 1 + 4 + 3 + 4 + 1 + 4 + 5 + 8 + 2] = 0xff;
  CHECK_FALSE(parseFrame(f, c));                                   // timeout 0x00FF0000 > 60000
  f = hex(kCall); f[5 + 4 + 1 + 4] = 0xff;
  CHECK_FALSE(parseFrame(f, c));                                   // classSig no UTF-8
  f = hex(kCall); f[5 + 4 + 1 + 4] = 0;
  CHECK_FALSE(parseFrame(f, c));                                   // NUL en un nombre
  f = hex(kMeth); f[f.size() - 1] = 2;
  CHECK_FALSE(parseFrame(f, c));                                   // inherited fuera de rango
  f = hex(kMeth); f[9] = 0xff; f[10] = 0xff; f[11] = 0xff; f[12] = 0x7f;
  CHECK_FALSE(parseFrame(f, c));                                   // largo de cadena gigante: sin reservar
}

TEST_CASE("mas de 32 argumentos o un ivalue invalido se rechazan") {
  auto mk = [](size_t n, uint8_t kind) {
    std::vector<uint8_t> p{3, 0, 0, 0, 0, 1, 0, 0, 0, 'a', 1, 0, 0, 0, 'm', 3, 0, 0, 0, '(', ')', 'V',
                           0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (uint8_t)n};
    for (size_t i = 0; i < n; i++) p.push_back(kind);   // IV_NULL = 1 byte
    return p;
  };
  ApiCmd c;
  auto ok = mk(32, 0); CHECK(parseApiCmd(CMD_CALL, ok.data(), ok.size(), c)); CHECK(c.args.size() == 32);
  auto many = mk(33, 0); CHECK_FALSE(parseApiCmd(CMD_CALL, many.data(), many.size(), c));
  auto bad = mk(1, 99); CHECK_FALSE(parseApiCmd(CMD_CALL, bad.data(), bad.size(), c));
}

TEST_CASE("UTF-8 estricto") {
  CHECK(validUtf8("a\xc3\xa9\xf0\x9f\x98\x80", true));
  CHECK_FALSE(validUtf8("\xc0\x80", false));        // sobrelargo
  CHECK_FALSE(validUtf8("\xed\xa0\x80", false));    // sustituto
  CHECK_FALSE(validUtf8("\xf4\x90\x80\x80", false));  // > U+10FFFF
  CHECK_FALSE(validUtf8("\xe2\x82", false));        // cortado
  CHECK(validUtf8(std::string("a\0b", 3), false)); CHECK_FALSE(validUtf8(std::string("a\0b", 3), true));
}

TEST_CASE("ningun par de constantes choca (fases 1-9)") {
  std::vector<uint8_t> msgs{MSG_HELLO, MSG_METHOD_DEF, MSG_ENTER, MSG_EXIT, MSG_DROPPED, MSG_THREAD, MSG_HOOK_DEF, MSG_HOOK,
                            MSG_HOOKS_RESULT, MSG_NATIVE_LIBS, MSG_AGENT_CAPS, MSG_REPLY_STATUS, MSG_HEAP_HISTO_RESULT,
                            MSG_HEAP_OBJECT, MSG_HEAP_REFS, MSG_ALLOC_STATS, MSG_IV_PARKED, MSG_IV_RESUMED, MSG_IV_FRAME,
                            MSG_IV_EVENT, MSG_CALL_RESULT, MSG_METHODS};
  std::vector<uint8_t> cmds{0x81, 0x82, 0x83, 0x84, 0x85, CMD_HEAP_HISTO, CMD_HEAP_FIND, CMD_OBJ_OPEN, CMD_OBJ_REFERRERS,
                            CMD_ALLOC_START, CMD_ALLOC_STOP, CMD_IV_BP_SET, CMD_IV_BP_CLEAR, CMD_IV_RESUME, CMD_IV_INSPECT,
                            CMD_IV_SET_LOCAL, CMD_IV_RULE_SET, CMD_IV_RULE_CLEAR, CMD_IV_NET_RULE_SET, CMD_IV_NET_RULE_CLEAR,
                            CMD_IV_CLEAR_ALL, CMD_CALL, CMD_CLASS_METHODS, CMD_MODULES, CMD_NATIVE_READ, CMD_NATIVE_FIND,
                            CMD_NATIVE_HOOK_SET, CMD_NATIVE_HOOK_CLEAR, CMD_NATIVE_HOOK_LIST, CMD_STATE_WATCH, CMD_STATE_UNWATCH,
                            CMD_STATE_FRAMEWORKS};
  for (auto* v : {&msgs, &cmds})
    for (size_t a = 0; a < v->size(); a++)
      for (size_t b = a + 1; b < v->size(); b++) CHECK((*v)[a] != (*v)[b]);
  for (uint8_t t : msgs) CHECK(t != 0x15);   // reservados sin uso
  for (uint8_t t : cmds) CHECK(t != 0x96);
  uint32_t caps[] = {CAP_HEAP, CAP_ALLOC, CAP_INTERVENE, CAP_STEP, CAP_EARLY_RETURN, CAP_CALL, CAP_CAPTURE, CAP_HEAP_TEXT, CAP_STATE, CAP_STATE_CMDS,
                     CAP_STATE_FW};
  uint32_t seen = 0;
  for (uint32_t c : caps) { CHECK((seen & c) == 0); seen |= c; }
  CHECK(CMD_CALL == 0x97); CHECK(CMD_CLASS_METHODS == 0x98); CHECK(MSG_CALL_RESULT == 0x16); CHECK(MSG_METHODS == 0x17);
  CHECK(CMD_STATE_WATCH == 0x9F); CHECK(CMD_STATE_UNWATCH == 0xA0); CHECK(CAP_STATE == 256); CHECK(CAP_STATE_CMDS == 512);
  CHECK(CMD_STATE_FRAMEWORKS == 0xA1); CHECK(CAP_STATE_FW == 1024);
  CHECK(CAP_CALL == 32); CHECK(ST_AMBIGUOUS == 10); CHECK(ST_EXCEPTION == 11); CHECK(ST_TIMEOUT == 12);
}

TEST_CASE("CALL con arreglos literales, cortada en cada byte; texto invalido en String[] se rechaza") {
  // CALL reqId 1, "La;" "m" "([B[Ljava/lang/String;)V", handle 0, timeout 0, 2 args: byte[]{1,2}, String[]{"hi"}.
  auto f = hex("00000000 97 01000000 02 03000000 4c613b 01000000 6d 03000000 282956 0000000000000000 00000000 02 "
               "0c 02000000 0102 0f 01000000 02000000 6869");
  ApiCmd c;
  REQUIRE(parseApiCmd(f[4], f.data() + 5, f.size() - 5, c));
  CHECK(c.args[0].kind == IV_BYTES);
  CHECK(c.args[0].bytes.size() == 2);
  CHECK(c.args[1].strs[0] == "hi");
  cutEveryByte(f);
  auto bad = hex("00000000 97 01000000 02 03000000 4c613b 01000000 6d 03000000 282956 0000000000000000 00000000 01 "
                 "0f 01000000 01000000 ff");
  CHECK_FALSE(parseApiCmd(bad[4], bad.data() + 5, bad.size() - 5, c));
}

TEST_CASE("CALL con API_OBSERVE: acepta 16 y 16|1|8, rechaza 32") {
  auto withFlags = [](uint8_t fl) { auto f = hex(kCall); f[9] = fl; return f; };  // 4 largo + tipo + reqId(4) -> flags
  ApiCmd c;
  REQUIRE(parseFrame(withFlags(16), c)); CHECK(c.flags == API_OBSERVE);
  REQUIRE(parseFrame(withFlags(16 | 1 | 8), c)); CHECK(c.flags == 25);
  CHECK_FALSE(parseFrame(withFlags(32), c));
}
