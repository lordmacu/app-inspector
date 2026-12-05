#pragma once
#include <cstddef>
#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

#include "jvmti.h"
#include "memwire.h"

namespace insp {

// Busqueda de texto en el heap (fase 5, HEAP_FIND bandera 4): piezas puras, sin JNI. findIn* y las tablas se usan
// dentro de los callbacks de IterateThroughHeap/FollowReferences: no reservan memoria ni lanzan.

// Patron preparado por inspector-mem. u16 = el patron como unidades UTF-16 (plegado si ci); u8 = el patron en UTF-8;
// u16le/u16be = sus bytes en UTF-16; raw = patron crudo (modo MODE_RAW; solo busca en byte[]).
struct Needle {
  std::u16string u16;
  std::string u8, u16le, u16be, raw;
  bool ci = false;
  uint8_t where = 0;  // WHERE_* que aplican a este patron
  // Tope de reloj (CLOCK_MONOTONIC, ns; 0 = sin tope): los lazos ci y findInChars lo miran cada 64 Ki posiciones. Al vencer,
  // expired = true y todo findIn* devuelve -1 (el llamador aborta el recorrido).
  uint64_t deadlineNs = 0;
  mutable bool expired = false;
};

// UTF-8 estricto (sin sobrelargos, sin sustitutos, <= U+10FFFF) -> UTF-16. false si no es UTF-8 valido.
bool utf8ToUtf16(std::string_view s, std::u16string& out);

// false (con el motivo en `err`): vacio, > 256 bytes, UTF-8 invalido o crudo sin byte[].
bool prepareNeedle(const MemCmd&, Needle& out, std::string& err);

// Posicion (unidades / bytes) de la primera coincidencia o -1. Con ci pliega ASCII y Latin-1 (en bytes UTF-8, solo ASCII).
int32_t findInChars(const Needle&, const uint16_t* s, size_t n) noexcept;
// UTF-8, UTF-16LE y UTF-16BE (la menor posicion), o el patron crudo.
int32_t findInBytes(const Needle&, const uint8_t* b, size_t n) noexcept;
// Igual, y dice cual coincidio (enc: kEncUtf8/kEncUtf16le/kEncUtf16be/kEncRaw) y su largo en bytes.
int32_t findInBytesEnc(const Needle&, const uint8_t* b, size_t n, uint8_t* enc, int32_t* len) noexcept;
enum : uint8_t { kEncUtf8 = 0, kEncUtf16le = 1, kEncUtf16be = 2, kEncUtf16 = 3, kEncRaw = 4 };  // kEncUtf16: String/char[]

// UTF-16 -> UTF-8 modificado (U+0000 como C0 80, sustitutos sueltos como 3 bytes), igual que GetStringUTFChars.
void appendMutf8(std::string& out, const uint16_t* s, size_t n);

// UTF-16 -> UTF-8 ESTANDAR: U+0000 como un byte 0x00 y los pares suplentes (emoji, U+10000+) como 4 bytes, no CESU-8
// (a diferencia de appendMutf8/GetStringUTFChars). Lo usa handleRead para servir un String con total/offset en bytes
// de UTF-8 estandar, que es lo que decodifica la PC. Un sustituto suelto se emite como sus 3 bytes.
void appendUtf8Std(std::string& out, const uint16_t* s, size_t n);

struct TextHit {
  jlong tag;
  uint8_t kind;  // 0 String, 1 char[], 2 byte[]
  int32_t pos, len;  // len en las unidades de pos (unidades UTF-16 en String/char[], bytes en byte[])
  uint8_t enc = kEncUtf16;
  uint64_t at = 0;  // indice (1-based) del objeto en el recorrido: para continuar tras un envio recortado
};

class HitTable {
 public:
  explicit HitTable(size_t max) : max_(max) { v_.reserve(max); }
  bool add(const TextHit& h) noexcept {  // false = lleno
    if (v_.size() >= max_) return false;
    v_.push_back(h);
    return true;
  }
  size_t size() const { return v_.size(); }
  const TextHit& at(size_t i) const { return v_[i]; }
  void sortByTag();
  int32_t indexOfTag(jlong tag) const noexcept;  // solo tras sortByTag

 private:
  size_t max_;
  std::vector<TextHit> v_;
};

// Cursor de un recorrido reanudable de IterateThroughHeap: `from` objetos ya recorridos en paginas anteriores (se saltan) y
// `visited` los que lleva esta vuelta (el que esta en curso incluido). El orden del heap es estable entre llamadas seguidas;
// un GC que mueva objetos entre dos paginas puede repetir o saltarse algunos (best effort, como state search).
struct WalkCursor {
  uint64_t from = 0, visited = 0;
  bool onObject() noexcept { return ++visited <= from; }  // true = ya visto en otra pagina: no se mira
  bool skipping() const noexcept { return visited <= from; }
  // Objetos enteramente recorridos: el que estaba en curso al abortar (plazo o tabla llena) se repite en la pagina siguiente.
  uint64_t scannedTo() const noexcept { uint64_t d = visited ? visited - 1 : 0; return d > from ? d : from; }
};

// Reloj de una pagina del recorrido. Lo ya visto (`from` objetos) se salta con su PROPIO plazo (kSkip): no gasta el de la
// pagina, que arranca al llegar al primer objeto nuevo. Asi cada pagina avanza aunque el prefijo sea largo; si ni el salto
// cabe en su plazo, aborta con skipping() = true (sin progreso posible). `now` = reloj en ns (inyectable en pruebas).
enum class WalkStep { Skip, Scan, Abort };
struct TextWalk {
  WalkCursor cur;
  uint64_t deadline = 0, skipped = 0, seen = 0;
  bool started = false, timedOut = false;
  void begin(uint64_t nowNs, uint64_t skipBudgetNs) { deadline = nowNs + skipBudgetNs; }
  template <class Now>
  WalkStep onObject(Now now, uint64_t walkBudgetNs) {
    if (cur.onObject()) {
      if ((++skipped & 4095) == 0 && now() > deadline) { timedOut = true; return WalkStep::Abort; }
      return WalkStep::Skip;
    }
    if (!started) { started = true; deadline = now() + walkBudgetNs; }
    if ((++seen & 255) == 0 && now() > deadline) { timedOut = true; return WalkStep::Abort; }
    return WalkStep::Scan;
  }
};

struct HitRef {
  jlong referrer;  // tag del referente (0 = raiz)
  int32_t index;   // campo / elemento / -1
  uint8_t kind;    // jvmtiHeapReferenceKind
  jmethodID method = nullptr;  // raices de pila / JNI local
};

class HitRefs {
 public:
  explicit HitRefs(size_t hits, size_t perHit = 8) : per_(perHit), n_(hits, 0), over_(hits, 0), v_(hits * perHit) {}
  bool add(size_t hit, uint8_t kind, jlong referrer, int32_t index, jmethodID method = nullptr) noexcept {  // false = no entro (contado)
    if (hit >= n_.size()) return false;
    if (n_[hit] >= per_) { over_[hit]++; return false; }
    v_[hit * per_ + n_[hit]++] = HitRef{referrer, index, kind, method};
    return true;
  }
  size_t perHit() const { return per_; }
  size_t count(size_t hit) const { return n_[hit]; }
  uint32_t overflow(size_t hit) const { return over_[hit]; }
  const HitRef& at(size_t hit, size_t i) const { return v_[hit * per_ + i]; }

 private:
  size_t per_;
  std::vector<uint8_t> n_;
  std::vector<uint32_t> over_;
  std::vector<HitRef> v_;
};

}  // namespace insp
