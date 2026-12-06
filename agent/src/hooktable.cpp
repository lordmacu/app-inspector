#include "hooktable.h"

#include <iterator>
#include <string_view>
#include <utility>
#include <vector>

#include "sig.h"

namespace insp {

std::atomic<bool> gNativeDirty{false};
std::atomic<void (*)()> gOnLibLoaded{nullptr};
void libLoadedReturn() {
  if (auto f = gOnLibLoaded.load(std::memory_order_acquire)) f();
}

namespace {

// --- Red (spec 8a; metodos sondeados en Android 15 / API 35: docs/notes/2026-12-01-ganchos-red-android15.md) ---
// Convencion (alineada con app/.../net/HookToNetChunk.kt): categoria "net", nombre "<capa>.<op>"; objId = identidad
// de la conexion (socket SSL, SocketImpl, canal o engine); cada gancho lleva sus BYTES en UNA sola fase: lecturas en
// el retorno; escrituras byte[] en la entrada; escrituras ByteBuffer en el retorno (lo realmente consumido).
constexpr uint8_t kTlsFlags = kHookConn | kHookTls | kHookOuter;
constexpr uint8_t kEngineFlags = kHookConn | kHookTls | kHookInner;
// TCP: debajo de un stream TLS (socket crudo de ConscryptEngineSocket) los bytes son el cifrado de lo que ya salio como
// tls.*: no se emiten (mitad de volumen; foco de revision 1). Sin TLS de Conscrypt encima, se emiten normal.
constexpr uint8_t kTcpFlags = kHookConn | kHookInner;

// Conscrypt: plataforma (com/android/org/conscrypt), GMS (com/google/android/gms/org/conscrypt) y empaquetada en la
// app (org/conscrypt). Mismos nombres en las tres; las de la app/GMS se arman al cargarse (ClassPrepare).
// SSLEngine: los metodos privados por donde pasa TODO el texto en claro de wrap/unwrap (un solo ByteBuffer).
#define INSP_CONSCRYPT(P)                                                                                            \
  {P "/ConscryptFileDescriptorSocket$SSLOutputStream", "write", "([BII)V", "net", "tls.write",                     \
   {ARG_BYTES(0, 1, 2), ID_FIELD("this$0", "L" P "/ConscryptFileDescriptorSocket;")}, {}, kTlsFlags},              \
  {P "/ConscryptFileDescriptorSocket$SSLInputStream", "read", "([BII)I", "net", "tls.read", {},                      \
   {RET_BYTES_FROM_ENTRY(0, 1), ID_FIELD("this$0", "L" P "/ConscryptFileDescriptorSocket;")}, kTlsFlags},          \
  {P "/ConscryptEngineSocket$SSLOutputStream", "write", "([BII)V", "net", "tls.write",                             \
   {ARG_BYTES(0, 1, 2), ID_FIELD("this$0", "L" P "/ConscryptEngineSocket;")}, {}, kTlsFlags},                      \
  /* write(byte[]) del engine socket NO pasa por write([BII]) (va directo a writeInternal); read(byte[]) si. */      \
  {P "/ConscryptEngineSocket$SSLOutputStream", "write", "([B)V", "net", "tls.write",                               \
   {ARG(0), ID_FIELD("this$0", "L" P "/ConscryptEngineSocket;")}, {}, kTlsFlags},                                  \
  {P "/ConscryptEngineSocket$SSLInputStream", "read", "([BII)I", "net", "tls.read", {},                              \
   {RET_BYTES_FROM_ENTRY(0, 1), ID_FIELD("this$0", "L" P "/ConscryptEngineSocket;")}, kTlsFlags},                  \
  {P "/ConscryptEngine", "writePlaintextData", "(Ljava/nio/ByteBuffer;I)I", "net", "engine.wrap", {},               \
   {BUF_FROM_ENTRY(0), THIS_ID()}, kEngineFlags},                                                                    \
  {P "/ConscryptEngine", "readPlaintextData", "(Ljava/nio/ByteBuffer;)I", "net", "engine.unwrap", {},               \
   {BUF_FROM_ENTRY(0), THIS_ID()}, kEngineFlags}

// La tabla de ganchos: una sola, para todas las versiones (un metodo que no existe en esta version se anuncia como
// "(no disponible) ..." y no falla).
const HookSpec kHooks[] = {
    // Gancho de prueba sobre la fixture: el retorno de Steps.render es "HOLA!!!".
    {"com/lordmacu/fixture/flow/Steps", "render", "(Lcom/lordmacu/fixture/flow/Token;)Ljava/lang/String;", "prueba",
     "Steps.render", {}, {RET()}},
    // Gancho de prueba de framework (clase del boot classpath, armada en VMInit): la fixture (flow/ByteProbe) lee
    // "hola mundo" con valores conocidos. Ejercita la entrada, ARG, FIELD, THIS_ID, RET, RET_BYTES_FROM_ENTRY,
    // ARG_BYTES guardado en la entrada y el emparejamiento por profundidad (una llamada sale por excepcion).
    {"java/io/ByteArrayInputStream", "read", "([BII)I", "prueba", "ByteArrayInputStream.read",
     {THIS_ID(), ARG(2), FIELD(-1, "pos", "I")},
     {THIS_ID(), RET(), RET_BYTES_FROM_ENTRY(0, 1), ARG_BYTES(0, 1, 2)}},
    // Gancho de prueba a un metodo que no existe (en una clase ya cargada en VMInit): HOOK_DEF "(no disponible) ...".
    {"java/lang/String", "metodoQueNoExiste", "()V", "prueba", "String.metodoQueNoExiste", {}, {}},

    // Red. net.conn: virtual (lo emite el motor en el primer disparo por objId de un gancho kHookConn).
    {nullptr, nullptr, nullptr, "net", kNetConnName, {}, {}, kHookVirtual},
    INSP_CONSCRYPT("com/android/org/conscrypt"),
    INSP_CONSCRYPT("org/conscrypt"),
    INSP_CONSCRYPT("com/google/android/gms/org/conscrypt"),
    // java.net.Socket (PlainSocketImpl): los metodos privados que envuelven al nativo (todas las lecturas/escrituras
    // pasan por ellos). objId = el SocketImpl del stream (compartido por entrada y salida).
    {"java/net/SocketInputStream", "socketRead", "(Ljava/io/FileDescriptor;[BIII)I", "net", "tcp.read", {},
     {RET_BYTES_FROM_ENTRY(1, 2), ID_FIELD("impl", "Ljava/net/AbstractPlainSocketImpl;")}, kTcpFlags},
    {"java/net/SocketOutputStream", "socketWrite", "([BII)V", "net", "tcp.write",
     {ARG_BYTES(0, 1, 2), ID_FIELD("impl", "Ljava/net/AbstractPlainSocketImpl;")}, {}, kTcpFlags},
    // NIO (SocketChannel; tambien los streams de socket().getInputStream() de un canal pasan por aqui).
    {"sun/nio/ch/SocketChannelImpl", "read", "(Ljava/nio/ByteBuffer;)I", "net", "tcp.read", {},
     {BUF_FROM_ENTRY(0), THIS_ID()}, kTcpFlags},
    {"sun/nio/ch/SocketChannelImpl", "write", "(Ljava/nio/ByteBuffer;)I", "net", "tcp.write", {},
     {BUF_FROM_ENTRY(0), THIS_ID()}, kTcpFlags},
    // UDP.
    {"java/net/DatagramSocket", "send", "(Ljava/net/DatagramPacket;)V", "net", "udp.send", {PACKET(0), THIS_ID()}, {},
     kHookConn, 0},
    {"java/net/DatagramSocket", "receive", "(Ljava/net/DatagramPacket;)V", "net", "udp.recv", {},
     {PACKET(0), THIS_ID()}, kHookConn},
    {"sun/nio/ch/DatagramChannelImpl", "send", "(Ljava/nio/ByteBuffer;Ljava/net/SocketAddress;)I", "net", "udp.send",
     {}, {BUF_FROM_ENTRY(0), THIS_ID()}, kHookConn, 1},
    {"sun/nio/ch/DatagramChannelImpl", "receive", "(Ljava/nio/ByteBuffer;)Ljava/net/SocketAddress;", "net", "udp.recv",
     {}, {BUF_FROM_ENTRY(0), THIS_ID()}, kHookConn},
    {"sun/nio/ch/DatagramChannelImpl", "read", "(Ljava/nio/ByteBuffer;)I", "net", "udp.recv", {},
     {BUF_FROM_ENTRY(0), THIS_ID()}, kHookConn},
    {"sun/nio/ch/DatagramChannelImpl", "write", "(Ljava/nio/ByteBuffer;)I", "net", "udp.send", {},
     {BUF_FROM_ENTRY(0), THIS_ID()}, kHookConn},
};

#undef INSP_CONSCRYPT

#include "eventhooks.inc"
#include "screenhooks.inc"
#include "asynchooks.inc"

// --- Intervencion (fase 7, Task 5), al FINAL: no mueve los hookId de antes. ---
// net.iv.read: virtual; lo emite ivnet.cpp por cada trozo de una respuesta falsa servida (mismo objId que la conexion).
// alpn (categoria "iv", solo armados con `allow intervene`): entrada de los metodos con los que la app pone ALPN en un
// socket Conscrypt; ivnet quita "h2" si una regla de red puede coincidir con el host. Sin pasos: no emiten HOOK.
#define INSP_ALPN(P, S)                                                                                                {P S, "setSSLParameters", "(Ljavax/net/ssl/SSLParameters;)V", kIvCategory, "alpn", {}, {}},                         {P S, "setApplicationProtocols", "([Ljava/lang/String;)V", kIvCategory, "alpn", {}, {}},                             {P S, "setAlpnProtocols", "([B)V", kIvCategory, "alpn", {}, {}}
#define INSP_ALPN2(P) INSP_ALPN(P, "/ConscryptFileDescriptorSocket"), INSP_ALPN(P, "/ConscryptEngineSocket")
const HookSpec kIvHooks[] = {
    {nullptr, nullptr, nullptr, "net", kNetIvReadName, {}, {}, kHookVirtual},
    INSP_ALPN2("com/android/org/conscrypt"),
    INSP_ALPN2("org/conscrypt"),
    INSP_ALPN2("com/google/android/gms/org/conscrypt"),
    // TLS nativo: al FINAL del todo (no mueve ids). El PC los lee como capa "tls": op write = saliente, read = entrante.
    {nullptr, nullptr, nullptr, "net", kNetTlsNativeWriteName, {}, {}, kHookVirtual},
    {nullptr, nullptr, nullptr, "net", kNetTlsNativeReadName, {}, {}, kHookVirtual},
};
#undef INSP_ALPN2
#undef INSP_ALPN

// Descriptor de un tipo de campo bien formado (una sola entrada).
bool isFieldDesc(std::string_view d) {
  std::vector<std::string> p;
  std::string r;
  return splitSignature(("(" + std::string(d) + ")V").c_str(), p, r) && p.size() == 1;
}

bool isObjectDesc(const std::string& d) { return !d.empty() && (d[0] == 'L' || d[0] == '['); }
bool isIntLike(const std::string& d) { return d == "I" || d == "S" || d == "B" || d == "C"; }

bool checkSteps(const HookSpec& h, const Extract& ex, bool isReturn, const std::vector<std::string>& params,
                const std::string& ret, std::string& why) {
  if (ex.overflow) { why = "mas de kMaxSteps pasos"; return false; }
  auto param = [&](int i) -> const std::string* {
    return i >= 0 && static_cast<size_t>(i) < params.size() ? &params[static_cast<size_t>(i)] : nullptr;
  };
  int thisIds = 0, fromEntries = 0;
  for (uint8_t k = 0; k < ex.n; k++) {
    const Step& s = ex.steps[k];
    switch (s.op) {
      case StepOp::End: why = "paso vacio"; return false;
      case StepOp::Arg:
        if (!param(s.a)) { why = "ARG fuera de rango"; return false; }
        break;
      case StepOp::ArgBytes: {
        const std::string *arr = param(s.a), *off = param(s.b), *len = param(s.c);
        if (!arr || *arr != "[B") { why = "ARG_BYTES: el arreglo no es byte[]"; return false; }
        if (!off || !isIntLike(*off) || !len || !isIntLike(*len)) { why = "ARG_BYTES: offset/largo no son int"; return false; }
        break;
      }
      case StepOp::Ret:
        if (!isReturn) { why = "RET en onEntry"; return false; }
        break;
      case StepOp::RetBytesFromEntry: {
        if (!isReturn) { why = "RET_BYTES_FROM_ENTRY en onEntry"; return false; }
        if (ret != "I") { why = "RET_BYTES_FROM_ENTRY: el metodo no devuelve int"; return false; }
        const std::string *arr = param(s.a), *off = param(s.b);
        if (!arr || *arr != "[B") { why = "RET_BYTES_FROM_ENTRY: el arreglo no es byte[]"; return false; }
        if (s.b >= 0 && (!off || !isIntLike(*off))) { why = "RET_BYTES_FROM_ENTRY: el offset no es int"; return false; }  // b < 0: offset 0
        break;
      }
      case StepOp::Field: {
        if (s.a == -1) {
          // this: el metodo no puede ser estatico, pero eso solo se sabe al resolverlo (si lo es, UNREADABLE).
        } else {
          const std::string* p = param(s.a);
          if (!p || !isObjectDesc(*p)) { why = "FIELD: el argumento no es un objeto"; return false; }
        }
        if (!s.field || !*s.field) { why = "FIELD sin nombre de campo"; return false; }
        if (!s.fieldSig || !isFieldDesc(s.fieldSig)) { why = "FIELD con firma de campo mal formada"; return false; }
        break;
      }
      case StepOp::This:
        if (isReturn) { why = "THIS en onReturn (solo en la entrada)"; return false; }
        break;
      case StepOp::Copy: {
        if (std::string_view(h.category) != kCaptureCategory) { why = "COPY solo en la categoria capture"; return false; }
        if (s.b < 1 || s.b > 8) { why = "COPY: profundidad 1..8"; return false; }
        CopyFrom from = static_cast<CopyFrom>(s.a);
        if (from == CopyFrom::Ret ? !isReturn : isReturn) { why = "COPY: this/arg/args solo en la entrada y ret solo en el retorno"; return false; }
        if (from == CopyFrom::Arg && std::string_view(h.sig) != kAnySig && !param(s.c)) { why = "COPY: arg fuera de rango"; return false; }
        if (from != CopyFrom::This && from != CopyFrom::Arg && from != CopyFrom::Args && from != CopyFrom::Ret) { why = "COPY: origen invalido"; return false; }
        break;
      }
      case StepOp::ThisId:
        if (++thisIds > 1) { why = "THIS_ID repetido"; return false; }
        break;
      case StepOp::ConstInt: case StepOp::ConstNull: break;
      case StepOp::EntryArgText: {
        if (!isReturn) { why = "ENTRY_ARG_TEXT en onEntry"; return false; }
        const std::string* p = param(s.a);
        if (!p || *p != "[Ljava/lang/Object;") { why = "ENTRY_ARG_TEXT: no es Object[]"; return false; }
        break;
      }
      case StepOp::ElapsedUs:
        if (!isReturn) { why = "ELAPSED_US en onEntry"; return false; }
        break;
      case StepOp::Outcome:
        if (!isReturn) { why = "OUTCOME en onEntry"; return false; }
        break;
      case StepOp::BufferBytes: {
        const std::string* p = param(s.a);
        if (isReturn) { why = "BUFFER_BYTES solo en onEntry"; return false; }
        if (!p || !isObjectDesc(*p)) { why = "BUFFER_BYTES: el argumento no es un objeto"; return false; }
        break;
      }
      case StepOp::IntentExtras: {
        const std::string* p = param(s.a);
        if (isReturn) { why = "INTENT_EXTRAS solo en onEntry"; return false; }
        if (!p || !isObjectDesc(*p)) { why = "INTENT_EXTRAS: el argumento no es un objeto"; return false; }
        break;
      }
      case StepOp::IdField:
        if (++thisIds > 1) { why = "ID_FIELD/THIS_ID repetido"; return false; }
        if (!s.field || !*s.field) { why = "ID_FIELD sin nombre de campo"; return false; }
        if (!s.fieldSig || !isFieldDesc(s.fieldSig) || s.fieldSig[0] != 'L') { why = "ID_FIELD: el campo no es un objeto"; return false; }
        break;
      case StepOp::BufFromEntry: {
        if (!isReturn) { why = "BUF_FROM_ENTRY en onEntry"; return false; }
        const std::string* b = param(s.a);
        if (!b || *b != "Ljava/nio/ByteBuffer;") { why = "BUF_FROM_ENTRY: el argumento no es ByteBuffer"; return false; }
        break;
      }
      case StepOp::Packet: {
        const std::string* b = param(s.a);
        if (!b || *b != "Ljava/net/DatagramPacket;") { why = "PACKET: el argumento no es DatagramPacket"; return false; }
        break;
      }
    }
    bool fromEntry = isReturn && (s.op == StepOp::RetBytesFromEntry || s.op == StepOp::BufFromEntry || s.op == StepOp::Packet);
    if (fromEntry && ++fromEntries > 1) { why = "mas de un paso guardado desde la entrada"; return false; }
  }
  (void)h;
  return true;
}

const Step* idStep(const Extract& ex) {
  for (uint8_t i = 0; i < ex.n; i++)
    if (ex.steps[i].op == StepOp::ThisId || ex.steps[i].op == StepOp::IdField) return &ex.steps[i];
  return nullptr;
}

// El objId se fija una vez (en la entrada): si las dos fases lo piden, tiene que ser el mismo.
bool sameId(const Step* a, const Step* b) {
  if (!a || !b) return true;
  if (a->op != b->op) return false;
  return a->op == StepOp::ThisId || (std::string_view(a->field) == b->field && std::string_view(a->fieldSig) == b->fieldSig);
}

}  // namespace

bool platformConscryptTls(const HookSpec& h) {
  return (h.flags & kHookTls) && h.cls && std::string_view(h.cls).substr(0, 26) == "com/android/org/conscrypt/";  // virtuales: cls nulo
}

const HookSpec* hookTable(size_t* count) {
  // Tabla unica = ganchos de prueba/red (kHooks) + eventos (kEventHooks, eventhooks.inc) + pantalla e interfaz
  // (kScreenHooks, screenhooks.inc) + traspasos entre hilos (kAsyncHooks, asynchooks.inc) + intervencion (kIvHooks),
  // al final: ninguna seccion nueva mueve los hookId de antes; hookId = indice aqui.
  static const std::vector<HookSpec> all = [] {
    std::vector<HookSpec> v(std::begin(kHooks), std::end(kHooks));
    v.insert(v.end(), std::begin(kEventHooks), std::end(kEventHooks));
    v.insert(v.end(), std::begin(kScreenHooks), std::end(kScreenHooks));
    v.insert(v.end(), std::begin(kAsyncHooks), std::end(kAsyncHooks));
    v.insert(v.end(), std::begin(kIvHooks), std::end(kIvHooks));
    return v;
  }();
  if (count) *count = all.size();
  return all.data();
}

bool splitSignature(const char* sig, std::vector<std::string>& params, std::string& ret) {
  params.clear();
  ret.clear();
  if (!sig) return false;
  ParsedSig parsed;
  if (!parseSignature(sig, parsed)) return false;
  std::string_view s(sig);
  size_t i = 1;  // despues de '('
  auto one = [&](std::string& out) -> bool {
    size_t start = i;
    while (i < s.size() && s[i] == '[') i++;
    if (i >= s.size()) return false;
    if (s[i] == 'L') {
      size_t semi = s.find(';', i);
      if (semi == std::string_view::npos) return false;
      i = semi + 1;
    } else {
      i++;
    }
    out.assign(s.substr(start, i - start));
    return true;
  };
  while (i < s.size() && s[i] != ')') {
    std::string p;
    if (!one(p)) return false;
    params.push_back(std::move(p));
  }
  if (i >= s.size()) return false;
  i++;  // ')'
  return one(ret) && i == s.size();
}

bool validateHook(const HookSpec& h, std::string& why) {
  if (h.flags & kHookVirtual) {
    if (!h.category || !*h.category || !h.name || !*h.name) { why = "virtual sin categoria o nombre"; return false; }
    if (h.onEntry.n || h.onReturn.n || h.onEntry.overflow || h.onReturn.overflow) { why = "virtual con pasos"; return false; }
    return true;
  }
  if (!h.cls || !*h.cls || !h.method || !*h.method || !h.sig || !h.category || !*h.category || !h.name || !*h.name) {
    why = "campos vacios";
    return false;
  }
  std::string_view cls(h.cls);
  if (cls.find('.') != std::string_view::npos || cls.find(';') != std::string_view::npos || cls[0] == '[' ||
      cls.front() == '/' || cls.back() == '/') {
    why = "clase no esta en formato interno (java/lang/String)";
    return false;
  }
  std::vector<std::string> params;
  std::string ret;
  bool isCapture = std::string_view(h.category) == kCaptureCategory;
  bool anySig = std::string_view(h.sig) == kAnySig;
  if (anySig && !isCapture) { why = "la firma * solo vale en la categoria capture"; return false; }
  if (isCapture != (h.capture != nullptr)) { why = "capture y sus opciones van juntas"; return false; }
  if (h.capture) {
    const CaptureOpts& o = *h.capture;
    if (o.nodes < 1 || o.nodes > 1024 || o.fields < 1 || o.fields > 512 || o.elems < 1 || o.elems > 256 || o.bytes < 1 ||
        o.bytes > 60000 || o.ms < 1 || o.ms > 20 || o.perSec < 1 || o.perSec > 1000 || o.burst < 1 || o.burst > 1000) {
      why = "opciones de capture fuera de rango";
      return false;
    }
  }
  if (isCapture)
    for (const Extract* ex : {&h.onEntry, &h.onReturn})
      for (uint8_t i = 0; i < ex->n; i++)
        if (ex->steps[i].op != StepOp::Copy) { why = "una linea capture solo lleva pasos de copia"; return false; }
  // Con firma * no hay parametros que validar: argN se resuelve al disparar (la sobrecarga sin ese argumento da UNREADABLE).
  if (!anySig && !splitSignature(h.sig, params, ret)) { why = "firma mal formada"; return false; }
  if (params.size() > 255) { why = "demasiados parametros"; return false; }
  if (!checkSteps(h, h.onEntry, false, params, ret, why) || !checkSteps(h, h.onReturn, true, params, ret, why)) return false;
  if (!sameId(idStep(h.onEntry), idStep(h.onReturn))) { why = "objId distinto en entrada y retorno"; return false; }
  if (h.peerArg >= 0) {
    if (static_cast<size_t>(h.peerArg) >= params.size() || !isObjectDesc(params[static_cast<size_t>(h.peerArg)])) {
      why = "peerArg fuera de rango o no es un objeto";
      return false;
    }
  } else if (h.peerArg != -1) {
    why = "peerArg invalido";
    return false;
  }
  return true;
}

}  // namespace insp

namespace insp {

namespace {
uint32_t le32(const uint8_t* p) { return p[0] | p[1] << 8 | p[2] << 16 | static_cast<uint32_t>(p[3]) << 24; }
void put32(uint8_t* p, uint32_t v) { for (int i = 0; i < 4; i++) p[i] = static_cast<uint8_t>(v >> (8 * i)); }
}  // namespace

bool shrinkLastBytes(std::vector<uint8_t>& f, size_t bytesAt, size_t maxFrame, size_t floor) {
  if (f.size() < 5 || bytesAt < 5 || bytesAt + 10 > f.size() || f[bytesAt] != 13) return false;
  if (static_cast<size_t>(le32(&f[0])) + 4 != f.size()) return false;
  size_t n = le32(&f[bytesAt + 6]);
  if (bytesAt + 10 + n != f.size() || f.size() <= maxFrame) return false;
  size_t excess = f.size() - maxFrame;
  if (excess >= n || n - excess < floor) return false;
  size_t keep = n - excess;
  f[bytesAt + 1] = 1;
  put32(&f[bytesAt + 6], static_cast<uint32_t>(keep));
  f.resize(bytesAt + 10 + keep);
  put32(&f[0], static_cast<uint32_t>(f.size() - 4));
  return true;
}

std::string formatIPv4(int32_t addr) {
  auto u = static_cast<uint32_t>(addr);
  return std::to_string((u >> 24) & 0xff) + "." + std::to_string((u >> 16) & 0xff) + "." +
         std::to_string((u >> 8) & 0xff) + "." + std::to_string(u & 0xff);
}

std::string formatIPv6(const uint8_t* b) {
  static const char kHex[] = "0123456789abcdef";
  std::string out;
  for (int i = 0; i < 8; i++) {
    unsigned v = (static_cast<unsigned>(b[2 * i]) << 8) | b[2 * i + 1];
    if (i) out += ':';
    bool lead = true;
    for (int sh = 12; sh >= 0; sh -= 4) {
      unsigned d = (v >> sh) & 0xf;
      if (d == 0 && lead && sh) continue;
      lead = false;
      out += kHex[d];
    }
  }
  return out;
}

namespace {
size_t seenHash(uint64_t objId) { return static_cast<size_t>((objId * 0x9E3779B97F4A7C15ull) >> 51) % ConnSeenSet::kSlots; }
}  // namespace

bool ConnSeenSet::contains(uint64_t objId) const {
  if (!objId) return false;
  size_t h = seenHash(objId);
  for (size_t k = 0; k < 64; k++) {
    uint64_t cur = slots_[(h + k) % kSlots].load(std::memory_order_acquire);
    if (cur == objId) return true;
    if (cur == 0) return false;
  }
  return false;
}

bool ConnSeenSet::insert(uint64_t objId) {
  if (!objId) return false;
  if (n_.load(std::memory_order_relaxed) >= kConnSeenMax) clear();
  size_t h = seenHash(objId);
  for (size_t k = 0; k < 64; k++) {
    std::atomic<uint64_t>& slot = slots_[(h + k) % kSlots];
    uint64_t cur = slot.load(std::memory_order_acquire);
    if (cur == objId) return false;
    if (cur == 0) {
      if (slot.compare_exchange_strong(cur, objId, std::memory_order_acq_rel)) {
        n_.fetch_add(1, std::memory_order_relaxed);
        return true;
      }
      if (cur == objId) return false;
    }
  }
  // Racimo lleno: se vacia y se cuenta como nuevo (a lo sumo un net.conn repetido).
  clear();
  return true;
}

void ConnSeenSet::clear() {
  for (auto& s : slots_) s.store(0, std::memory_order_relaxed);
  n_.store(0, std::memory_order_release);
}

int findSameHook(const HookSpec* table, size_t n, size_t fixedCount, bool testHooks, const HookSpec& h) {
  for (size_t i = 0; i < n; i++) {
    const HookSpec& o = table[i];
    if ((o.flags & kHookVirtual) || !o.cls || !o.method || !o.sig) continue;
    if (i < fixedCount && !testHooks && std::strcmp(o.category, kTestCategory) == 0) continue;
    if (std::strcmp(o.cls, h.cls) != 0 || std::strcmp(o.method, h.method) != 0 || std::strcmp(o.sig, h.sig) != 0) continue;
    // Captura (fase 5): identidad (clase, metodo, firma, nombre) y nunca la de un gancho comun del mismo metodo.
    if ((o.capture != nullptr) != (h.capture != nullptr)) continue;
    if (h.capture && std::strcmp(o.name, h.name) != 0) continue;
    return static_cast<int>(i);
  }
  return -1;
}

bool validateHook(const HookSpec* table, size_t i, std::string& why) {
  if (!validateHook(table[i], why)) return false;
  const HookSpec& h = table[i];
  if (h.flags & kHookVirtual) return true;  // sin (clase, metodo, firma)
  for (size_t j = 0; j < i; j++) {
    const HookSpec& o = table[j];
    if (o.flags & kHookVirtual) continue;
    if (std::string_view(o.cls) == h.cls && std::string_view(o.method) == h.method && std::string_view(o.sig) == h.sig) {
      why = "duplicado del gancho " + std::to_string(j) + " (" + h.cls + "." + h.method + h.sig + ")";
      return false;
    }
  }
  return true;
}

}  // namespace insp
