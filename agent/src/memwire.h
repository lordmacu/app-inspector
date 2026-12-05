#pragma once
#include <cstddef>
#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

#include "wire.h"

namespace insp {

// Fase 5 (memoria): comandos 0x86-0x8B, escritores de las respuestas 0x0B-0x10 y la copia de un objeto (BYTES de un HOOK capture).
enum : uint8_t { FIND_SUB = 1, FIND_HASH = 2, FIND_TEXT = 4, FIND_CLASSES = 8 };
enum : uint8_t { WHERE_STRING = 1, WHERE_CHARS = 2, WHERE_BYTES = 4 };
enum : uint8_t { MODE_CI = 1, MODE_RAW = 2 };
constexpr uint32_t kArrayLenNone = 0xFFFFFFFF, kArrayLenStatics = 0xFFFFFFFE;
constexpr uint32_t kIndexSelf = 0xFFFFFFFF;  // OBJ_OPEN: el propio objeto
constexpr size_t kMaxTextPattern = 256;
constexpr uint8_t kCopyCut = 2;  // bandera de la copia: se corto algo por el tope de bytes (finish la suma sola)

struct MemCmd {
  uint8_t type = 0;
  uint32_t reqId = 0;
  uint64_t gen = 0;  // emitterClientGen() al recibirlo
  std::string classSig;
  uint32_t max = 0, index = 0, from = 0, hash = 0, sampleEvery = 0, maxMs = 0;
  uint64_t handle = 0;
  uint16_t top = 0;
  uint8_t flags = 0;
  uint8_t where = 0, mode = 0;  // solo HEAP_FIND con FIND_TEXT
  std::string pattern;
  uint8_t hw = 0;        // solo NATIVE_HOOK_SET: 1 = breakpoint de hardware (byte final opcional del frame)
  uint8_t all = 0;       // solo NATIVE_HOOK_SET: 1 = engancha en TODOS los modulos que casen (byte final opcional, tras hw)
  std::string dumpSpec;  // solo NATIVE_HOOK_SET (classSig = modulo, pattern = loc, top = maxHits)
  uint64_t addrFrom = 0, addrTo = 0, addrAfter = 0;  // solo NATIVE_FIND: cola opcional u64 from, to, after (0 = sin limite / sin cursor)
};

// false si esta mal formado (largo que no cuadra, tipo que no es 0x86-0x8B, patron de texto vacio o > 256) o reqId == 0.
bool parseMemCmd(uint8_t type, const uint8_t* p, size_t n, MemCmd& out);

// Tramas completas (begin/end incluidos), salvo beginHeapObject.
// cursor != 0 añade una cola u32 (scannedTo de un recorrido recortado); 0 = sin cola, la trama de siempre.
void writeReplyStatus(WireWriter&, uint32_t reqId, uint8_t status, uint32_t count, uint64_t pauseNs, std::string_view msg, uint32_t cursor = 0);
void writeAgentCaps(WireWriter&, uint32_t bits);
// HEAP_OBJECT: begin + cabecera; cada campo = nombre, tipo y luego el value con el escritor de siempre; end() al final.
void beginHeapObject(WireWriter&, uint32_t reqId, uint64_t handle, std::string_view sig, uint32_t hash, uint64_t size,
                     uint32_t arrayLen, uint32_t from, uint16_t nFields);
// Cola opcional de HEAP_OBJECT (antes de end()): clase que declara cada campo, en el mismo orden que los n campos:
// `u16 k, str clase x k (distintas), u16 indice x n`. Un decodificador viejo ignora los bytes de sobra.
void writeFieldOwners(WireWriter&, const std::vector<std::string>& ownerPerField);

struct MemRow { std::string_view sig; uint64_t count, bytes; };
struct MemFrame { std::string_view cls, method; int32_t line; int32_t pc = -1; };  // pc = jlocation (unidades de 16 bits); -1 nativo/desconocido
struct MemSite { std::string_view sig; uint64_t count, bytes; std::vector<MemFrame> frames; };
void writeAllocStats(WireWriter&, uint32_t reqId, uint8_t status, uint64_t durationNs, uint32_t sampleEvery,
                     uint64_t totalCount, uint64_t totalBytes, uint64_t sampled, uint64_t lost,
                     const std::vector<MemRow>& classes, const std::vector<MemSite>& sites);

// Copia (contenido del BYTES de un HOOK capture, docs/protocol.md "copia"). Sobre un vector reservado una vez por hilo;
// nunca deja mas de `cap` bytes: un campo o nodo que no cabe se quita entero (la copia sigue siendo valida). El value de
// un campo lo escribe el llamador despues de field(); lo que se corta pone la bandera kCopyCut en finish. El vector tiene
// que tener reservado cap + el mayor value posible (STRING/BYTES hasta el tope de LIMITS, 64 KiB), una vez por hilo: si no,
// WireWriter realoca dentro del callback. Un value que se pasa del tope se deshace en la proxima llamada (o en finish).
// Contenido: u8 version(1), u8 banderas, str paso, u16 hijoRaiz (0xFFFF = ninguno), value raiz, u16 nNodos,
// nodos: str sig, u32 hash, u32 largoArreglo, u16 nCampos, (str nombre, str tipo, u16 hijo, value) x nCampos.
class CopyWriter {
 public:
  CopyWriter(std::vector<uint8_t>& out, size_t cap);
  WireWriter* root(std::string_view step, uint16_t child);   // nullptr si ni la cabecera cabe
  void beginNodes();                                          // reserva u16 nNodos
  bool node(std::string_view sig, uint32_t hash, uint32_t arrayLen, uint16_t nFields);
  WireWriter* field(std::string_view name, std::string_view type, uint16_t child);
  void endNode(uint16_t written);                             // parchea nCampos con los que quedaron (ignora `written`)
  size_t finish(uint8_t flags, uint16_t nNodes);              // parchea banderas y nNodos reales; devuelve el largo (0 si no hay copia)
  bool fits(size_t extra) const { return out_.size() - base_ + extra <= cap_; }
  bool cut() const { return cut_; }  // se corto algo por el tope (lo que finish marca con kCopyCut)

 private:
  void settle();  // deshace el ultimo campo/raiz si se paso del tope
  std::vector<uint8_t>& out_;
  size_t cap_, base_;
  WireWriter w_;
  size_t nodesAt_ = 0, fieldsAt_ = 0, fieldMark_ = SIZE_MAX;
  bool cut_ = false, rootOpen_ = false, rootBad_ = false, inNode_ = false;
  uint16_t nodes_ = 0, fields_ = 0;
};

}  // namespace insp
