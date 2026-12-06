#include <algorithm>
#include <cstring>
#include <set>
#include <string>
#include <utility>
#include <vector>

#include "doctest.h"
#include "hooktable.h"
#include "sig.h"
#include "wire.h"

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
    std::string why;
    CHECK_MESSAGE(validateHook(h, why), why);
    std::string whyTable;
    CHECK_MESSAGE(validateHook(t, i, whyTable), whyTable);  // incluye: sin duplicados en TODA la tabla
    CHECK(std::strncmp(h.name, kUnavailablePrefix, std::strlen(kUnavailablePrefix)) != 0);
    CHECK(std::strncmp(h.name, kDisabledPrefix, std::strlen(kDisabledPrefix)) != 0);
    if (h.flags & kHookVirtual) {
      CHECK(seen.insert(std::string("virtual:") + h.name).second);
      continue;
    }
    ParsedSig p;
    CHECK(parseSignature(h.sig, p));  // firma bien formada
    CHECK(seen.insert(std::string(h.cls) + "." + h.method + h.sig).second);  // sin duplicados
  }
}

TEST_CASE("la tabla trae el gancho de prueba sobre Steps.render con RET") {
  size_t n = 0;
  const HookSpec* t = hookTable(&n);
  bool found = false;
  for (size_t i = 0; i < n; i++) {
    if (t[i].flags & kHookVirtual) continue;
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
  for (size_t i = 0; i < n; i++) CHECK(((t[i].flags & kHookVirtual) != 0 || std::strcmp(t[i].method, "println_native") != 0));
  // Los dos ganchos de excepciones son virtuales (sin metodo).
  for (size_t i = 0; i < n; i++)
    if (std::strncmp(t[i].name, "exception.", 10) == 0) CHECK((t[i].flags & kHookVirtual) != 0);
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
  CHECK_FALSE(bad({nullptr, nullptr, nullptr, "exception", "exception.throw", {}, {}, kHookVirtual}));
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

// --- Red (Task 4) ---

namespace {

const HookSpec* findHook(const char* cls, const char* method, const char* sig) {
  size_t n = 0;
  const HookSpec* t = hookTable(&n);
  for (size_t i = 0; i < n; i++)
    if (!(t[i].flags & kHookVirtual) && std::strcmp(t[i].cls, cls) == 0 && std::strcmp(t[i].method, method) == 0 &&
        std::strcmp(t[i].sig, sig) == 0)
      return &t[i];
  return nullptr;
}

bool isRead(const std::string& name) {
  return name == "tls.read" || name == "tcp.read" || name == "udp.recv" || name == "engine.unwrap";
}
bool isWrite(const std::string& name) {
  return name == "tls.write" || name == "tcp.write" || name == "udp.send" || name == "engine.wrap";
}
int bytesSteps(const Extract& ex) {
  int k = 0;
  for (uint8_t i = 0; i < ex.n; i++) {
    StepOp op = ex.steps[i].op;
    // ARG en la red solo se usa sobre byte[] (write(byte[]) del engine socket).
    if (op == StepOp::Arg || op == StepOp::ArgBytes || op == StepOp::RetBytesFromEntry || op == StepOp::BufFromEntry ||
        op == StepOp::Packet)
      k++;
  }
  return k;
}
const Step* idStep(const Extract& ex) {
  for (uint8_t i = 0; i < ex.n; i++)
    if (ex.steps[i].op == StepOp::IdField) return &ex.steps[i];
  return nullptr;
}

}  // namespace

TEST_CASE("red: un solo net.conn virtual y nombres <capa>.<op> conocidos") {
  size_t n = 0;
  const HookSpec* t = hookTable(&n);
  int conns = 0, net = 0;
  for (size_t i = 0; i < n; i++) {
    const HookSpec& h = t[i];
    if (std::strcmp(h.category, "net") != 0) continue;
    net++;
    std::string name = h.name;
    INFO(name << " " << (h.cls ? h.cls : "") << "." << (h.method ? h.method : ""));
    if (h.flags & kHookVirtual) {
      CHECK((name == kNetConnName || name == kNetIvReadName || name == kNetTlsNativeWriteName || name == kNetTlsNativeReadName));
      if (name == kNetConnName) conns++;
      continue;
    }
    REQUIRE((isRead(name) || isWrite(name)));
    // Cada gancho lleva los bytes en UNA sola fase: lecturas en el retorno; escrituras byte[] en la entrada;
    // escrituras ByteBuffer en el retorno (lo realmente consumido: position de entrada -> position de salida).
    CHECK(bytesSteps(h.onEntry) + bytesSteps(h.onReturn) == 1);
    if (isRead(name)) CHECK(bytesSteps(h.onReturn) == 1);
    if (isWrite(name) && bytesSteps(h.onEntry) == 0) CHECK(h.onReturn.has(StepOp::BufFromEntry));
    // objId: identidad de la conexion (THIS_ID o ID_FIELD) y net.conn en el primer disparo.
    bool id = h.onEntry.has(StepOp::ThisId) || h.onEntry.has(StepOp::IdField) || h.onReturn.has(StepOp::ThisId) ||
              h.onReturn.has(StepOp::IdField);
    CHECK(id);
    CHECK((h.flags & kHookConn) != 0);
    bool tlsLayer = name.rfind("tls.", 0) == 0 || name.rfind("engine.", 0) == 0;
    CHECK(((h.flags & kHookTls) != 0) == tlsLayer);
    // SSLEngine y TCP debajo de un stream TLS (ConscryptEngineSocket) se callan: ya salio como tls.* / es cifrado.
    if (name.rfind("engine.", 0) == 0 || name.rfind("tcp.", 0) == 0) CHECK((h.flags & kHookInner) != 0);
    if (name.rfind("udp.", 0) == 0) CHECK((h.flags & kHookInner) == 0);
    if (name.rfind("tls.", 0) == 0) CHECK((h.flags & kHookOuter) != 0);
  }
  CHECK(conns == 1);
  CHECK(net > 10);
}

TEST_CASE("red: los metodos de Android 15 sondeados estan en la tabla (tres variantes de Conscrypt)") {
  for (const char* pkg : {"com/android/org/conscrypt", "org/conscrypt", "com/google/android/gms/org/conscrypt"}) {
    std::string p(pkg);
    INFO(p);
    for (const char* sock : {"ConscryptFileDescriptorSocket", "ConscryptEngineSocket"}) {
      const HookSpec* r = findHook((p + "/" + sock + "$SSLInputStream").c_str(), "read", "([BII)I");
      const HookSpec* w = findHook((p + "/" + sock + "$SSLOutputStream").c_str(), "write", "([BII)V");
      REQUIRE(r);
      REQUIRE(w);
      CHECK(std::string(r->name) == "tls.read");
      CHECK(std::string(w->name) == "tls.write");
      // objId = el socket (this$0), no el stream: lectura y escritura caen en la misma conexion.
      const Step* ri = idStep(r->onReturn);
      const Step* wi = idStep(w->onEntry);
      REQUIRE(ri);
      REQUIRE(wi);
      CHECK(std::string(ri->field) == "this$0");
      CHECK(std::string(wi->field) == "this$0");
      CHECK(std::string(wi->fieldSig) == "L" + p + "/" + sock + ";");
      CHECK(std::string(ri->fieldSig) == "L" + p + "/" + sock + ";");
    }
    const HookSpec* w1 = findHook((p + "/ConscryptEngineSocket$SSLOutputStream").c_str(), "write", "([B)V");
    REQUIRE(w1);
    CHECK(std::string(w1->name) == "tls.write");
    CHECK(w1->onEntry.steps[0].op == StepOp::Arg);
    const HookSpec* wrap = findHook((p + "/ConscryptEngine").c_str(), "writePlaintextData", "(Ljava/nio/ByteBuffer;I)I");
    const HookSpec* unwrap = findHook((p + "/ConscryptEngine").c_str(), "readPlaintextData", "(Ljava/nio/ByteBuffer;)I");
    REQUIRE(wrap);
    REQUIRE(unwrap);
    CHECK(std::string(wrap->name) == "engine.wrap");
    CHECK(std::string(unwrap->name) == "engine.unwrap");
  }
  struct Want { const char* cls; const char* m; const char* sig; const char* name; };
  const Want want[] = {
      {"java/net/SocketInputStream", "socketRead", "(Ljava/io/FileDescriptor;[BIII)I", "tcp.read"},
      {"java/net/SocketOutputStream", "socketWrite", "([BII)V", "tcp.write"},
      {"sun/nio/ch/SocketChannelImpl", "read", "(Ljava/nio/ByteBuffer;)I", "tcp.read"},
      {"sun/nio/ch/SocketChannelImpl", "write", "(Ljava/nio/ByteBuffer;)I", "tcp.write"},
      {"java/net/DatagramSocket", "send", "(Ljava/net/DatagramPacket;)V", "udp.send"},
      {"java/net/DatagramSocket", "receive", "(Ljava/net/DatagramPacket;)V", "udp.recv"},
      {"sun/nio/ch/DatagramChannelImpl", "send", "(Ljava/nio/ByteBuffer;Ljava/net/SocketAddress;)I", "udp.send"},
      {"sun/nio/ch/DatagramChannelImpl", "receive", "(Ljava/nio/ByteBuffer;)Ljava/net/SocketAddress;", "udp.recv"},
      {"sun/nio/ch/DatagramChannelImpl", "read", "(Ljava/nio/ByteBuffer;)I", "udp.recv"},
      {"sun/nio/ch/DatagramChannelImpl", "write", "(Ljava/nio/ByteBuffer;)I", "udp.send"},
  };
  for (const Want& x : want) {
    INFO(x.cls << "." << x.m << x.sig);
    const HookSpec* h = findHook(x.cls, x.m, x.sig);
    REQUIRE(h);
    CHECK(std::string(h->name) == x.name);
  }
  // El destino de un DatagramSocket.send sale del paquete; el de DatagramChannel.send, del SocketAddress.
  CHECK(findHook("java/net/DatagramSocket", "send", "(Ljava/net/DatagramPacket;)V")->peerArg == 0);
  CHECK(findHook("sun/nio/ch/DatagramChannelImpl", "send", "(Ljava/nio/ByteBuffer;Ljava/net/SocketAddress;)I")->peerArg == 1);
}

TEST_CASE("validateHook: pasos de red") {
  std::string why;
  auto bad = [&](HookSpec h) { return !validateHook(h, why); };
  const char* c = "sun/nio/ch/SocketChannelImpl";
  CHECK_FALSE(bad({c, "read", "(Ljava/nio/ByteBuffer;)I", "net", "tcp.read", {}, {BUF_FROM_ENTRY(0), THIS_ID()}}));
  CHECK(bad({c, "read", "(Ljava/nio/ByteBuffer;)I", "net", "tcp.read", {BUF_FROM_ENTRY(0)}, {}}));  // en la entrada
  CHECK(bad({c, "read", "([B)I", "net", "tcp.read", {}, {BUF_FROM_ENTRY(0)}}));                     // no es ByteBuffer
  CHECK(bad({c, "read", "(Ljava/nio/ByteBuffer;)I", "net", "tcp.read", {}, {BUF_FROM_ENTRY(1)}}));  // fuera de rango
  const char* d = "java/net/DatagramSocket";
  CHECK_FALSE(bad({d, "send", "(Ljava/net/DatagramPacket;)V", "net", "udp.send", {PACKET(0), THIS_ID()}, {}, kHookConn, 0}));
  CHECK_FALSE(bad({d, "receive", "(Ljava/net/DatagramPacket;)V", "net", "udp.recv", {}, {PACKET(0), THIS_ID()}}));
  CHECK(bad({d, "send", "(Ljava/lang/Object;)V", "net", "udp.send", {PACKET(0)}, {}}));         // no es DatagramPacket
  CHECK(bad({d, "send", "(Ljava/net/DatagramPacket;)V", "net", "udp.send", {PACKET(0)}, {}, kHookConn, 1}));  // peerArg
  CHECK(bad({d, "send", "(I)V", "net", "udp.send", {}, {}, kHookConn, 0}));                    // peerArg no es objeto
  // ID_FIELD: solo uno, no junto a THIS_ID, con nombre y firma de objeto.
  const char* s = "com/android/org/conscrypt/ConscryptFileDescriptorSocket$SSLOutputStream";
  const char* sockSig = "Lcom/android/org/conscrypt/ConscryptFileDescriptorSocket;";
  CHECK_FALSE(bad({s, "write", "([BII)V", "net", "tls.write", {ARG_BYTES(0, 1, 2), ID_FIELD("this$0", sockSig)}, {}}));
  CHECK(bad({s, "write", "([BII)V", "net", "tls.write", {ID_FIELD("this$0", sockSig), THIS_ID()}, {}}));
  CHECK(bad({s, "write", "([BII)V", "net", "tls.write", {ID_FIELD("this$0", "I")}, {}}));
  CHECK(bad({s, "write", "([BII)V", "net", "tls.write", {ID_FIELD("", sockSig)}, {}}));
  // El objId se fija en la entrada: si las dos fases lo piden, tiene que ser la misma identidad.
  CHECK(bad({s, "write", "([BII)V", "net", "tls.write", {ID_FIELD("this$0", sockSig)}, {THIS_ID()}}));
  CHECK(bad({s, "write", "([BII)V", "net", "tls.write", {ID_FIELD("this$0", sockSig)}, {ID_FIELD("socket", sockSig)}}));
  CHECK_FALSE(bad({s, "write", "([BII)V", "net", "tls.write", {ID_FIELD("this$0", sockSig)}, {ID_FIELD("this$0", sockSig)}}));
  CHECK_FALSE(bad({s, "write", "([BII)V", "net", "tls.write", {THIS_ID()}, {THIS_ID()}}));
  // Un solo paso "desde la entrada" por retorno (hay un unico estado guardado por frame).
  CHECK(bad({"java/io/InputStream", "read", "([BII)I", "net", "tls.read", {},
             {RET_BYTES_FROM_ENTRY(0, 1), RET_BYTES_FROM_ENTRY(0, 1)}}));
  // Virtual: sin clase/metodo, con categoria y nombre.
  CHECK_FALSE(bad({nullptr, nullptr, nullptr, "net", "net.conn", {}, {}, kHookVirtual}));
  CHECK(bad({nullptr, nullptr, nullptr, "net", "", {}, {}, kHookVirtual}));
  CHECK(bad({nullptr, nullptr, nullptr, "net", "net.conn", {THIS_ID()}, {}, kHookVirtual}));
}

TEST_CASE("shrinkLastBytes: recorta el BYTES final en vez de descartar la trama") {
  // Trama HOOK con un BYTES de 1000 bytes (totalLen 5000, sin truncar) al final.
  std::vector<uint8_t> f;
  WireWriter w(f);
  w.begin(MSG_HOOK); w.u64(1); w.u32(2); w.u16(3); w.u8(0); w.u64(4); w.u8(1);
  size_t at = f.size();
  std::vector<uint8_t> data(1000, 0x41);
  w.u8(13); w.u8(0); w.u32(5000); w.u32(1000);
  f.insert(f.end(), data.begin(), data.end());
  w.end();
  const size_t full = f.size();
  std::vector<uint8_t> g = f;
  CHECK_FALSE(shrinkLastBytes(g, at, full, 16));      // ya cabe
  CHECK_FALSE(shrinkLastBytes(g, at, at + 10 + 8, 16));  // ni con el piso
  CHECK(g == f);
  REQUIRE(shrinkLastBytes(g, at, full - 400, 16));
  CHECK(g.size() == full - 400);
  CHECK(g[at] == 13);
  CHECK(g[at + 1] == 1);                                                   // truncated
  CHECK((g[at + 2] | g[at + 3] << 8 | g[at + 4] << 16 | g[at + 5] << 24) == 5000);  // totalLen original
  CHECK((g[at + 6] | g[at + 7] << 8 | g[at + 8] << 16 | g[at + 9] << 24) == 600);   // n
  CHECK(static_cast<size_t>(g[0] | g[1] << 8 | g[2] << 16 | g[3] << 24) + 4 == g.size());  // largo de la trama
  std::vector<uint8_t> h = f;
  CHECK_FALSE(shrinkLastBytes(h, at - 1, full - 400, 16));  // no es un BYTES
  h.push_back(0);
  CHECK_FALSE(shrinkLastBytes(h, at, full - 400, 16));      // el BYTES no es el ultimo valor / largo roto
}

TEST_CASE("formatIPv4 / formatIPv6 como InetAddress.getHostAddress") {
  CHECK(formatIPv4(0x7f000001) == "127.0.0.1");
  CHECK(formatIPv4(static_cast<int32_t>(0xC0A80A01u)) == "192.168.10.1");
  CHECK(formatIPv4(0) == "0.0.0.0");
  uint8_t lo[16] = {};
  lo[15] = 1;
  CHECK(formatIPv6(lo) == "0:0:0:0:0:0:0:1");
  uint8_t g[16] = {0x20, 0x01, 0x0d, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0x0a, 0xbc, 0xff, 0xff};
  CHECK(formatIPv6(g) == "2001:db8:0:0:0:0:abc:ffff");
}

TEST_CASE("ConnSeenSet: el primer disparo por objId es nuevo; se vacia al llenarse") {
  static ConnSeenSet s;  // grande: fuera de la pila
  s.clear();
  CHECK_FALSE(s.contains(0x1234));
  CHECK(s.insert(0x1234));
  CHECK(s.contains(0x1234));
  CHECK_FALSE(s.insert(0x1234));
  CHECK(s.insert(0x1235));
  CHECK_FALSE(s.insert(0));  // sin identidad: nunca se anuncia
  CHECK(s.size() == 2);
  for (uint64_t i = 1; i <= ConnSeenSet::kConnSeenMax + 10; i++) s.insert(0x100000 + i * 8192);  // colisionan en el hash
  CHECK(s.size() <= ConnSeenSet::kConnSeenMax);
  // Tras vaciarse, un id ya visto vuelve a ser nuevo (se re-anuncia, nunca se pierde).
  s.clear();
  CHECK(s.size() == 0);
  CHECK(s.insert(0x1234));
}

TEST_CASE("ganchos de prueba: solo en la fixture; la tabla los marca con la categoria de prueba") {
  CHECK(insp::testHooksFor("com.lordmacu.fixture"));
  CHECK_FALSE(insp::testHooksFor("com.arkiv.player.light"));
  CHECK_FALSE(insp::testHooksFor("com.lordmacu.fixture:remote"));
  CHECK_FALSE(insp::testHooksFor(""));
  size_t n = 0;
  const insp::HookSpec* t = insp::hookTable(&n);
  bool bais = false;
  for (size_t i = 0; i < n; i++)
    if (t[i].cls && std::strcmp(t[i].cls, "java/io/ByteArrayInputStream") == 0) {
      bais = true;
      CHECK(std::strcmp(t[i].category, insp::kTestCategory) == 0);  // nunca armado en apps reales
    }
  CHECK(bais);
}

TEST_CASE("toda clase de la tabla es del boot classpath o de una lista explicita de clases de app (nada pendiente para siempre)") {
  size_t n = 0;
  const insp::HookSpec* t = insp::hookTable(&n);
  for (size_t i = 0; i < n; i++) {
    if (t[i].flags & insp::kHookVirtual) continue;
    bool app = false;
    for (const char* p : insp::kAppClassPrefixes) app = app || std::strncmp(t[i].cls, p, std::strlen(p)) == 0;
    INFO(t[i].cls);
    CHECK((insp::isBootClass(t[i].cls) || app));
    CHECK_FALSE((insp::isBootClass(t[i].cls) && app));
  }
}

TEST_CASE("la tabla trae los ganchos de pantalla e interfaz") {
  size_t n = 0;
  const insp::HookSpec* t = insp::hookTable(&n);
  auto find = [&](const char* name) -> long {
    for (size_t i = 0; i < n; i++)
      if (std::strcmp(t[i].name, name) == 0) return static_cast<long>(i);
    return -1;
  };
  for (const char* want : {"activity.create", "activity.resume", "activity.pause", "activity.destroy", "dialog.show",
                           "dialog.dismiss", "window.add", "window.remove"}) {
    long i = find(want);
    REQUIRE_MESSAGE(i >= 0, want);
    CHECK(std::strcmp(t[i].category, "screen") == 0);
  }
  for (const char* want : {"ui.click", "ui.longclick"}) {
    long i = find(want);
    REQUIRE_MESSAGE(i >= 0, want);
    CHECK(std::strcmp(t[i].category, "ui") == 0);
  }
  // Van al FINAL (no mueven los hookId de la fase 2): las categorias screen/ui forman un sufijo de la tabla, seguido por
  // async (fase 6) y por la seccion de intervencion de la fase 7 (net.iv.read y alpn).
  bool tail = false;
  for (size_t i = 0; i < n; i++) {
    bool iv = std::strcmp(t[i].category, kIvCategory) == 0 || std::strcmp(t[i].name, kNetIvReadName) == 0 ||
              std::strncmp(t[i].name, "tls.native.", 11) == 0;  // TLS nativo: al final del todo
    bool mine = std::strcmp(t[i].category, "screen") == 0 || std::strcmp(t[i].category, "ui") == 0 ||
                std::strcmp(t[i].category, "async") == 0 || iv;
    INFO("gancho " << i << " " << t[i].name);
    if (tail) CHECK(mine);
    tail = tail || mine;
  }
  CHECK(find("prefs.put") == 50);  // hookId de la fase 2 (fijo)
  // ui.click: this, el listener (2 saltos) y el id de la vista.
  const insp::HookSpec& c = t[find("ui.click")];
  CHECK(std::strcmp(c.cls, "android/view/View") == 0);
  REQUIRE(c.onEntry.n == 3);
  CHECK(c.onEntry.steps[0].op == insp::StepOp::This);
  CHECK(std::strcmp(c.onEntry.steps[1].field, "mListenerInfo.mOnClickListener") == 0);
  CHECK(std::strcmp(c.onEntry.steps[2].field, "mID") == 0);
  // dialog.*: mShowing antes de la llamada (show con true / dismiss con false no hacen nada).
  for (const char* d : {"dialog.show", "dialog.dismiss"}) {
    const insp::HookSpec& h = t[find(d)];
    REQUIRE(h.onEntry.n == 2);
    CHECK(h.onEntry.steps[0].op == insp::StepOp::This);
    CHECK(std::strcmp(h.onEntry.steps[1].field, "mShowing") == 0);
    CHECK(std::strcmp(h.onEntry.steps[1].fieldSig, "Z") == 0);
  }
}

TEST_CASE("validateHook: THIS solo en la entrada") {
  std::string why;
  CHECK(insp::validateHook({"android/app/Dialog", "show", "()V", "screen", "dialog.show", {insp::THIS()}, {}}, why));
  CHECK_FALSE(insp::validateHook({"android/app/Dialog", "show", "()V", "screen", "dialog.show", {}, {insp::THIS()}}, why));
  CHECK(why.find("THIS") != std::string::npos);
}

TEST_CASE("findSameHook: los fijos de prueba solo cuentan en la fixture") {
  size_t n = 0;
  const HookSpec* t = hookTable(&n);
  int bais = -1;
  for (size_t i = 0; i < n; i++)
    if (!(t[i].flags & kHookVirtual) && std::strcmp(t[i].category, kTestCategory) == 0 &&
        std::strcmp(t[i].cls, "java/io/ByteArrayInputStream") == 0)
      bais = static_cast<int>(i);
  REQUIRE(bais >= 0);
  HookSpec h = t[bais];
  h.category = "x";
  CHECK(findSameHook(t, n, n, true, h) == bais);   // fixture: idempotente con el fijo de prueba
  CHECK(findSameHook(t, n, n, false, h) == -1);    // otra app: ranura dinamica propia
  // Una ranura dinamica (detras de las fijas) con la misma linea si cuenta, aunque sea de categoria prueba.
  std::vector<HookSpec> v(t, t + n);
  v.push_back(t[bais]);
  CHECK(findSameHook(v.data(), v.size(), n, false, h) == static_cast<int>(n));
  HookSpec other = h;
  other.method = "noExiste";
  CHECK(findSameHook(t, n, n, true, other) == -1);
}

TEST_CASE("async es el último sufijo de la tabla y todas sus entradas validan") {
  size_t n = 0;
  const insp::HookSpec* t = insp::hookTable(&n);
  auto find = [&](const char* name) -> long {
    for (size_t i = 0; i < n; i++)
      if (std::strcmp(t[i].name, name) == 0) return static_cast<long>(i);
    return -1;
  };
  // hookId de fases anteriores (fijos): no se mueven.
  CHECK(find("prefs.put") == 50);
  long first = find("async.msg.post");
  REQUIRE(first > find("ui.longclick"));
  for (size_t i = 0; i < n; i++) {
    INFO("gancho " << i << " " << t[i].name);
    bool async = std::strcmp(t[i].category, "async") == 0;
    // Tras async solo queda la cola de intervencion (net.iv.read, alpn) y tls.native.*: no son async.
    if (static_cast<long>(i) < first) CHECK_FALSE(async);
    if (!async) {
      if (static_cast<long>(i) > first)
        CHECK((std::strcmp(t[i].category, insp::kIvCategory) == 0 || std::strcmp(t[i].name, insp::kNetIvReadName) == 0 ||
               std::strncmp(t[i].name, "tls.native.", 11) == 0));
      continue;
    }
    std::string why;
    CHECK_MESSAGE(insp::validateHook(t, i, why), why);
  }
  for (const char* want : {"async.msg.post", "async.msg.run", "async.exec.post", "async.exec.run", "async.exec.done",
                           "async.thread.start", "async.thread.begin", "async.thread.end"})
    CHECK_MESSAGE(find(want) >= first, want);
  // El primer valor de cada post/run es el objeto traspasado (AsyncPairer empareja por su hash).
  const insp::HookSpec& post = t[find("async.msg.post")];
  CHECK(std::strcmp(post.cls, "android/os/MessageQueue") == 0);
  REQUIRE(post.onEntry.n == 3);
  CHECK(post.onEntry.steps[0].op == insp::StepOp::Arg);
  CHECK(std::strcmp(post.onEntry.steps[1].field, "callback") == 0);
  CHECK(std::strcmp(post.onEntry.steps[2].field, "target") == 0);
  const insp::HookSpec& run = t[find("async.msg.run")];
  REQUIRE(run.onEntry.n == 1);
  CHECK(run.onEntry.steps[0].op == insp::StepOp::Arg);
  REQUIRE(run.onReturn.n == 1);
  CHECK(run.onReturn.steps[0].op == insp::StepOp::ThisId);  // cierre: objId = Handler, sin valores
  const insp::HookSpec& exr = t[find("async.exec.run")];
  REQUIRE(exr.onEntry.n == 1);
  CHECK(exr.onEntry.steps[0].a == 1);  // beforeExecute(Thread, Runnable): el Runnable
  const insp::HookSpec& st = t[find("async.thread.start")];
  REQUIRE(st.onEntry.n == 2);
  CHECK(st.onEntry.steps[0].op == insp::StepOp::This);
  CHECK(std::strcmp(st.onEntry.steps[1].field, "name") == 0);
}

TEST_CASE("los virtuales async.thread.begin/end no tienen pasos") {
  size_t n = 0;
  const insp::HookSpec* t = insp::hookTable(&n);
  int seen = 0;
  for (size_t i = 0; i < n; i++) {
    if (std::strcmp(t[i].name, "async.thread.begin") != 0 && std::strcmp(t[i].name, "async.thread.end") != 0) continue;
    seen++;
    CHECK((t[i].flags & insp::kHookVirtual) != 0);
    CHECK(t[i].cls == nullptr);
    CHECK(t[i].onEntry.n == 0);
    CHECK(t[i].onReturn.n == 0);
    CHECK(std::strcmp(t[i].category, "async") == 0);
  }
  CHECK(seen == 2);
}

TEST_CASE("intervencion: net.iv.read virtual y alpn de las tres variantes al final de la tabla") {
  size_t n = 0;
  const insp::HookSpec* t = insp::hookTable(&n);
  size_t first = n, alpn = 0;
  for (size_t i = 0; i < n; i++) {
    bool iv = std::strcmp(t[i].category, insp::kIvCategory) == 0;
    if (std::strcmp(t[i].name, insp::kNetIvReadName) == 0) {
      CHECK(std::strcmp(t[i].category, "net") == 0);
      CHECK((t[i].flags & insp::kHookVirtual) != 0);
      first = std::min(first, i);
    }
    if (iv) {
      alpn++;
      first = std::min(first, i);
      CHECK(t[i].onEntry.n == 0);
      CHECK(t[i].onReturn.n == 0);
    }
    if (i > first)
      CHECK((iv || std::strcmp(t[i].name, insp::kNetIvReadName) == 0 || std::strncmp(t[i].name, "tls.native.", 11) == 0));
  }
  CHECK(alpn == 18);   // 3 metodos x 2 sockets x 3 variantes
}

TEST_CASE("state: ganchos con el mismo nombre comparten la clave del agrupador (setValue y compareAndSet de un flow)") {
  HookSpec t[4] = {};
  const char* cats[] = {"net", "state", "state", "state"};
  const char* names[] = {"state.flow", "state.flow", "state.livedata", "state.flow"};
  for (int i = 0; i < 4; i++) { t[i].category = cats[i]; t[i].name = names[i]; }
  CHECK(stateKeySlot(t, 4, 3) == 1);  // el primero state con ese nombre (el net del mismo nombre no cuenta)
  CHECK(stateKeySlot(t, 4, 1) == 1);
  CHECK(stateKeySlot(t, 4, 2) == 2);
}

TEST_CASE("platformConscryptTls: solo el claro de la Conscrypt de plataforma (la que cubre nativetls)") {
  size_t n = 0;
  const HookSpec* t = hookTable(&n);
  int platform = 0;
  for (size_t i = 0; i < n; i++) {
    std::string cls = t[i].cls ? t[i].cls : "";  // los ganchos virtuales (tls.native.*) no tienen clase
    bool plat = cls.rfind("com/android/org/conscrypt/", 0) == 0;
    bool tls = (t[i].flags & kHookTls) != 0;
    CHECK_MESSAGE(platformConscryptTls(t[i]) == (plat && tls), (cls + "." + (t[i].method ? t[i].method : "")));
    if (plat && tls) {
      platform++;
      CHECK((std::strncmp(t[i].name, "tls.", 4) == 0 || std::strncmp(t[i].name, "engine.", 7) == 0));
    }
  }
  CHECK(platform >= 5);  // tls.write/tls.read de los dos sockets + engine.wrap/unwrap
  HookSpec gms{"com/google/android/gms/org/conscrypt/ConscryptEngineSocket$SSLInputStream", "read", "([BII)I", "net", "tls.read"};
  gms.flags = kHookTls;
  CHECK_FALSE(platformConscryptTls(gms));  // BoringSSL estatico: nativetls no la ve
  HookSpec app{"org/conscrypt/ConscryptEngineSocket$SSLInputStream", "read", "([BII)I", "net", "tls.read"};
  app.flags = kHookTls;
  CHECK_FALSE(platformConscryptTls(app));
  HookSpec tcp{"com/android/org/conscrypt/X", "read", "([BII)I", "net", "tcp.read"};
  CHECK_FALSE(platformConscryptTls(tcp));  // sin kHookTls
  HookSpec virt{nullptr, nullptr, nullptr, "net", "tls.native.read"};
  virt.flags = kHookTls;
  CHECK_FALSE(platformConscryptTls(virt));  // sin clase: no revienta
}
