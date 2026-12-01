#include <unordered_set>
#include <vector>

#include "doctest.h"
#include "emitter.h"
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
  std::vector<uint8_t> backlog;
  uint64_t dropped = insp::appendBounded(backlog, src);
  size_t fit = insp::kBacklogBytes / frame.size();
  CHECK(backlog.size() == fit * frame.size());
  CHECK(backlog.size() <= insp::kBacklogBytes);
  CHECK(dropped == 40 - fit);
  // Ya lleno: todo lo que llega se descarta y se cuenta.
  CHECK(insp::appendBounded(backlog, frame) == 1);
  // Cota explicita pequena.
  std::vector<uint8_t> small;
  CHECK(insp::appendBounded(small, src, frame.size() * 2) == 38);
  CHECK(small.size() == frame.size() * 2);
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
  CHECK(insp::countLostFrames(out, out.size()) == 0);
  CHECK(insp::countLostFrames(out, 0) == 3);
  CHECK(insp::countLostFrames(out, helloEnd) == 3);
  CHECK(insp::countLostFrames(out, helloEnd + 1) == 3);  // el METHOD_DEF cortado no cuenta; los eventos si
  CHECK(insp::countLostFrames(out, out.size() - 1) == 0); // solo el DROPPED quedo a medias
}
