#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <map>
#include <string>
#include <thread>
#include <unordered_set>
#include <vector>

#include "doctest.h"
#include "emitter.h"
#include "nativehookspec.h"
#include "server.h"
#include "wire.h"

namespace {

void enter(std::vector<uint8_t>& b, uint64_t key) {
  insp::WireWriter w(b);
  w.begin(3); w.u64(1); w.u32(2); w.u16(0); w.u64(key); w.u8(0); w.end();
}
void exitF(std::vector<uint8_t>& b, uint64_t key) {
  insp::WireWriter w(b);
  w.begin(4); w.u64(1); w.u32(2); w.u16(0); w.u64(key); w.u8(0); w.valueVoid(); w.end();
}
void thread(std::vector<uint8_t>& b) {
  insp::WireWriter w(b);
  w.begin(6); w.u32(2); w.str("main"); w.end();
}

// Tipos de las tramas de b, en orden.
std::vector<int> types(const std::vector<uint8_t>& b) {
  std::vector<int> t;
  for (size_t p = 0; p + 5 <= b.size();) {
    size_t len = b[p] | b[p + 1] << 8 | b[p + 2] << 16 | static_cast<size_t>(b[p + 3]) << 24;
    t.push_back(b[p + 4]);
    p += 4 + len;
  }
  return t;
}

}  // namespace

TEST_CASE("appendWithDefs: METHOD_DEF antes del primer uso de cada key, una vez por conexion") {
  insp::MethodInfo a, b;
  a.cls = "Lcom/x/A;"; a.name = "f"; a.sig = "()V";
  b.cls = "Lcom/x/B;"; b.name = "g"; b.sig = "(I)I";
  std::vector<uint8_t> src;
  thread(src);
  enter(src, insp::methodKey(&a));
  enter(src, insp::methodKey(&b));
  exitF(src, insp::methodKey(&b));
  exitF(src, insp::methodKey(&a));
  std::unordered_set<uint64_t> sent;
  std::vector<uint8_t> out;
  insp::appendWithDefs(out, src, sent);
  CHECK(types(out) == std::vector<int>{6, 2, 3, 2, 3, 4, 4});
  CHECK(sent.size() == 2);
  // La siguiente tanda en la misma conexion no repite los METHOD_DEF.
  out.clear();
  insp::appendWithDefs(out, src, sent);
  CHECK(types(out) == std::vector<int>{6, 3, 3, 4, 4});
  // Una trama cortada al final no se copia.
  std::vector<uint8_t> cut(src.begin(), src.end() - 1);
  out.clear();
  insp::appendWithDefs(out, cut, sent);
  CHECK(types(out) == std::vector<int>{6, 3, 3, 4});
}

TEST_CASE("appendBounded: cota de 32 MiB por tramas completas, el resto se cuenta") {
  CHECK(insp::kBacklogBytes == 32u * 1024 * 1024);
  std::vector<uint8_t> frame;
  {
    insp::WireWriter w(frame);
    w.begin(6); w.u32(1); w.str(std::string(1u << 20, 'x')); w.end();  // ~1 MiB
  }
  std::vector<uint8_t> src;
  for (int i = 0; i < 40; i++) src.insert(src.end(), frame.begin(), frame.end());
  insp::Backlog backlog;
  insp::DropCounts dropped = insp::appendBounded(backlog, src);
  size_t fit = insp::kBacklogBytes / frame.size();
  CHECK(backlog.bytes.size() == fit * frame.size());
  CHECK(backlog.bytes.size() <= insp::kBacklogBytes);
  CHECK(dropped.trace == 40 - fit);
  CHECK(dropped.hooks == 0);
  // Ya lleno: todo lo que llega se descarta y se cuenta.
  CHECK(insp::appendBounded(backlog, frame).trace == 1);
  // Cota explicita pequena.
  insp::Backlog small;
  insp::BacklogBudget budget;
  budget.trace = frame.size() * 2;
  CHECK(insp::appendBounded(small, src, budget).trace == 38);
  CHECK(small.bytes.size() == frame.size() * 2);
}

TEST_CASE("countLostFrames: cuenta eventos no enviados enteros, no HELLO/METHOD_DEF/DROPPED") {
  insp::MethodInfo a;
  a.cls = "LA;"; a.name = "f"; a.sig = "()V";
  std::vector<uint8_t> out;
  {
    insp::WireWriter w(out);
    w.begin(1); w.u16(1); w.u32(7); w.str("p"); w.u8(1); w.end();
  }
  size_t helloEnd = out.size();
  std::vector<uint8_t> src;
  enter(src, insp::methodKey(&a));
  exitF(src, insp::methodKey(&a));
  thread(src);
  std::unordered_set<uint64_t> sent;
  insp::appendWithDefs(out, src, sent);  // HELLO, DEF, ENTER, EXIT, THREAD
  {
    insp::WireWriter w(out);
    w.begin(5); w.u64(3); w.end();
  }
  CHECK(insp::countLostFrames(out, out.size()).total() == 0);
  CHECK(insp::countLostFrames(out, 0).trace == 3);
  CHECK(insp::countLostFrames(out, 0).hooks == 0);
  CHECK(insp::countLostFrames(out, helloEnd).total() == 3);
  CHECK(insp::countLostFrames(out, helloEnd + 1).total() == 3);  // el METHOD_DEF cortado no cuenta; los eventos si
  CHECK(insp::countLostFrames(out, out.size() - 1).total() == 0); // solo el DROPPED quedo a medias
}

namespace {
void hook(std::vector<uint8_t>& b, size_t payload) {
  std::vector<uint8_t> data(payload, 'x');
  insp::WireWriter w(b);
  w.begin(insp::MSG_HOOK); w.u64(1); w.u32(2); w.u16(3); w.u8(0); w.u64(4); w.u8(1);
  w.valueBytes(data.data(), data.size(), data.size()); w.end();
}
}  // namespace

TEST_CASE("v3: HELLO anuncia la version 3") {
  std::vector<uint8_t> out;
  insp::writeHello(out, 7, "p", true);
  CHECK(out == std::vector<uint8_t>{0x0d, 0, 0, 0, 0x01, 0x03, 0x00, 7, 0, 0, 0, 1, 0, 0, 0, 'p', 1});
}

TEST_CASE("v2: DROPPED lleva total, traza y ganchos") {
  std::vector<uint8_t> out;
  insp::DropCounts d;
  d.trace = 3; d.hooks = 2;
  CHECK(d.total() == 5);
  insp::writeDropped(out, d);
  CHECK(out == std::vector<uint8_t>{0x19, 0, 0, 0, 0x05, 5, 0, 0, 0, 0, 0, 0, 0, 3, 0, 0, 0, 0, 0, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0});
}

TEST_CASE("v2: canal de cada trama por su tipo") {
  CHECK(insp::channelOf(insp::MSG_HOOK) == insp::Channel::Hooks);
  CHECK(insp::channelOf(insp::MSG_HOOK_DEF) == insp::Channel::Hooks);
  CHECK(insp::channelOf(insp::MSG_NATIVE_LIBS) == insp::Channel::Hooks);
  CHECK(insp::channelOf(insp::MSG_IV_EVENT) == insp::Channel::Hooks);
  CHECK(insp::channelOf(insp::MSG_IV_PARKED) == insp::Channel::Trace);
  CHECK(insp::channelOf(insp::MSG_ENTER) == insp::Channel::Trace);
  CHECK(insp::channelOf(insp::MSG_THREAD) == insp::Channel::Trace);
}

TEST_CASE("backlog: presupuestos separados; una traza que llena el suyo no deja sin lugar a los ganchos") {
  CHECK(insp::kHookBacklogBytes == 8u * 1024 * 1024);
  std::vector<uint8_t> big;  // ~1 MiB de traza
  {
    insp::WireWriter w(big);
    w.begin(6); w.u32(1); w.str(std::string(1u << 20, 'x')); w.end();
  }
  std::vector<uint8_t> h;
  hook(h, 1000);
  std::vector<uint8_t> src;
  for (int i = 0; i < 40; i++) src.insert(src.end(), big.begin(), big.end());
  for (int i = 0; i < 3; i++) src.insert(src.end(), h.begin(), h.end());
  insp::Backlog b;
  insp::DropCounts d = insp::appendBounded(b, src);
  size_t fit = insp::kBacklogBytes / big.size();
  CHECK(d.trace == 40 - fit);
  CHECK(d.hooks == 0);
  CHECK(b.traceBytes == fit * big.size());
  CHECK(b.hookBytes == 3 * h.size());
  CHECK(b.bytes.size() == b.traceBytes + b.hookBytes);
  // El orden se conserva: las tramas de ganchos quedan al final.
  CHECK(types(b.bytes).back() == insp::MSG_HOOK);

  // Presupuesto de ganchos chico y configurable: solo entran 2.
  insp::BacklogBudget small;
  small.trace = big.size();
  small.hooks = 2 * h.size();
  insp::Backlog s;
  d = insp::appendBounded(s, src, small);
  CHECK(d.trace == 39);
  CHECK(d.hooks == 1);
  CHECK(s.bytes.size() == big.size() + 2 * h.size());
  s.release();
  CHECK(s.bytes.empty());
  CHECK(s.traceBytes == 0);
  CHECK(s.hookBytes == 0);
}

TEST_CASE("countLostFrames: separa por canal y no cuenta HOOK_DEF") {
  std::vector<uint8_t> out;
  insp::writeHello(out, 1, "p", false);
  {
    insp::WireWriter w(out);
    w.begin(insp::MSG_HOOK_DEF); w.u16(3); w.str("net"); w.str("x"); w.end();
  }
  hook(out, 10);
  thread(out);
  hook(out, 10);
  insp::DropCounts d = insp::countLostFrames(out, 0);
  CHECK(d.trace == 1);
  CHECK(d.hooks == 2);
}

TEST_CASE("CMD_LIMITS: 4 bytes (v1) deja maxBytes; 8 bytes (v2) trae los dos; otro largo es invalido") {
  uint32_t s = 0, b = 0;
  bool has = true;
  const uint8_t v1[] = {0x00, 0x01, 0, 0};
  CHECK(insp::parseLimits(v1, 4, s, has, b));
  CHECK(s == 256);
  CHECK(!has);
  const uint8_t v2[] = {0x00, 0x02, 0, 0, 0x00, 0x00, 0x01, 0};
  CHECK(insp::parseLimits(v2, 8, s, has, b));
  CHECK(s == 512);
  CHECK(has);
  CHECK(b == 65536);
  CHECK(!insp::parseLimits(v2, 6, s, has, b));
  CHECK(!insp::parseLimits(v2, 0, s, has, b));
}

TEST_CASE("appendBounded: el backlog crece geometricamente y no pasa de la suma de presupuestos") {
  std::vector<uint8_t> f;
  thread(f);
  insp::Backlog b;
  insp::appendBounded(b, f);
  insp::appendBounded(b, f);
  size_t c2 = b.bytes.capacity();
  insp::appendBounded(b, f);
  size_t c3 = b.bytes.capacity();
  CHECK(c3 >= 2 * c2);  // no exacto: duplica
  const uint8_t* data = b.bytes.data();
  insp::appendBounded(b, f);  // cabe en la capacidad: no realoca
  CHECK(b.bytes.data() == data);
  CHECK(b.bytes.size() == 4 * f.size());
  // Tope: nunca reserva mas que traza + ganchos.
  insp::BacklogBudget small;
  small.trace = 5 * f.size();
  small.hooks = 0;
  insp::Backlog s;
  for (int i = 0; i < 10; i++) insp::appendBounded(s, f, small);
  CHECK(s.bytes.size() == 5 * f.size());
  CHECK(s.bytes.capacity() <= 5 * f.size());
}

TEST_CASE("registro de HOOK_DEF: cada cliente recibe todos; con cliente, solo los nuevos") {
  auto def = [](uint16_t id, const char* name) {
    std::vector<uint8_t> f;
    insp::WireWriter w(f);
    w.begin(insp::MSG_HOOK_DEF); w.u16(id); w.str("net"); w.str(name); w.end();
    return f;
  };
  insp::emitterResetHookDefsForTest();  // el registro es global: no depender de otros tests
  auto d1 = def(1, "a"), d2 = def(2, "b"), d3 = def(3, "c");
  CHECK(insp::emitterRegisterHookDef(d1.data(), d1.size()));
  CHECK(insp::emitterRegisterHookDef(d2.data(), d2.size()));
  // Mal formadas: largo que no cuadra, tipo que no es HOOK_DEF.
  CHECK(!insp::emitterRegisterHookDef(d1.data(), d1.size() - 1));
  std::vector<uint8_t> th;
  thread(th);
  CHECK(!insp::emitterRegisterHookDef(th.data(), th.size()));

  std::vector<uint8_t> out;
  size_t sent = 0;  // cliente nuevo
  insp::appendHookDefs(out, sent);
  std::vector<uint8_t> both(d1);
  both.insert(both.end(), d2.begin(), d2.end());
  CHECK(out == both);
  // Mismo cliente: nada nuevo, nada se repite.
  out.clear();
  insp::appendHookDefs(out, sent);
  CHECK(out.empty());
  // Se registra otro con el cliente conectado: solo llega el nuevo.
  CHECK(insp::emitterRegisterHookDef(d3.data(), d3.size()));
  insp::appendHookDefs(out, sent);
  CHECK(out == d3);
  // Reconexion: recibe los tres, en orden.
  out.clear();
  size_t again = 0;
  insp::appendHookDefs(out, again);
  CHECK(types(out) == std::vector<int>{7, 7, 7});
  CHECK(out.size() == d1.size() + d2.size() + d3.size());
  // Lleno: se rechaza.
  std::vector<uint8_t> big;
  {
    insp::WireWriter w(big);
    w.begin(insp::MSG_HOOK_DEF); w.u16(9); w.str("x"); w.str(std::string(insp::kHookDefRegistryBytes, 'n')); w.end();
  }
  CHECK(!insp::emitterRegisterHookDef(big.data(), big.size()));
  insp::emitterResetHookDefsForTest();
  out.clear();
  size_t fresh = 0;
  insp::appendHookDefs(out, fresh);
  CHECK(out.empty());
}

namespace {
// HOOK con un BYTES de n bytes (valor 'x').
std::vector<uint8_t> bigHook(size_t n) {
  std::vector<uint8_t> f, data(n, 'x');
  insp::WireWriter w(f);
  w.begin(insp::MSG_HOOK); w.u64(1); w.u32(2); w.u16(3); w.u8(0); w.u64(0); w.u8(1);
  w.valueBytes(data.data(), data.size(), data.size());
  w.end();
  return f;
}
}  // namespace

TEST_CASE("tramas fuera del ring: el marcador se expande en su lugar, en orden, y libera el presupuesto") {
  size_t base = insp::indirectBytes();
  std::vector<uint8_t> big = bigHook(40 * 1024), marker, src, out;
  REQUIRE(insp::makeIndirect(big.data(), big.size(), marker));
  CHECK(marker.size() == insp::kIndirectMarkerBytes);
  CHECK(insp::indirectBytes() == base + big.size());
  thread(src);
  src.insert(src.end(), marker.begin(), marker.end());
  enter(src, 7);
  insp::expandIndirect(src, out);
  CHECK(types(out) == std::vector<int>{6, insp::MSG_HOOK, 3});
  std::vector<uint8_t> th;
  thread(th);
  CHECK(std::equal(big.begin(), big.end(), out.begin() + th.size()));  // la trama tal cual, despues del THREAD
  CHECK(insp::indirectBytes() == base);
}

TEST_CASE("tramas fuera del ring: sin marcadores se copia tal cual; en el camino de error se liberan y cuentan") {
  std::vector<uint8_t> src, out;
  enter(src, 1);
  insp::expandIndirect(src, out);
  CHECK(out == src);
  size_t base = insp::indirectBytes();
  std::vector<uint8_t> big = bigHook(20 * 1024), m1, m2, lostSrc;
  REQUIRE(insp::makeIndirect(big.data(), big.size(), m1));
  REQUIRE(insp::makeIndirect(big.data(), big.size(), m2));
  enter(lostSrc, 1);
  lostSrc.insert(lostSrc.end(), m1.begin(), m1.end());
  lostSrc.insert(lostSrc.end(), m2.begin(), m2.end());
  insp::DropCounts lost;
  insp::freeIndirect(lostSrc, lost);
  CHECK(lost.hooks == 2);
  CHECK(lost.trace == 0);
  CHECK(insp::indirectBytes() == base);
  // countLostFrames no cuenta los marcadores (los cuenta freeIndirect): solo el ENTER.
  insp::DropCounts c = insp::countLostFrames(lostSrc, 0);
  CHECK(c.trace == 1);
  CHECK(c.hooks == 0);
}

TEST_CASE("tramas fuera del ring: el presupuesto acota lo pendiente") {
  size_t base = insp::indirectBytes();
  std::vector<uint8_t> big = bigHook(1u << 20);
  std::vector<std::vector<uint8_t>> ms;
  for (;;) {
    std::vector<uint8_t> m;
    if (!insp::makeIndirect(big.data(), big.size(), m)) break;
    ms.push_back(m);
    REQUIRE(ms.size() < 64);
  }
  CHECK(insp::indirectBytes() <= insp::kIndirectBudget);
  CHECK(insp::indirectBytes() + big.size() > insp::kIndirectBudget);
  std::vector<uint8_t> all;
  for (auto& m : ms) all.insert(all.end(), m.begin(), m.end());
  insp::DropCounts lost;
  insp::freeIndirect(all, lost);
  CHECK(lost.hooks == ms.size());
  CHECK(insp::indirectBytes() == base);
}

// --- Canal de respuestas (v3) ---

namespace {
std::vector<uint8_t> reply(uint32_t reqId, size_t len) {  // trama HOOKS_RESULT de `len` bytes en total
  std::vector<uint8_t> f;
  insp::WireWriter w(f);
  w.hooksResult(reqId, 0, std::vector<insp::HookAddResult>((len - 4 - 1 - 7) / 3, insp::HookAddResult{1, 0}));
  return f;
}
}  // namespace

TEST_CASE("sin cliente la respuesta se descarta") {
  auto r = reply(1, 4 + 1 + 7 + 3);
  CHECK(!insp::emitterQueueReply(r.data(), r.size()));
  int sv[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
  insp::emitterAttach(sv[0]);
  CHECK(insp::emitterQueueReply(r.data(), r.size()));
  CHECK(!insp::emitterQueueReply(r.data(), r.size() - 1));  // largo que no cuadra
  CHECK(!insp::emitterQueueReply(nullptr, 0));
  auto big = reply(2, insp::kReplyMaxBytes + 3);  // mas de 64 KiB
  CHECK(!insp::emitterQueueReply(big.data(), big.size()));
  // Al irse el cliente la cola se vacia: el siguiente cliente tiene la cota entera (256 KiB = 4 tramas de 64 KiB).
  insp::emitterDetach(sv[0]);
  CHECK(!insp::emitterQueueReply(r.data(), r.size()));
  insp::emitterAttach(sv[0]);
  auto full = reply(3, insp::kReplyMaxBytes);
  REQUIRE(full.size() <= insp::kReplyMaxBytes);
  REQUIRE(4 * full.size() + r.size() > insp::kReplyQueueBytes);
  for (int i = 0; i < 4; i++) CHECK(insp::emitterQueueReply(full.data(), full.size()));
  CHECK(!insp::emitterQueueReply(r.data(), r.size()));  // llena
  insp::emitterDetach(sv[0]);
  close(sv[0]);
  close(sv[1]);
}

TEST_CASE("respuesta encolada sale tras los HOOK_DEF y antes de los rings") {
  insp::emitterResetHookDefsForTest();
  int sv[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
  insp::emitterAttach(sv[0]);
  std::vector<uint8_t> def;
  {
    insp::WireWriter w(def);
    w.begin(insp::MSG_HOOK_DEF); w.u16(0x4000); w.str("screen"); w.str("x"); w.end();
  }
  REQUIRE(insp::emitterRegisterHookDef(def.data(), def.size()));
  auto r = reply(9, 4 + 1 + 7 + 3);
  REQUIRE(insp::emitterQueueReply(r.data(), r.size()));
  std::vector<uint8_t> th;
  thread(th);
  REQUIRE(insp::emit(th.data(), th.size()));  // al ring de este hilo, despues de encolar la respuesta
  // Emisor real; se detiene y se espera al final (emitterStopForTest), asi no queda drenando para otros tests.
  std::atomic<bool> capture{false};
  std::thread loop(insp::emitterLoop, 1u, std::string("p"), &capture, insp::BacklogBudget{});
  std::vector<uint8_t> in;
  std::vector<int> got;
  auto until = std::chrono::steady_clock::now() + std::chrono::seconds(5);
  while (std::find(got.begin(), got.end(), insp::MSG_THREAD) == got.end() && std::chrono::steady_clock::now() < until) {
    pollfd pf{sv[1], POLLIN, 0};
    if (poll(&pf, 1, 100) <= 0) continue;
    uint8_t buf[4096];
    ssize_t k = read(sv[1], buf, sizeof buf);
    if (k <= 0) break;
    in.insert(in.end(), buf, buf + k);
    got = types(in);
  }
  got.erase(std::remove(got.begin(), got.end(), insp::MSG_DROPPED), got.end());  // otros tests cuentan descartes
  CHECK(got == std::vector<int>{insp::MSG_HELLO, insp::MSG_HOOK_DEF, insp::MSG_HOOKS_RESULT, insp::MSG_THREAD});
  shutdown(sv[0], SHUT_RDWR);
  insp::emitterDetach(sv[0]);
  insp::emitterStopForTest();
  loop.join();
  close(sv[0]);
  close(sv[1]);
  insp::emitterResetHookDefsForTest();
}

// --- Respuestas de memoria (fase 5) ---

namespace {
// Trama de memoria de `total` bytes (u32 len | HEAP_OBJECT | ceros).
std::vector<uint8_t> memFrame(size_t total) {
  std::vector<uint8_t> f(total, 0);
  uint32_t n = static_cast<uint32_t>(total - 4);
  for (int i = 0; i < 4; i++) f[i] = static_cast<uint8_t>(n >> (8 * i));
  f[4] = insp::MSG_HEAP_OBJECT;
  return f;
}
}  // namespace

TEST_CASE("trama de 1 MiB llega entera tras HELLO y AGENT_CAPS") {
  insp::emitterResetHookDefsForTest();
  int sv[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
  insp::emitterAttach(sv[0]);
  insp::emitterSetCaps(insp::CAP_HEAP | insp::CAP_ALLOC);
  auto f = memFrame(insp::kMemReplyMaxBytes);
  CHECK(insp::emitterReply(insp::emitterClientGen(), f.data(), f.size()));
  auto big = memFrame(insp::kMemReplyMaxBytes + 1);
  CHECK(!insp::emitterReply(insp::emitterClientGen(), big.data(), big.size()));  // pasa de 1 MiB
  std::atomic<bool> capture{false};
  std::thread loop(insp::emitterLoop, 1u, std::string("p"), &capture, insp::BacklogBudget{});
  std::vector<uint8_t> in;
  auto until = std::chrono::steady_clock::now() + std::chrono::seconds(10);
  auto complete = [&] {  // la trama HEAP_OBJECT ya llego entera
    for (size_t p = 0; p + 5 <= in.size();) {
      size_t len = in[p] | in[p + 1] << 8 | in[p + 2] << 16 | static_cast<size_t>(in[p + 3]) << 24;
      if (in[p + 4] == insp::MSG_HEAP_OBJECT) return p + 4 + len <= in.size();
      p += 4 + len;
    }
    return false;
  };
  while (!complete() && std::chrono::steady_clock::now() < until) {
    pollfd pf{sv[1], POLLIN, 0};
    if (poll(&pf, 1, 100) <= 0) continue;
    static uint8_t buf[1 << 16];
    ssize_t k = read(sv[1], buf, sizeof buf);
    if (k <= 0) break;
    in.insert(in.end(), buf, buf + k);
  }
  auto t = types(in);
  t.erase(std::remove(t.begin(), t.end(), insp::MSG_DROPPED), t.end());
  CHECK(t == std::vector<int>{insp::MSG_HELLO, insp::MSG_AGENT_CAPS, insp::MSG_HEAP_OBJECT});
  size_t p = 0;
  for (int i = 0; i < 2 && p + 4 <= in.size(); i++) p += 4 + (in[p] | in[p + 1] << 8 | in[p + 2] << 16 | static_cast<size_t>(in[p + 3]) << 24);
  // Tras HELLO y AGENT_CAPS: la trama de 1 MiB entera (DROPPED, si hay, va despues).
  CHECK(in.size() >= p + insp::kMemReplyMaxBytes);
  CHECK(std::equal(f.begin(), f.end(), in.begin() + static_cast<long>(p)));
  shutdown(sv[0], SHUT_RDWR);
  insp::emitterDetach(sv[0]);
  insp::emitterStopForTest();
  loop.join();
  insp::emitterResetCapsForTest();
  close(sv[0]);
  close(sv[1]);
}

TEST_CASE("sin cliente la respuesta se descarta y no bloquea") {
  auto f = memFrame(64);
  uint64_t gen = insp::emitterClientGen();
  CHECK(!insp::emitterReply(gen, f.data(), f.size()));
  CHECK(!insp::emitterReply(gen, nullptr, 0));
  auto bad = f;
  bad[0] = 1;  // largo que no cuadra
  int sv[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
  insp::emitterAttach(sv[0]);
  CHECK(!insp::emitterReply(insp::emitterClientGen(), bad.data(), bad.size()));
  CHECK(insp::emitterReply(insp::emitterClientGen(), f.data(), f.size()));
  insp::emitterDetach(sv[0]);
  CHECK(!insp::emitterReply(insp::emitterClientGen(), f.data(), f.size()));  // se fue el cliente
  close(sv[0]);
  close(sv[1]);
}

TEST_CASE("cupo de 4 MiB: la que no cabe devuelve false y los 256 KiB de HOOKS_RESULT no se tocan") {
  int sv[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
  insp::emitterAttach(sv[0]);
  uint64_t gen = insp::emitterClientGen();
  auto f = memFrame(insp::kMemReplyMaxBytes);
  for (int i = 0; i < 3; i++) CHECK(insp::emitterReply(gen, f.data(), f.size()));
  auto part = memFrame(insp::kMemReplyMaxBytes - insp::kMemStatusReserve);  // lo que queda para datos: justo
  CHECK(insp::emitterReply(gen, part.data(), part.size()));
  auto small = memFrame(64);
  CHECK(!insp::emitterReply(gen, small.data(), small.size()));  // los datos ya no entran: el resto es del REPLY_STATUS
  std::vector<uint8_t> st;
  insp::WireWriter sw(st);
  sw.begin(insp::MSG_REPLY_STATUS); sw.u32(1); sw.u8(5); sw.u32(0); sw.u64(0); sw.str("truncado"); sw.end();
  CHECK(insp::emitterReply(gen, st.data(), st.size()));  // el cierre siempre cabe
  // El presupuesto de HOOKS_RESULT es otro: sus 256 KiB siguen enteros.
  auto full = reply(3, insp::kReplyMaxBytes);
  for (int i = 0; i < 4; i++) CHECK(insp::emitterQueueReply(full.data(), full.size()));
  CHECK(!insp::emitterQueueReply(full.data(), full.size()));
  insp::emitterDetach(sv[0]);
  insp::emitterAttach(sv[0]);  // cola vacia y presupuestos repuestos
  gen = insp::emitterClientGen();
  CHECK(insp::emitterReply(gen, f.data(), f.size()));
  CHECK(insp::emitterQueueReply(full.data(), full.size()));
  insp::emitterDetach(sv[0]);
  close(sv[0]);
  close(sv[1]);
}

TEST_CASE("gen vieja: la respuesta se descarta y no pasa a la conexion siguiente") {
  int sv[2], sw[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, sw) == 0);
  insp::emitterAttach(sv[0]);
  uint64_t old = insp::emitterClientGen();
  auto f = memFrame(64);
  insp::emitterDetach(sv[0]);
  insp::emitterAttach(sw[0]);  // cliente nuevo
  CHECK(insp::emitterClientGen() != old);
  CHECK(!insp::emitterReply(old, f.data(), f.size()));
  CHECK(insp::emitterReply(insp::emitterClientGen(), f.data(), f.size()));
  insp::emitterDetach(sw[0]);
  for (int fd : {sv[0], sv[1], sw[0], sw[1]}) close(fd);
}

TEST_CASE("emitterQueueReply de la fase 3 sigue igual") {
  int sv[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
  auto r = reply(1, 4 + 1 + 7 + 3);
  CHECK(!insp::emitterQueueReply(r.data(), r.size()));  // sin cliente
  insp::emitterAttach(sv[0]);
  CHECK(insp::emitterQueueReply(r.data(), r.size()));
  auto big = reply(2, insp::kReplyMaxBytes + 3);
  CHECK(!insp::emitterQueueReply(big.data(), big.size()));  // 64 KiB por trama
  // Una trama de memoria no gasta el presupuesto de 256 KiB.
  auto f = memFrame(insp::kMemReplyMaxBytes);
  CHECK(insp::emitterReply(insp::emitterClientGen(), f.data(), f.size()));
  auto full = reply(3, insp::kReplyMaxBytes);
  int ok = 0;
  for (int i = 0; i < 5; i++) ok += insp::emitterQueueReply(full.data(), full.size()) ? 1 : 0;
  CHECK(ok == 3);  // 256 KiB - la primera de 12 bytes: 3 de 64 KiB y la cuarta ya no cabe
  insp::emitterDetach(sv[0]);
  close(sv[0]);
  close(sv[1]);
}

TEST_CASE("cliente que no lee: pend no pasa de kPendMax por respuestas y emitterReply termina en false") {
  insp::emitterResetHookDefsForTest();
  int sv[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
  insp::emitterAttach(sv[0]);
  std::atomic<bool> capture{false}, stop{false};
  std::thread loop(insp::emitterLoop, 1u, std::string("p"), &capture, insp::BacklogBudget{});
  uint64_t gen = insp::emitterClientGen();
  auto f = memFrame(256 * 1024);
  std::atomic<int> okN{0}, falseN{0};
  std::vector<std::thread> prod;
  for (int t = 0; t < 3; t++)
    prod.emplace_back([&] {
      while (!stop.load()) {
        if (insp::emitterReply(gen, f.data(), f.size())) okN++; else { falseN++; std::this_thread::sleep_for(std::chrono::milliseconds(1)); }
      }
    });
  size_t maxPend = 0;
  uint64_t maxLag = 0;
  auto until = std::chrono::steady_clock::now() + std::chrono::seconds(3);
  while (std::chrono::steady_clock::now() < until) {
    maxPend = std::max(maxPend, insp::emitterPendBytes());
    maxLag = std::max(maxLag, insp::emitterLagNs());
    std::this_thread::sleep_for(std::chrono::milliseconds(2));
  }
  stop = true;
  for (auto& t : prod) t.join();
  CHECK(maxPend <= (8u << 20));  // kPendMax: mas alla el emisor pasaria a envio bloqueante y dejaria de drenar los rings
  // Discrimina: sin la contrapresion el emisor queda en envio bloqueante y deja de dar vueltas (el lag crece sin tope).
  CHECK(maxLag < 1500000000ull);  // bloqueado en sendAll el lag llegaria a ~3 s (dura el bucle)
  CHECK(falseN.load() > 0);      // la contrapresion llego al productor
  CHECK(okN.load() >= 4);
  shutdown(sv[0], SHUT_RDWR);
  insp::emitterDetach(sv[0]);
  insp::emitterStopForTest();
  loop.join();
  close(sv[0]);
  close(sv[1]);
  insp::emitterResetHookDefsForTest();
}

TEST_CASE("gen vieja con el emisor corriendo: nada llega al cliente siguiente") {
  insp::emitterResetHookDefsForTest();
  int a[2], b[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, a) == 0);
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, b) == 0);
  insp::emitterAttach(a[0]);
  uint64_t old = insp::emitterClientGen();
  auto f = memFrame(128);
  CHECK(insp::emitterReply(old, f.data(), f.size()));
  insp::emitterDetach(a[0]);  // vacia la cola
  insp::emitterAttach(b[0]);
  CHECK(!insp::emitterReply(old, f.data(), f.size()));
  std::atomic<bool> capture{false};
  std::thread loop(insp::emitterLoop, 1u, std::string("p"), &capture, insp::BacklogBudget{});
  std::vector<uint8_t> in;
  auto until = std::chrono::steady_clock::now() + std::chrono::milliseconds(600);
  while (std::chrono::steady_clock::now() < until) {
    pollfd pf{b[1], POLLIN, 0};
    if (poll(&pf, 1, 50) <= 0) continue;
    uint8_t buf[4096];
    ssize_t k = read(b[1], buf, sizeof buf);
    if (k <= 0) break;
    in.insert(in.end(), buf, buf + k);
  }
  auto t = types(in);
  CHECK(std::find(t.begin(), t.end(), insp::MSG_HEAP_OBJECT) == t.end());
  CHECK(std::find(t.begin(), t.end(), insp::MSG_HELLO) != t.end());
  shutdown(b[0], SHUT_RDWR);
  insp::emitterDetach(b[0]);
  insp::emitterStopForTest();
  loop.join();
  for (int fd : {a[0], a[1], b[0], b[1]}) close(fd);
  insp::emitterResetHookDefsForTest();
}

TEST_CASE("AGENT_CAPS con 0 bits: el emisor real manda {HELLO, AGENT_CAPS}") {
  insp::emitterResetHookDefsForTest();
  insp::emitterSetCaps(0);
  int sv[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
  insp::emitterAttach(sv[0]);
  std::atomic<bool> capture{false};
  std::thread loop(insp::emitterLoop, 1u, std::string("p"), &capture, insp::BacklogBudget{});
  std::vector<uint8_t> in;
  auto until = std::chrono::steady_clock::now() + std::chrono::seconds(5);
  while (types(in).size() < 2 && std::chrono::steady_clock::now() < until) {
    pollfd pf{sv[1], POLLIN, 0};
    if (poll(&pf, 1, 100) <= 0) continue;
    uint8_t buf[4096];
    ssize_t k = read(sv[1], buf, sizeof buf);
    if (k <= 0) break;
    in.insert(in.end(), buf, buf + k);
  }
  auto t = types(in);
  t.erase(std::remove(t.begin(), t.end(), insp::MSG_DROPPED), t.end());
  REQUIRE(t.size() >= 2);
  CHECK(t[0] == insp::MSG_HELLO);
  CHECK(t[1] == insp::MSG_AGENT_CAPS);
  shutdown(sv[0], SHUT_RDWR);
  insp::emitterDetach(sv[0]);
  insp::emitterStopForTest();
  loop.join();
  insp::emitterResetCapsForTest();
  close(sv[0]);
  close(sv[1]);
  insp::emitterResetHookDefsForTest();
}

TEST_CASE("AGENT_CAPS con 0 bits tambien se manda en cada conexion y las tramas 0x0B-0x10 perdidas no cuentan como traza") {
  std::vector<uint8_t> pend;
  insp::writeAgentCapsFrame(pend, 0);
  auto f = memFrame(32);
  pend.insert(pend.end(), f.begin(), f.end());
  CHECK(insp::countLostFrames(pend, 0).total() == 0);
  CHECK(types(pend) == std::vector<int>{insp::MSG_AGENT_CAPS, insp::MSG_HEAP_OBJECT});
}

// --- Cliente vivo pero lento: el emisor no bloquea y las respuestas adelantan a la traza encolada ---

namespace {
// Productor de tramas HOOK de `size` bytes en un hilo propio (su ring); se detiene con stop.
struct HookFlood {
  std::atomic<bool> stop{false};
  std::thread th;
  // withDefs: intercala METHOD_DEF como la traza real (cada metodo nuevo define su id entre los eventos).
  explicit HookFlood(size_t size, bool withDefs = false) {
    th = std::thread([this, size, withDefs] {
      auto f = memFrame(size);
      for (unsigned i = 0; !stop.load(); i++) {
        f[4] = withDefs && i % 2 ? insp::MSG_METHOD_DEF : insp::MSG_HOOK;
        if (!insp::emit(f.data(), f.size(), insp::Channel::Hooks)) std::this_thread::sleep_for(std::chrono::microseconds(200));
      }
    });
  }
  void join() { stop = true; th.join(); }
};

bool waitPend(size_t atLeast, int ms) {
  auto until = std::chrono::steady_clock::now() + std::chrono::milliseconds(ms);
  while (std::chrono::steady_clock::now() < until) {
    if (insp::emitterPendBytes() >= atLeast || insp::emitterLagNs() > 300000000ull) return true;  // lag: envio bloqueante
    std::this_thread::sleep_for(std::chrono::milliseconds(5));
  }
  return false;
}

void drainQuiet(int fd) {  // lee hasta 300 ms sin datos
  static uint8_t buf[1 << 16];
  for (;;) {
    pollfd pf{fd, POLLIN, 0};
    if (poll(&pf, 1, 300) <= 0) return;
    if (read(fd, buf, sizeof buf) <= 0) return;
  }
}

// Congela el hilo emisor entre vueltas (su tick se ejecuta en el hilo del emisor) para que un HOOK_DEF y su respuesta
// entren en la MISMA vuelta, como en native-hook set; sin esto una vuelta intermedia puede llevarse el HOOK_DEF solo al
// final de pend y la respuesta (que no adelanta a un control) quedaria detras de el: depende del planificador.
std::atomic<bool> gHoldLoop{false}, gLoopHeld{false};
std::atomic<unsigned> gRounds{0};  // vueltas completas del emisor (bajo carga una vuelta tarda cientos de ms: no se espera por reloj)
void holdTick() {
  gRounds++;
  if (!gHoldLoop.load()) return;
  gLoopHeld = true;
  while (gHoldLoop.load()) std::this_thread::sleep_for(std::chrono::milliseconds(1));
  gLoopHeld = false;
}

// sameRound: HOOK_DEF y respuesta entran en la misma vuelta del emisor (congelado). Si no, una vuelta recoge el HOOK_DEF
// sin respuesta esperando y la respuesta llega despues: el control tambien debe adelantar a la traza encolada.
void slowClientCase(bool sameRound) {
  insp::emitterResetHookDefsForTest();
  int sv[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
  int small = 64 * 1024;  // buffer de socket chico: lo que va delante de B en el kernel es poco
  setsockopt(sv[0], SOL_SOCKET, SO_SNDBUF, &small, sizeof small);
  setsockopt(sv[1], SOL_SOCKET, SO_RCVBUF, &small, sizeof small);
  insp::emitterAttach(sv[0]);
  std::atomic<bool> capture{false};
  std::thread loop(insp::emitterLoop, 1u, std::string("p"), &capture, insp::BacklogBudget{});
  uint64_t gen = insp::emitterClientGen();
  auto a = memFrame(64), b = memFrame(100);
  CHECK(insp::emitterReply(gen, a.data(), a.size()));  // control ya encolada: B no puede pasarle delante
  HookFlood flood(16 * 1024, true);
  REQUIRE(waitPend(7u << 20, 10000));  // el cliente aun no lee: pend llega al tope
  std::atomic<bool> stopReader{false};
  std::vector<int> got;
  std::atomic<bool> aSeen{false};  // A puede esperar en la cola de respuestas hasta que pend pase el tope: sin ella en vuelo, el HOOK_DEF va solo
  std::atomic<long> bAtBytes{-1};  // bytes que el cliente leyo ANTES de B: no depende de cuanto tarde el lector en CPU
  std::thread reader([&] {
    std::vector<uint8_t> in;
    static uint8_t buf[1 << 16];
    size_t p = 0;
    while (!stopReader.load()) {
      pollfd pf{sv[1], POLLIN, 0};
      if (poll(&pf, 1, 20) <= 0) continue;
      ssize_t k = read(sv[1], buf, sizeof buf);
      if (k <= 0) break;
      in.insert(in.end(), buf, buf + k);
      for (; p + 5 <= in.size();) {
        size_t len = in[p] | in[p + 1] << 8 | in[p + 2] << 16 | static_cast<size_t>(in[p + 3]) << 24;
        if (p + 4 + len > in.size()) break;
        bool myDef = in[p + 4] == insp::MSG_HOOK_DEF && (in[p + 5] | in[p + 6] << 8) == 0x6123;
        got.push_back(in[p + 4] == insp::MSG_HEAP_OBJECT ? (len == 60 ? 1000 : 1001) : myDef ? 2000 : in[p + 4]);  // 1000 = A, 1001 = B, 2000 = HOOK_DEF nuevo
        if (len == 60 && in[p + 4] == insp::MSG_HEAP_OBJECT) aSeen = true;
        if (len == 96 && bAtBytes < 0) bAtBytes = static_cast<long>(p);
        p += 4 + len;
      }
      std::this_thread::sleep_for(std::chrono::milliseconds(20));  // ~3 MB/s
    }
  });
  insp::emitterSetTick(holdTick);
  for (int i = 0; i < 30000 && !aSeen; i++) std::this_thread::sleep_for(std::chrono::milliseconds(1));
  REQUIRE(aSeen.load());
  if (sameRound) {
    gHoldLoop = true;
    for (int i = 0; i < 2000 && !gLoopHeld; i++) std::this_thread::sleep_for(std::chrono::milliseconds(1));
    REQUIRE(gLoopHeld.load());
  }
  {  // como native-hook set: registra un HOOK_DEF nuevo justo antes de su respuesta; no debe mandarla al final de pend
    std::vector<uint8_t> d;
    insp::WireWriter w(d);
    w.begin(insp::MSG_HOOK_DEF); w.u16(0x6123); w.str("nhook"); w.str("x"); w.end();
    CHECK(insp::emitterRegisterHookDef(d.data(), d.size()));
  }
  if (!sameRound) {  // dos vueltas completas despues del registro: la primera ya recogio el HOOK_DEF, sin respuesta esperando
    unsigned r0 = gRounds;
    for (int i = 0; i < 20000 && gRounds < r0 + 2; i++) std::this_thread::sleep_for(std::chrono::milliseconds(1));
    REQUIRE(gRounds >= r0 + 2);
  }
  CHECK(insp::emitterReply(gen, b.data(), b.size()));
  gHoldLoop = false;  // HOOK_DEF y B ya esperan juntos: la siguiente vuelta los adelanta a la traza
  for (int i = 0; i < 600 && bAtBytes < 0; i++) std::this_thread::sleep_for(std::chrono::milliseconds(50));
  insp::emitterSetTick(nullptr);
  CHECK(bAtBytes >= 0);
  INFO("bytes antes de B=" << bAtBytes.load());
  // Con el arreglo B va tras lo ya enviado al socket (unos cientos de KB); sin el, detras de los >= 7 MiB de pend.
  CHECK((bAtBytes >= 0 && bAtBytes < (4 << 20)));
  flood.join();
  std::this_thread::sleep_for(std::chrono::milliseconds(100));
  stopReader = true;
  reader.join();
  auto ia = std::find(got.begin(), got.end(), 1000), ib = std::find(got.begin(), got.end(), 1001);
  CHECK(ia != got.end());
  CHECK(ia < ib);  // A (control) no se reordena detras de B
  auto idef = std::find(got.begin(), got.end(), 2000);
  CHECK(idef != got.end());
  CHECK(idef < ib);  // la definicion registrada antes de la respuesta llega antes que ella
  shutdown(sv[0], SHUT_RDWR);
  insp::emitterDetach(sv[0]);
  insp::emitterStopForTest();
  loop.join();
  close(sv[0]);
  close(sv[1]);
  insp::emitterResetHookDefsForTest();
}
}  // namespace

TEST_CASE("cliente lento: una respuesta adelanta a la traza encolada y detras de las de control, sin envio bloqueante") {
  slowClientCase(true);
}

TEST_CASE("cliente lento: un HOOK_DEF recogido en una vuelta anterior adelanta a la traza y la respuesta no queda detras") {
  slowClientCase(false);
}

TEST_CASE("cliente que no acepta ni un byte durante el plazo se da por muerto sin bloquear al emisor") {
  insp::emitterResetHookDefsForTest();
  insp::emitterSetStallNsForTest(500000000ull);
  int sv[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
  insp::emitterAttach(sv[0]);
  std::atomic<bool> capture{false};
  std::thread loop(insp::emitterLoop, 1u, std::string("p"), &capture, insp::BacklogBudget{});
  HookFlood flood(16 * 1024);
  REQUIRE(waitPend(7u << 20, 10000));
  uint64_t maxLag = 0;
  auto until = std::chrono::steady_clock::now() + std::chrono::milliseconds(2500);
  while (std::chrono::steady_clock::now() < until) {
    maxLag = std::max(maxLag, insp::emitterLagNs());
    std::this_thread::sleep_for(std::chrono::milliseconds(5));
  }
  CHECK(maxLag < 1000000000ull);  // nunca atascado en un envio bloqueante
  // El emisor cerro al cliente: tras lo ya en el buffer del socket, EOF.
  bool eof = false;
  static uint8_t buf[1 << 16];
  for (int i = 0; i < 100 && !eof; i++) {
    pollfd pf{sv[1], POLLIN, 0};
    if (poll(&pf, 1, 100) <= 0) continue;
    if (read(sv[1], buf, sizeof buf) <= 0) eof = true;
  }
  CHECK(eof);
  flood.join();
  std::this_thread::sleep_for(std::chrono::milliseconds(100));
  insp::emitterSetStallNsForTest(10000000000ull);
  shutdown(sv[0], SHUT_RDWR);
  insp::emitterDetach(sv[0]);
  // Cliente siguiente: recibe (y descarta) el backlog que dejo el flood, para no contaminar otros tests.
  int sw[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, sw) == 0);
  insp::emitterAttach(sw[0]);
  drainQuiet(sw[1]);
  shutdown(sw[0], SHUT_RDWR);
  insp::emitterDetach(sw[0]);
  insp::emitterStopForTest();
  loop.join();
  for (int fd : {sv[0], sv[1], sw[0], sw[1]}) close(fd);
  insp::emitterResetHookDefsForTest();
}

// Reporte del usuario: tras re-armar una ranura de native-hook con otro --dump llegaban eventos con el formato del armado
// anterior atribuidos a la ranura re-armada. El emisor manda los HOOK_DEF nuevos (y las respuestas) DELANTE de lo que ya
// esta en los rings / pend: un HOOK emitido antes del re-armado llega DESPUES de la definicion nueva. Si ambos armados
// comparten id de cable, el cliente (SessionRecorder, hook_defs con INSERT OR REPLACE) lo cuelga de la definicion nueva.
TEST_CASE("native-hook re-armado: un HOOK del armado anterior aun en el ring no se atribuye a la definicion nueva") {
  insp::emitterResetHookDefsForTest();
  int sv[2];
  REQUIRE(socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0);
  insp::emitterAttach(sv[0]);
  auto def = [](uint16_t id, const std::string& name) {
    std::vector<uint8_t> f;
    insp::WireWriter w(f);
    w.begin(insp::MSG_HOOK_DEF); w.u16(id); w.str("nhook"); w.str(name); w.end();
    return f;
  };
  // Como nativehook.cpp::emitHit; el tid marca el armado (1 = anterior, 2 = nuevo).
  auto hook = [](uint16_t id, uint32_t tid, const std::string& text) {
    std::vector<uint8_t> f;
    insp::WireWriter w(f);
    w.begin(insp::MSG_HOOK); w.u64(1); w.u32(tid); w.u16(id); w.u8(0); w.u64(0x1000); w.u8(1);
    w.valueString(text, insp::kDumpCap); w.end();
    return f;
  };
  const std::string oldName = "nhook#0 libx.so+0x10 [x1,x2,x3]", newName = "nhook#0 libx.so+0x10 [x0:4]";
  uint16_t w1 = insp::nhookWireId(0, 1), w2 = insp::nhookWireId(0, 2);  // misma ranura, armados 1 y 2
  auto d1 = def(w1, oldName);
  REQUIRE(insp::emitterRegisterHookDef(d1.data(), d1.size()));
  for (int i = 0; i < 3; i++) {
    auto h = hook(w1, 1, "x1=0x1 x2=0x2 x3=0x3");
    REQUIRE(insp::emit(h.data(), h.size(), insp::Channel::Hooks));
  }
  // clear + set en la misma ranura con otro dump antes de que el emisor drene el ring.
  auto d2 = def(w2, newName);
  REQUIRE(insp::emitterRegisterHookDef(d2.data(), d2.size()));
  auto hn = hook(w2, 2, "x0=0x9=[01020304]");
  REQUIRE(insp::emit(hn.data(), hn.size(), insp::Channel::Hooks));

  std::atomic<bool> capture{false};
  std::thread loop(insp::emitterLoop, 1u, std::string("p"), &capture, insp::BacklogBudget{});
  // Cliente como SessionRecorder: cada HOOK se atribuye a la definicion vigente de su id al llegar.
  std::map<uint16_t, std::string> defs;
  std::vector<std::pair<uint32_t, std::string>> seen;  // (tid, nombre atribuido)
  std::vector<uint16_t> ids;
  std::vector<uint8_t> in;
  size_t p = 0;
  auto until = std::chrono::steady_clock::now() + std::chrono::seconds(5);
  while (seen.size() < 4 && std::chrono::steady_clock::now() < until) {
    pollfd pf{sv[1], POLLIN, 0};
    if (poll(&pf, 1, 100) <= 0) continue;
    uint8_t buf[4096];
    ssize_t k = read(sv[1], buf, sizeof buf);
    if (k <= 0) break;
    in.insert(in.end(), buf, buf + k);
    for (; p + 5 <= in.size();) {
      size_t len = in[p] | in[p + 1] << 8 | in[p + 2] << 16 | static_cast<size_t>(in[p + 3]) << 24;
      if (p + 4 + len > in.size()) break;
      const uint8_t* b = &in[p + 5];
      if (in[p + 4] == insp::MSG_HOOK_DEF) {
        uint16_t id = static_cast<uint16_t>(b[0] | b[1] << 8);
        size_t cl = b[2] | b[3] << 8 | b[4] << 16 | static_cast<size_t>(b[5]) << 24;
        const uint8_t* nm = b + 6 + cl;
        size_t nl = nm[0] | nm[1] << 8 | nm[2] << 16 | static_cast<size_t>(nm[3]) << 24;
        defs[id] = std::string(reinterpret_cast<const char*>(nm + 4), nl);
      } else if (in[p + 4] == insp::MSG_HOOK) {
        uint32_t tid = b[8] | b[9] << 8 | b[10] << 16 | static_cast<uint32_t>(b[11]) << 24;
        uint16_t id = static_cast<uint16_t>(b[12] | b[13] << 8);
        seen.emplace_back(tid, defs.count(id) ? defs[id] : "?");
        ids.push_back(id);
      }
      p += 4 + len;
    }
  }
  REQUIRE(seen.size() == 4);
  for (size_t i = 0; i < seen.size(); i++) {
    INFO("evento " << i << " tid=" << seen[i].first << " atribuido a '" << seen[i].second << "'");
    CHECK(seen[i].second == (seen[i].first == 1 ? oldName : newName));  // al llegar (SessionRecorder)
    CHECK(defs[ids[i]] == (seen[i].first == 1 ? oldName : newName));    // al final (hook_defs INSERT OR REPLACE)
  }
  shutdown(sv[0], SHUT_RDWR);
  insp::emitterDetach(sv[0]);
  insp::emitterStopForTest();
  loop.join();
  close(sv[0]);
  close(sv[1]);
  insp::emitterResetHookDefsForTest();
}
