#include <string>

#include "doctest.h"
#include "ivwire.h"

using namespace insp;

namespace {
std::vector<uint8_t> hex(std::string s) {
  std::vector<uint8_t> o;
  std::string h;
  for (char c : s) if (c != ' ') h += c;
  for (size_t i = 0; i + 1 < h.size(); i += 2) o.push_back((uint8_t)std::stoi(h.substr(i, 2), nullptr, 16));
  return o;
}
// Payload (sin len ni tipo) de una trama completa.
bool parseFrame(const std::vector<uint8_t>& f, IvCmd& c) { return parseIvCmd(f[4], f.data() + 5, f.size() - 5, c); }
}  // namespace

TEST_CASE("IV_EVENT dorado") {
  std::vector<uint8_t> o; WireWriter w(o);
  writeIvEvent(w, 1, 2, 3, 4, 5, "ok");
  CHECK(o == hex("1e000000 14 0100000000000000 02000000 03 0400 0500000000000000 02000000 6f6b"));
}

TEST_CASE("IV_RESUMED y cabecera de IV_PARKED") {
  std::vector<uint8_t> o; WireWriter w(o);
  writeIvResumed(w, 9, 1, 2);
  CHECK(o == hex("0e000000 12 09000000 01 0200000000000000"));
  o.clear(); WireWriter w2(o);
  beginIvParked(w2, 1, 2, 0, 3, 4, 5, 6, 0); w2.u16(0); w2.end();
  CHECK(o.size() == 4 + 1 + 4 + 2 + 1 + 8 + 4 + 4 + 8 + 2 + 2);
  CHECK(o[4] == MSG_IV_PARKED);
}

TEST_CASE("IV_RESUME parsea, todos = 0xFFFFFFFF") {
  IvCmd c;
  REQUIRE(parseFrame(hex("0a000000 8e 07000000 ffffffff 00"), c));
  CHECK(c.reqId == 7); CHECK(c.parkId == 0xFFFFFFFFu); CHECK(c.mode == 0);
}

TEST_CASE("IV_RULE_SET dorado parsea") {
  IvCmd c;
  REQUIRE(parseFrame(hex("26000000 91 01000000 0200 03000000 4c613b 01000000 6d 03000000 282949 00 00 01 63000000 00000000 00"), c));
  CHECK(c.reqId == 1); CHECK(c.id == 2); CHECK(c.classSig == "La;"); CHECK(c.method == "m"); CHECK(c.sig == "()I");
  CHECK(c.action == 0); CHECK(c.argIndex == 0); CHECK(c.value.kind == IV_INT); CHECK(c.value.i == 99);
  CHECK(c.cond.empty()); CHECK(c.flags == 0);
}

TEST_CASE("ivalue: cada tipo ida y vuelta") {
  auto rt = [](const IValue& v) {
    std::vector<uint8_t> o; WireWriter w(o); REQUIRE(writeIValue(w, v));
    IValue back; size_t off = 0;
    REQUIRE(readIValue(o.data(), o.size(), off, back));
    CHECK(off == o.size());
    std::vector<uint8_t> o2; WireWriter w2(o2); REQUIRE(writeIValue(w2, back));
    CHECK(o == o2);
    return o;
  };
  IValue s; s.kind = IV_STRING; s.s = "hi";
  CHECK(rt(s) == hex("09 02000000 6869"));
  IValue i; i.kind = IV_INT; i.i = 42;
  CHECK(rt(i) == hex("01 2a000000"));
  IValue h; h.kind = IV_HANDLE; h.handle = 5;
  CHECK(rt(h) == hex("0a 0500000000000000"));
  IValue b; b.kind = IV_BOXED; b.boxSig = "Ljava/lang/Integer;"; b.boxed = std::make_unique<IValue>(); b.boxed->kind = IV_INT; b.boxed->i = 7;
  rt(b);
  for (uint8_t k : {IV_NULL, IV_LONG, IV_FLOAT, IV_DOUBLE, IV_BOOL, IV_CHAR, IV_BYTE, IV_SHORT}) {
    IValue v; v.kind = k; v.i = (k == IV_BOOL ? 1 : -3); v.d = 1.5;
    rt(v);
  }
}

TEST_CASE("boxed anidado en boxed se rechaza") {
  // boxed("A") -> boxed("B") -> int
  auto f = hex("0b 01000000 41 0b 01000000 42 01 07000000");
  IValue v; size_t off = 0;
  CHECK_FALSE(readIValue(f.data(), f.size(), off, v));
  // boxed con String adentro tampoco
  auto g = hex("0b 01000000 41 09 00000000");
  off = 0;
  CHECK_FALSE(readIValue(g.data(), g.size(), off, v));
  // tipo desconocido y corto
  auto h = hex("10"); off = 0;
  CHECK_FALSE(readIValue(h.data(), h.size(), off, v));
  auto k = hex("01 2a"); off = 0;
  CHECK_FALSE(readIValue(k.data(), k.size(), off, v));
}

TEST_CASE("reqId 0 o trama corta se rechazan") {
  IvCmd c;
  CHECK_FALSE(parseFrame(hex("0a000000 8e 00000000 ffffffff 00"), c));
  CHECK_FALSE(parseFrame(hex("09000000 8e 07000000 ffffffff"), c));
  CHECK_FALSE(parseFrame(hex("0b000000 8e 07000000 ffffffff 00 00"), c));  // bytes de mas
  CHECK_FALSE(parseIvCmd(0x8B, nullptr, 0, c));                           // no es de intervencion
}

// Dorados armados a mano desde la tabla de la spec (no con WireWriter).
TEST_CASE("IV_BP_SET, SET_LOCAL, INSPECT, NET_RULE_SET parsean") {
  IvCmd c;
  auto bp = hex("01000000 0200 03000000 4c613b 01000000 6d 03000000 282956 ffffffff 01 88130000 07000000 61726730 3d3d31");
  REQUIRE(parseIvCmd(CMD_IV_BP_SET, bp.data(), bp.size(), c));
  CHECK(c.reqId == 1); CHECK(c.id == 2); CHECK(c.classSig == "La;"); CHECK(c.method == "m"); CHECK(c.sig == "()V");
  CHECK(c.line == -1); CHECK(c.flags == 1); CHECK(c.timeoutMs == 5000); CHECK(c.cond == "arg0==1");
  CHECK_FALSE(c.hasAction);  // sin sufijo (agente viejo): back-compat
  // G3: sufijo de accion. hasAction=0 (sin accion) sigue siendo valido.
  auto bp0 = hex("01000000 0200 03000000 4c613b 01000000 6d 03000000 282956 ffffffff 01 88130000 07000000 61726730 3d3d31 00");
  REQUIRE(parseIvCmd(CMD_IV_BP_SET, bp0.data(), bp0.size(), c)); CHECK_FALSE(c.hasAction);
  // force-return: hasAction=1, tipo=1, value(bool true = 05 01)
  auto bpf = hex("01000000 0200 03000000 4c613b 01000000 6d 03000000 282956 ffffffff 01 88130000 07000000 61726730 3d3d31 01 01 0501");
  REQUIRE(parseIvCmd(CMD_IV_BP_SET, bpf.data(), bpf.size(), c));
  CHECK(c.hasAction); CHECK(c.actionType == 1); CHECK(c.value.kind == IV_BOOL); CHECK(c.value.i == 1);
  // set-local: hasAction=1, tipo=0, depth=0 (0000), slot=3 (0300), value(int 1 = 01 01000000)
  auto bps = hex("01000000 0200 03000000 4c613b 01000000 6d 03000000 282956 ffffffff 01 88130000 07000000 61726730 3d3d31 01 00 0000 0300 01 01000000");
  REQUIRE(parseIvCmd(CMD_IV_BP_SET, bps.data(), bps.size(), c));
  CHECK(c.hasAction); CHECK(c.actionType == 0); CHECK(c.depth == 0); CHECK(c.slot == 3); CHECK(c.value.i == 1);
  // tipo de accion fuera de rango (2) se rechaza
  auto bpbad = hex("01000000 0200 03000000 4c613b 01000000 6d 03000000 282956 ffffffff 01 88130000 00000000 01 02 0501");
  CHECK_FALSE(parseIvCmd(CMD_IV_BP_SET, bpbad.data(), bpbad.size(), c));
  auto in = hex("01000000 02000000 0300");
  REQUIRE(parseIvCmd(CMD_IV_INSPECT, in.data(), in.size(), c));
  CHECK(c.parkId == 2); CHECK(c.depth == 3);
  auto sl = hex("01000000 02000000 0300 0400 01 05000000");
  REQUIRE(parseIvCmd(CMD_IV_SET_LOCAL, sl.data(), sl.size(), c));
  CHECK(c.parkId == 2); CHECK(c.depth == 3); CHECK(c.slot == 4); CHECK(c.value.i == 5);
  auto fr = hex("01000000 02000000 01 05000000");  // FORCE_RETURN: reqId, parkId, value int
  REQUIRE(parseIvCmd(CMD_IV_FORCE_RETURN, fr.data(), fr.size(), c));
  CHECK(c.parkId == 2); CHECK(c.value.i == 5);
  auto nr = hex("01000000 0200 03000000 474554 03000000 2a2f63 01 02000000 6162");
  REQUIRE(parseIvCmd(CMD_IV_NET_RULE_SET, nr.data(), nr.size(), c));
  CHECK(c.httpMethod == "GET"); CHECK(c.pattern == "*/c"); CHECK(c.flags == 1); CHECK(c.body == hex("6162"));
}

TEST_CASE("rangos: modo, accion y flags fuera de rango se rechazan") {
  IvCmd c;
  auto r4 = hex("01000000 ffffffff 04"); CHECK(parseIvCmd(CMD_IV_RESUME, r4.data(), r4.size(), c));   // 4 = hold
  auto r5 = hex("01000000 ffffffff 05"); CHECK_FALSE(parseIvCmd(CMD_IV_RESUME, r5.data(), r5.size(), c));
  auto r3 = hex("01000000 ffffffff 03"); CHECK(parseIvCmd(CMD_IV_RESUME, r3.data(), r3.size(), c));
  auto bp = hex("01000000 0200 01000000 61 01000000 6d 03000000 282956 ffffffff 04 00000000 00000000");
  CHECK_FALSE(parseIvCmd(CMD_IV_BP_SET, bp.data(), bp.size(), c));         // flags 4
  auto rule = hex("01000000 0200 01000000 61 01000000 6d 03000000 282949 02 00 01 63000000 00000000 00");
  CHECK_FALSE(parseIvCmd(CMD_IV_RULE_SET, rule.data(), rule.size(), c));   // accion 2
  auto rf = hex("01000000 0200 01000000 61 01000000 6d 03000000 282949 00 00 01 63000000 00000000 02");
  CHECK_FALSE(parseIvCmd(CMD_IV_RULE_SET, rf.data(), rf.size(), c));       // flags 2
  auto nf = hex("01000000 0200 03000000 474554 03000000 2a2f63 02 00000000");
  CHECK_FALSE(parseIvCmd(CMD_IV_NET_RULE_SET, nf.data(), nf.size(), c));   // flags 2
}

TEST_CASE("boxed: la clase tiene que cuadrar con el primitivo; sin interior no se escribe") {
  auto g = hex("0b 13000000 4c6a6176612f6c616e672f496e74656765723b 02 0700000000000000");   // Integer con long
  IValue v; size_t off = 0;
  CHECK_FALSE(readIValue(g.data(), g.size(), off, v));
  auto h = hex("0b 01000000 41 01 07000000"); off = 0;                                       // clase desconocida
  CHECK_FALSE(readIValue(h.data(), h.size(), off, v));
  IValue b; b.kind = IV_BOXED; b.boxSig = "Ljava/lang/Integer;";
  std::vector<uint8_t> o; WireWriter w(o);
  CHECK_FALSE(writeIValue(w, b));
  CHECK(o.empty());
}

TEST_CASE("IV_NET_RULE_SET: patron > 512 bytes y metodo > 16 bytes se rechazan") {
  auto build = [](size_t patLen, size_t methLen) {
    std::vector<uint8_t> o; WireWriter w(o);
    w.u32(1); w.u16(1); w.str(std::string(methLen, 'G')); w.str(std::string(patLen, '*')); w.u8(0); w.u32(0);
    return o;
  };
  IvCmd c;
  auto ok = build(kMaxNetPattern, kMaxHttpMethod);
  CHECK(parseIvCmd(CMD_IV_NET_RULE_SET, ok.data(), ok.size(), c));
  auto p = build(kMaxNetPattern + 1, 3); CHECK_FALSE(parseIvCmd(CMD_IV_NET_RULE_SET, p.data(), p.size(), c));
  auto m = build(3, kMaxHttpMethod + 1); CHECK_FALSE(parseIvCmd(CMD_IV_NET_RULE_SET, m.data(), m.size(), c));
}

TEST_CASE("IV_NET_RULE_SET con 4 MiB se acepta y con 4 MiB + 1 no") {
  auto build = [](size_t bodyLen) {
    std::vector<uint8_t> o; WireWriter w(o);
    w.u32(1); w.u16(1); w.str("GET"); w.str("*/config"); w.u8(0); w.u32((uint32_t)bodyLen);
    o.insert(o.end(), bodyLen, 'x');
    return o;
  };
  IvCmd c;
  auto ok = build(kMaxNetBody);
  REQUIRE(parseIvCmd(CMD_IV_NET_RULE_SET, ok.data(), ok.size(), c));
  CHECK(c.body.size() == kMaxNetBody); CHECK(c.httpMethod == "GET"); CHECK(c.pattern == "*/config");
  auto big = build(kMaxNetBody + 1);
  CHECK_FALSE(parseIvCmd(CMD_IV_NET_RULE_SET, big.data(), big.size(), c));
  CHECK(maxCommandBytes(CMD_IV_NET_RULE_SET) == kMaxNetBody + kMaxIvCommand);
  CHECK(maxCommandBytes(CMD_IV_BP_SET) == kMaxIvCommand);
  // cuerpo declarado mas largo que lo que hay
  auto cut = build(10); cut.resize(cut.size() - 1);
  CHECK_FALSE(parseIvCmd(CMD_IV_NET_RULE_SET, cut.data(), cut.size(), c));
}

TEST_CASE("writeIValue rechaza un kind desconocido sin escribir") {
  IValue v; v.kind = 16;
  std::vector<uint8_t> o; WireWriter w(o);
  CHECK_FALSE(writeIValue(w, v));
  CHECK(o.empty());
}

TEST_CASE("ningun par de constantes de mensaje o comando choca (fases 1-9)") {
  // Mensajes agente->Inspector y comandos Inspector->agente son espacios distintos; dentro de cada uno, sin repetidos.
  std::vector<uint8_t> msgs{MSG_HELLO, MSG_METHOD_DEF, MSG_ENTER, MSG_EXIT, MSG_DROPPED, MSG_THREAD, MSG_HOOK_DEF, MSG_HOOK,
                            MSG_HOOKS_RESULT, MSG_NATIVE_LIBS, MSG_AGENT_CAPS, MSG_REPLY_STATUS, MSG_HEAP_HISTO_RESULT,
                            MSG_HEAP_OBJECT, MSG_HEAP_REFS, MSG_ALLOC_STATS, MSG_IV_PARKED, MSG_IV_RESUMED, MSG_IV_FRAME, MSG_IV_EVENT};
  std::vector<uint8_t> cmds{0x81, 0x82, 0x83, 0x84, 0x85, CMD_HEAP_HISTO, CMD_HEAP_FIND, CMD_OBJ_OPEN, CMD_OBJ_REFERRERS,
                            CMD_ALLOC_START, CMD_ALLOC_STOP, CMD_IV_BP_SET, CMD_IV_BP_CLEAR, CMD_IV_RESUME, CMD_IV_INSPECT,
                            CMD_IV_SET_LOCAL, CMD_IV_RULE_SET, CMD_IV_RULE_CLEAR, CMD_IV_NET_RULE_SET, CMD_IV_NET_RULE_CLEAR,
                            CMD_IV_CLEAR_ALL, CMD_IV_FORCE_RETURN};
  for (auto* v : {&msgs, &cmds}) {
    for (size_t a = 0; a < v->size(); a++)
      for (size_t b = a + 1; b < v->size(); b++) CHECK((*v)[a] != (*v)[b]);
  }
  // Rangos de la fase 7 y huecos reservados a la fase 9 (0x15-0x17 / 0x97-0x98; 0x96 = CMD_IV_FORCE_RETURN).
  CHECK(MSG_IV_PARKED == 0x11); CHECK(MSG_IV_EVENT == 0x14); CHECK(CMD_IV_BP_SET == 0x8C); CHECK(CMD_IV_CLEAR_ALL == 0x95);
  CHECK(CMD_IV_FORCE_RETURN == 0x96);
  CHECK(CAP_INTERVENE == 4); CHECK(CAP_STEP == 8); CHECK(CAP_EARLY_RETURN == 16);
}

TEST_CASE("BP_SET, RULE_SET, SET_LOCAL y NET_RULE_SET cortados en cada byte se rechazan") {
  const char* frames[][2] = {
      {"8c", "01000000 0200 03000000 4c613b 01000000 6d 03000000 282956 ffffffff 01 88130000 07000000 61726730 3d3d31"},
      {"91", "01000000 0200 03000000 4c613b 01000000 6d 03000000 282949 00 00 0b 13000000 4c6a6176612f6c616e672f496e74656765723b 01 07000000 00000000 01"},
      {"90", "01000000 02000000 0300 0400 09 02000000 6869"},
      {"93", "01000000 0200 03000000 474554 03000000 2a2f63 01 02000000 6162"},
      {"96", "01000000 02000000 01 05000000"},  // FORCE_RETURN: reqId=1, parkId=2, value int 5
  };
  for (auto& f : frames) {
    uint8_t type = static_cast<uint8_t>(std::stoi(f[0], nullptr, 16));
    auto p = hex(f[1]);
    IvCmd c;
    REQUIRE_MESSAGE(parseIvCmd(type, p.data(), p.size(), c), f[0]);
    for (size_t n = 0; n < p.size(); n++) CHECK_MESSAGE(!parseIvCmd(type, p.data(), n, c), f[0] << " cortado en " << n);
  }
}

TEST_CASE("los rangos reservados a la fase 9 siguen libres") {
  std::vector<uint8_t> msgs{MSG_HELLO, MSG_METHOD_DEF, MSG_ENTER, MSG_EXIT, MSG_DROPPED, MSG_THREAD, MSG_HOOK_DEF, MSG_HOOK,
                            MSG_HOOKS_RESULT, MSG_NATIVE_LIBS, MSG_AGENT_CAPS, MSG_REPLY_STATUS, MSG_HEAP_HISTO_RESULT,
                            MSG_HEAP_OBJECT, MSG_HEAP_REFS, MSG_ALLOC_STATS, MSG_IV_PARKED, MSG_IV_RESUMED, MSG_IV_FRAME, MSG_IV_EVENT};
  std::vector<uint8_t> cmds{0x81, 0x82, 0x83, 0x84, 0x85, CMD_HEAP_HISTO, CMD_HEAP_FIND, CMD_OBJ_OPEN, CMD_OBJ_REFERRERS,
                            CMD_ALLOC_START, CMD_ALLOC_STOP, CMD_IV_BP_SET, CMD_IV_BP_CLEAR, CMD_IV_RESUME, CMD_IV_INSPECT,
                            CMD_IV_SET_LOCAL, CMD_IV_RULE_SET, CMD_IV_RULE_CLEAR, CMD_IV_NET_RULE_SET, CMD_IV_NET_RULE_CLEAR,
                            CMD_IV_CLEAR_ALL, CMD_IV_FORCE_RETURN};
  for (uint8_t m : msgs) CHECK_MESSAGE((m < 0x15 || m > 0x17), "mensaje en el rango de la fase 9: " << int(m));
  for (uint8_t c : cmds) CHECK_MESSAGE((c < 0x97 || c > 0x98), "comando en el rango de la fase 9: " << int(c));  // 0x96 = FORCE_RETURN (fase 7)
  for (uint8_t t = 0x97; t <= 0x98; t++) CHECK_FALSE(isIvCommand(t));
  CHECK(isIvCommand(CMD_IV_FORCE_RETURN));
  // los bits de AGENT_CAPS de la fase 7 no pisan los de las fases 5 y 9 (32)
  CHECK(((CAP_INTERVENE | CAP_STEP | CAP_EARLY_RETURN) & (CAP_HEAP | CAP_ALLOC | CAP_CAPTURE | CAP_HEAP_TEXT | 32u)) == 0);
}

TEST_CASE("arreglos literales: ida y vuelta, y topes") {
  auto rt = [](const IValue& v) {
    std::vector<uint8_t> o; WireWriter w(o); REQUIRE(writeIValue(w, v));
    IValue back; size_t off = 0;
    REQUIRE(readIValue(o.data(), o.size(), off, back));
    CHECK(off == o.size());
    return std::make_pair(o, back);
  };
  IValue b; b.kind = IV_BYTES; b.bytes = {1, 2, 255};
  auto r = rt(b);
  CHECK(r.first == hex("0c 03000000 0102ff"));
  CHECK(r.second.bytes == b.bytes);
  IValue i; i.kind = IV_INTS; i.nums = {-1, 7};
  CHECK(rt(i).first == hex("0d 02000000 ffffffff 07000000"));
  CHECK(rt(i).second.nums == i.nums);
  IValue l; l.kind = IV_LONGS; l.nums = {1LL << 40};
  CHECK(rt(l).second.nums == l.nums);
  IValue t; t.kind = IV_STRINGS; t.strs = {"a", "", "bc"};
  CHECK(rt(t).second.strs == t.strs);
  IValue e; e.kind = IV_BYTES;  // vacio
  CHECK(rt(e).second.bytes.empty());
  IValue v; size_t off = 0;
  auto big = hex("0c 01001100");  // 1 MiB + 65536 declarados y sin cuerpo
  CHECK_FALSE(readIValue(big.data(), big.size(), off, v));
  auto cut = hex("0d 02000000 01000000"); off = 0;  // dice 2 ints y trae 1
  CHECK_FALSE(readIValue(cut.data(), cut.size(), off, v));
  auto cs = hex("0f 01000000 05000000 6162"); off = 0;  // texto de 5 bytes con 2
  CHECK_FALSE(readIValue(cs.data(), cs.size(), off, v));
}
