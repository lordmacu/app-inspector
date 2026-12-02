#include <map>
#include <memory>
#include <string>
#include <vector>

#include "doctest.h"
#include "objcopy.h"

using namespace insp;

namespace {

// Grafo falso: objetos por indice (0 = null). Objeto comun: campos segun el layout de su clase (valores int en ints,
// referencias en refs, por indice de campo). String: text. Arreglo de objetos: refs; int[]: ints; byte[]: bytes.
struct FObj {
  std::string sig;
  uint32_t hash = 0;
  std::string text;
  std::vector<int> refs;
  std::vector<int32_t> ints;
  std::vector<uint8_t> bytes;
};

struct Graph {
  std::vector<FObj> objs{FObj{}};
  std::map<std::string, ClassLayout*> layouts;
  std::map<std::string, uint32_t> ids;
  ~Graph() { for (auto& e : layouts) freeLayout(e.second); }
  int add(FObj o) {
    if (!o.hash) o.hash = 0x100 + static_cast<uint32_t>(objs.size());
    objs.push_back(std::move(o));
    return static_cast<int>(objs.size()) - 1;
  }
  int str(const std::string& t) { return add(FObj{"Ljava/lang/String;", 0, t}); }
  // Clase con campos (nombre, tipo); el id del campo = su indice.
  void cls(const std::string& sig, std::vector<std::pair<std::string, std::string>> fs) {
    std::vector<FieldRef> v;
    for (size_t i = 0; i < fs.size(); i++) v.push_back(FieldRef{fs[i].first, fs[i].second, i, 0});
    layouts[sig] = makeLayout(v);
  }
  // Objeto de una clase: valores por campo (int o referencia, segun el tipo del layout).
  int obj(const std::string& sig, std::vector<int> vals) {
    FObj o{sig};
    o.refs = vals;
    for (int v : vals) o.ints.push_back(v);
    return add(o);
  }
};

struct FakeAccess {
  using Ref = int;
  Graph& g;
  uint64_t clock = 0, tick = 0;
  std::unique_ptr<CopyScratch<int>> s{new CopyScratch<int>};
  int dropped = 0;
  std::vector<int> infoOf;  // objetos por los que se llamo info(), en orden

  bool info(Ref r, CopyObj& out) {
    infoOf.push_back(r);
    const std::string& sig = g.objs[r].sig;
    auto it = g.ids.emplace(sig, static_cast<uint32_t>(g.ids.size() + 1)).first;
    out = CopyObj{sig, it->second, copyKindOf(sig)};
    return true;
  }
  uint32_t hash(Ref r) { return g.objs[r].hash; }
  bool same(Ref a, Ref b) { return a == b; }
  uint32_t length(Ref r) {
    const FObj& o = g.objs[r];
    return static_cast<uint32_t>(o.sig == "[I" ? o.ints.size() : o.refs.size());
  }
  const ClassLayout* layout(Ref r, uint32_t) { return g.layouts[g.objs[r].sig]; }
  void writeLeaf(Ref r, std::string_view, WireWriter& w, size_t maxStr) { w.valueString(g.objs[r].text, maxStr); }
  void writeBytes(Ref r, WireWriter& w, size_t maxBytes) { w.valueBytes(g.objs[r].bytes.data(), g.objs[r].bytes.size(), maxBytes); }
  void writeChars(Ref r, WireWriter& w, size_t maxStr) { w.valueString(g.objs[r].text, maxStr); }
  void writePrimField(Ref r, const FieldInfo& f, WireWriter& w) { w.valueInt(g.objs[r].ints[reinterpret_cast<uintptr_t>(f.id)]); }
  Ref readRefField(Ref r, const FieldInfo& f) { return g.objs[r].refs[reinterpret_cast<uintptr_t>(f.id)]; }
  void writePrimElem(Ref r, char, uint32_t i, WireWriter& w) { w.valueInt(g.objs[r].ints[i]); }
  Ref readElem(Ref r, uint32_t i) { return g.objs[r].refs[i]; }
  void drop(Ref r) { if (r) dropped++; }
  uint64_t nowNs() { return clock += tick; }
  bool takeError() { return false; }
  CopyScratch<int>* scratch() { return s.get(); }
};

// Decodificador estricto de una copia (todo tiene que cuadrar; lo usa cada test para "decodifica").
struct Val {
  uint8_t tag = 0;
  int64_t i = 0;
  std::string s, sig;
  bool trunc = false;
  uint32_t total = 0, len = 0;
};
struct DField { std::string name, type; uint16_t child; Val v; };
struct DNode { std::string sig; uint32_t hash, arrayLen; std::vector<DField> fields; };
struct Copy {
  uint8_t flags = 0;
  std::string step;
  uint16_t rootChild = 0;
  Val root;
  std::vector<DNode> nodes;
};

struct Rd {
  const std::vector<uint8_t>& b;
  size_t o = 0;
  bool bad = false;
  bool need(size_t n) { if (o + n > b.size()) bad = true; return !bad; }
  uint8_t u8() { return need(1) ? b[o++] : 0; }
  uint16_t u16() { if (!need(2)) return 0; uint16_t v = static_cast<uint16_t>(b[o] | b[o + 1] << 8); o += 2; return v; }
  uint32_t u32() {
    if (!need(4)) return 0;
    uint32_t v = b[o] | b[o + 1] << 8 | b[o + 2] << 16 | static_cast<uint32_t>(b[o + 3]) << 24;
    o += 4;
    return v;
  }
  std::string str() { uint32_t n = u32(); if (!need(n)) return {}; std::string s(b.begin() + o, b.begin() + o + n); o += n; return s; }
  Val value() {
    Val v;
    v.tag = u8();
    switch (v.tag) {
      case 0: case 1: case 12: break;
      case 2: v.i = static_cast<int32_t>(u32()); break;
      case 8: v.trunc = u8() != 0; v.s = str(); break;
      case 9: v.sig = str(); v.i = u32(); break;
      case 10: v.sig = str(); v.len = u32(); v.i = u32(); break;
      case 13: v.trunc = u8() != 0; v.total = u32(); v.len = u32(); if (need(v.len)) { v.s.assign(b.begin() + o, b.begin() + o + v.len); o += v.len; } break;
      default: bad = true; break;
    }
    return v;
  }
};

Copy decode(const std::vector<uint8_t>& b) {
  Rd r{b};
  Copy c;
  REQUIRE(r.u8() == 1);
  c.flags = r.u8();
  c.step = r.str();
  c.rootChild = r.u16();
  c.root = r.value();
  uint16_t n = r.u16();
  for (uint16_t i = 0; i < n && !r.bad; i++) {
    DNode nd;
    nd.sig = r.str();
    nd.hash = r.u32();
    nd.arrayLen = r.u32();
    uint16_t nf = r.u16();
    for (uint16_t k = 0; k < nf && !r.bad; k++) {
      DField f;
      f.name = r.str();
      f.type = r.str();
      f.child = r.u16();
      f.v = r.value();
      nd.fields.push_back(f);
    }
    c.nodes.push_back(nd);
  }
  REQUIRE_FALSE(r.bad);
  CHECK(r.o == b.size());
  return c;
}

CaptureOpts opts() { return CaptureOpts{}; }

uint8_t run(Graph& g, int root, uint8_t depth, const CaptureOpts& o, std::vector<uint8_t>& out, size_t maxStr = 1024,
            size_t maxBytes = 1024, uint64_t tick = 0) {
  FakeAccess a{g};
  a.tick = tick;
  out.reserve(o.bytes + 4096);
  CopyWriter cw(out, o.bytes);
  return copyGraph(a, root, "arg0", depth, o, maxStr, maxBytes, cw);
}

// Usuario -> Perfil -> String[2], como la fixture.
struct Fixture {
  Graph g;
  int usuario;
  Fixture() {
    g.cls("Lmem/Usuario;", {{"nombre", "Ljava/lang/String;"}, {"perfil", "Lmem/Perfil;"}});
    g.cls("Lmem/Perfil;", {{"rol", "Ljava/lang/String;"}, {"permisos", "[Ljava/lang/String;"}});
    int perms = g.add(FObj{"[Ljava/lang/String;", 0, "", {g.str("lectura"), g.str("escritura")}});
    int perfil = g.obj("Lmem/Perfil;", {g.str("admin"), perms});
    usuario = g.obj("Lmem/Usuario;", {g.str("ana"), perfil});
  }
};

}  // namespace

TEST_CASE("profundidad 2: perfil copiado, permisos sin expandir") {
  Fixture fx;
  std::vector<uint8_t> out;
  CHECK(run(fx.g, fx.usuario, 2, opts(), out) == 0);
  Copy c = decode(out);
  CHECK(c.step == "arg0");
  CHECK(c.rootChild == 0);
  CHECK(c.root.tag == 9);
  CHECK(c.root.sig == "Lmem/Usuario;");
  REQUIRE(c.nodes.size() == 2);
  CHECK(c.nodes[0].sig == "Lmem/Usuario;");
  CHECK(c.nodes[0].arrayLen == kArrayLenNone);
  REQUIRE(c.nodes[0].fields.size() == 2);
  CHECK(c.nodes[0].fields[0].name == "nombre");
  CHECK(c.nodes[0].fields[0].v.s == "ana");
  CHECK(c.nodes[0].fields[0].child == 0xFFFF);
  CHECK(c.nodes[0].fields[1].child == 1);
  CHECK(c.nodes[1].fields[0].v.s == "admin");
  const DField& p = c.nodes[1].fields[1];
  CHECK(p.name == "permisos");
  CHECK(p.v.tag == 10);
  CHECK(p.v.len == 2);
  CHECK(p.child == 0xFFFF);
}

TEST_CASE("profundidad 3: permisos con sus 2 String") {
  Fixture fx;
  std::vector<uint8_t> out;
  CHECK(run(fx.g, fx.usuario, 3, opts(), out) == 0);
  Copy c = decode(out);
  REQUIRE(c.nodes.size() == 3);
  CHECK(c.nodes[1].fields[1].child == 2);
  const DNode& a = c.nodes[2];
  CHECK(a.sig == "[Ljava/lang/String;");
  CHECK(a.arrayLen == 2);
  REQUIRE(a.fields.size() == 2);
  CHECK(a.fields[0].name == "[0]");
  CHECK(a.fields[0].type == "Ljava/lang/String;");
  CHECK(a.fields[0].v.s == "lectura");
  CHECK(a.fields[1].name == "[1]");
  CHECK(a.fields[1].v.s == "escritura");
}

TEST_CASE("ciclo a -> b -> a: el hijo apunta al nodo 0") {
  Graph g;
  g.cls("La;", {{"b", "Lb;"}});
  g.cls("Lb;", {{"a", "La;"}});
  int a = g.obj("La;", {0});
  int b = g.obj("Lb;", {a});
  g.objs[a].refs[0] = b;
  std::vector<uint8_t> out;
  CHECK(run(g, a, 8, opts(), out) == 0);
  Copy c = decode(out);
  REQUIRE(c.nodes.size() == 2);
  CHECK(c.nodes[0].fields[0].child == 1);
  CHECK(c.nodes[1].fields[0].child == 0);
}

TEST_CASE("objeto compartido se copia una vez") {
  Graph g;
  g.cls("Lr;", {{"x", "Ls;"}, {"y", "Ls;"}});
  g.cls("Ls;", {{"v", "I"}});
  int sh = g.obj("Ls;", {42});
  int r = g.obj("Lr;", {sh, sh});
  std::vector<uint8_t> out;
  CHECK(run(g, r, 4, opts(), out) == 0);
  Copy c = decode(out);
  REQUIRE(c.nodes.size() == 2);
  CHECK(c.nodes[0].fields[0].child == 1);
  CHECK(c.nodes[0].fields[1].child == 1);
  CHECK(c.nodes[1].fields[0].v.i == 42);
}

TEST_CASE("tope de nodos: bandera 4 y los hijos sin nodo quedan >= nNodos") {
  Graph g;
  g.cls("Le;", {{"v", "I"}});
  FObj arr{"[Le;"};
  for (int i = 0; i < 10; i++) arr.refs.push_back(g.obj("Le;", {i}));
  int root = g.add(arr);
  CaptureOpts o = opts();
  o.nodes = 4;
  std::vector<uint8_t> out;
  CHECK((run(g, root, 3, o, out) & kCopyNodes) != 0);
  Copy c = decode(out);
  CHECK((c.flags & kCopyNodes) != 0);
  REQUIRE(c.nodes.size() == 4);
  REQUIRE(c.nodes[0].fields.size() == 10);
  for (size_t i = 0; i < 10; i++) {
    uint16_t ch = c.nodes[0].fields[i].child;
    if (i < 3) CHECK(ch == i + 1);
    else CHECK(ch >= c.nodes.size());
  }
}

TEST_CASE("tope de bytes: la copia no pasa del tope y decodifica") {
  Graph g;
  g.cls("Le;", {{"t", "Ljava/lang/String;"}, {"n", "Le;"}});
  int next = 0;
  for (int i = 0; i < 40; i++) next = g.obj("Le;", {g.str("valor-" + std::to_string(i)), next});
  CaptureOpts o = opts();
  o.bytes = 300;
  std::vector<uint8_t> out;
  uint8_t f = run(g, next, 8, o, out);
  CHECK((f & kCopyBytes) != 0);
  CHECK(out.size() <= 300);
  Copy c = decode(out);
  CHECK((c.flags & kCopyBytes) != 0);
  CHECK(!c.nodes.empty());
  CHECK(c.nodes.size() < 8);
}

TEST_CASE("tope de tiempo con reloj falso: bandera 1") {
  Fixture fx;
  CaptureOpts o = opts();
  o.ms = 2;
  std::vector<uint8_t> out;
  uint8_t f = run(fx.g, fx.usuario, 3, o, out, 1024, 1024, 2000000);  // 2 ms por lectura del reloj
  CHECK((f & kCopyTime) != 0);
  Copy c = decode(out);
  CHECK((c.flags & kCopyTime) != 0);
  CHECK(c.nodes.size() < 3);
}

TEST_CASE("campos y elementos recortados: bandera 8") {
  Graph g;
  g.cls("Lc;", {{"a", "I"}, {"b", "I"}, {"c", "I"}, {"d", "I"}, {"e", "[I"}});
  FObj ints{"[I"};
  for (int i = 0; i < 10; i++) ints.ints.push_back(i * 10);
  int arr = g.add(ints);
  int o1 = g.obj("Lc;", {1, 2, 3, 4, arr});
  CaptureOpts o = opts();
  o.fields = 3;
  std::vector<uint8_t> out;
  CHECK((run(g, o1, 2, o, out) & kCopyFields) != 0);
  Copy c = decode(out);
  REQUIRE(c.nodes.size() == 1);
  CHECK(c.nodes[0].fields.size() == 3);

  o = opts();
  o.elems = 4;
  out.clear();
  CHECK((run(g, arr, 1, o, out) & kCopyFields) != 0);
  c = decode(out);
  REQUIRE(c.nodes.size() == 1);
  CHECK(c.nodes[0].arrayLen == 10);
  REQUIRE(c.nodes[0].fields.size() == 4);
  CHECK(c.nodes[0].fields[3].name == "[3]");
  CHECK(c.nodes[0].fields[3].type == "I");
  CHECK(c.nodes[0].fields[3].v.i == 30);
}

TEST_CASE("String y byte[] con el tope de LIMITS") {
  Graph g;
  g.cls("Lk;", {{"s", "Ljava/lang/String;"}, {"b", "[B"}});
  FObj bytes{"[B"};
  bytes.bytes = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10};
  int k = g.obj("Lk;", {g.str("abcdefgh"), g.add(bytes)});
  std::vector<uint8_t> out;
  run(g, k, 2, opts(), out, 4, 3);
  Copy c = decode(out);
  REQUIRE(c.nodes.size() == 1);  // byte[] es un valor, no un nodo
  const Val& s = c.nodes[0].fields[0].v;
  CHECK(s.tag == 8);
  CHECK(s.trunc);
  CHECK(s.s == "abcd");
  const Val& b = c.nodes[0].fields[1].v;
  CHECK(b.tag == 13);
  CHECK(b.trunc);
  CHECK(b.total == 10);
  CHECK(b.len == 3);
  CHECK(c.nodes[0].fields[1].child == 0xFFFF);
}

TEST_CASE("la copia no cambia si el objeto cambia despues") {
  Graph g;
  g.cls("Lmem/Token;", {{"valor", "Ljava/lang/String;"}, {"expira", "I"}});
  int valor = g.str("tk-7f3a");
  int tok = g.obj("Lmem/Token;", {valor, 1000});
  std::vector<uint8_t> out;
  run(g, tok, 3, opts(), out);
  g.objs[valor].text = "tk-usado";  // quien llama lo cambia enseguida
  Copy c = decode(out);
  REQUIRE(c.nodes.size() == 1);
  CHECK(c.nodes[0].fields[0].v.s == "tk-7f3a");
  CHECK(c.nodes[0].fields[1].v.i == 1000);
}

TEST_CASE("raiz null y String: sin nodos") {
  Graph g;
  std::vector<uint8_t> out;
  run(g, 0, 3, opts(), out);
  Copy c = decode(out);
  CHECK(c.root.tag == 1);
  CHECK(c.rootChild == 0xFFFF);
  CHECK(c.nodes.empty());
  out.clear();
  run(g, g.str("hola"), 3, opts(), out);
  c = decode(out);
  CHECK(c.root.s == "hola");
  CHECK(c.nodes.empty());
}

TEST_CASE("tipo declarado final: sin info(); Object/Number con String/Integer: con info(); Integer null: null") {
  Graph g;
  g.cls("Lf;", {{"s", "Ljava/lang/String;"}, {"i", "Ljava/lang/Integer;"}, {"a", "[I"}, {"o", "Ljava/lang/Object;"},
                {"n", "Ljava/lang/Number;"}, {"z", "Ljava/lang/Integer;"}});
  FObj ints{"[I"};
  ints.ints = {4, 5};
  int s = g.str("hola"), i = g.add(FObj{"Ljava/lang/Integer;", 0, "7"}), a = g.add(ints);
  int o = g.str("chau"), n = g.add(FObj{"Ljava/lang/Integer;", 0, "9"});
  int root = g.obj("Lf;", {s, i, a, o, n, 0});
  FakeAccess acc{g};
  std::vector<uint8_t> out;
  out.reserve(1 << 16);
  CopyWriter cw(out, 16384);
  CHECK(copyGraph(acc, root, "arg0", 3, opts(), 1024, 1024, cw) == 0);
  CHECK(acc.infoOf == std::vector<int>{root, o, n});  // la raiz y los dos de tipo no final; nunca s, i ni a
  Copy c = decode(out);
  REQUIRE(c.nodes.size() == 2);
  const auto& f = c.nodes[0].fields;
  REQUIRE(f.size() == 6);
  CHECK(f[0].v.s == "hola");
  CHECK(f[1].v.s == "7");
  CHECK(f[2].v.tag == 10);
  CHECK(f[2].v.sig == "[I");
  CHECK(f[2].child == 1);
  CHECK(f[3].v.s == "chau");
  CHECK(f[4].v.s == "9");
  CHECK(f[5].v.tag == 1);  // Integer null
  CHECK(c.nodes[1].sig == "[I");
  REQUIRE(c.nodes[1].fields.size() == 2);
  CHECK(c.nodes[1].fields[1].v.i == 5);
}

TEST_CASE("tiempo del disparo ya vencido: la raiz se copia igual, el resto no (bandera 1)") {
  Fixture fx;
  FakeAccess a{fx.g};
  a.clock = 100;
  std::vector<uint8_t> out;
  out.reserve(1 << 16);
  CopyWriter cw(out, 16384);
  uint8_t f = copyGraph(a, fx.usuario, "arg0", 3, opts(), 1024, 1024, cw, 50);  // deadline del disparo: antes de empezar
  CHECK((f & kCopyTime) != 0);
  Copy c = decode(out);
  REQUIRE(c.nodes.size() == 1);
  CHECK(c.nodes[0].fields.size() == 2);
  CHECK(c.nodes[0].fields[0].v.s == "ana");
}
