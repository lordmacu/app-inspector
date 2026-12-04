#pragma once
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <deque>
#include <functional>
#include <mutex>
#include <string>
#include <string_view>
#include <vector>

namespace insp {

constexpr uint32_t kStatePerSec = 50;
constexpr uint64_t kStateWindowNs = 1000000000ull;
constexpr size_t kStateKeys = 4096;      // (vigilancia, objeto, campo) seguidos a la vez
constexpr uint32_t kStateMaxStr = 4096;  // tope de STRING/BYTES de un valor de estado
// shortcut: con --full el valor llega hasta 64 KiB (el tope por valor del agente, kMaxMaxStr; cabe en el ring de ganchos
// de 256 KiB), no 1 MiB: subirlo exigiria agrandar los rings. El Inspector lo sirve por trozos (state-value).
constexpr uint32_t kStateFullMax = 64 * 1024;
constexpr int kStateBucketBits = 13;     // cubetas del indice del agrupador: 2x las claves (cadenas cortas)
constexpr size_t kStateBuckets = size_t(1) << kStateBucketBits;
size_t stateKeyBucket(uint16_t watch, uint64_t obj, uint64_t field);  // cubeta de (vigilancia, objeto, campo)

// HOOK completo: n++ (offset 28) y largo corregido. Con n ya en 255 (o sin cabecera) no agrega nada.
void hookFrameAppendInt(std::vector<uint8_t>& f, int32_t v);
void hookFrameAppendString(std::vector<uint8_t>& f, std::string_view s);
// HOOK de entrada de un gancho de contenedor (categoria state): fase 1 (cambio; la 0 es solo la lectura inicial) y el
// escritor al final. Queda [valores de los pasos, STRING escritor]; el INT agrupados lo agrega StateCoalescer::offer.
void stateContainerFrame(std::vector<uint8_t>& f, std::string_view writer);

struct WatchKey { std::string a, b, c; };  // campo: (clase, campo, firma); nativo: (modulo, valor, modo)

class StateWatchTable {  // ids estables; una baja deja la entrada inactiva
 public:
  enum class Add { Existing, Reactivated, Added, Full };
  StateWatchTable(uint16_t base, size_t max) : base_(base), max_(max) {}
  Add add(const WatchKey& k, uint16_t& wireId);
  void drop(uint16_t wireId);    // deshace un Added que nunca emitio: quita la entrada si es la ultima
  bool remove(uint16_t wireId);  // false si no existe o ya estaba inactiva
  const WatchKey* key(uint16_t wireId) const;
  bool active(uint16_t wireId) const;

 private:
  struct E { WatchKey k; bool active; };
  uint16_t base_;
  size_t max_;
  std::deque<E> e_;
};

using StateSink = std::function<bool(const uint8_t*, size_t)>;

// Una pendiente que el sink rechaza sigue pendiente (flush la reintenta) y ninguna escritura nueva de esa clave se le
// adelanta.
class StateCoalescer {
 public:
  StateCoalescer();
  // f = HOOK completo SIN agrupados; agrega el INT y lo emite por sink (o lo guarda como pendiente).
  // false: solo tabla llena (el llamador cuenta HotCap; un sink que rechaza ya conto su descarte). field: el campo
  // (jfieldID); el tope es por (vigilancia, objeto, campo).
  bool offer(uint16_t watch, uint64_t obj, uint64_t nowNs, std::vector<uint8_t>& f, const StateSink& sink,
             uint64_t field = 0);
  void flush(uint64_t nowNs, const StateSink& sink);       // emisor, cada vuelta
  void flushWatch(uint16_t watch, const StateSink& sink);  // al quitar una vigilancia
  bool empty() const { return used_.load(std::memory_order_relaxed) == 0; }  // sin claves: el emisor no necesita vaciar

 private:
  static constexpr uint16_t kNil = 0xFFFF;
  struct Slot {
    bool used = false;
    uint16_t watch = 0, next = kNil;  // next: siguiente de la cadena de su cubeta (o de las libres)
    uint64_t obj = 0, field = 0, winStart = 0, lastNs = 0;
    uint32_t count = 0, pendN = 0;
    std::vector<uint8_t> pending;
  };
  Slot* find(uint16_t watch, uint64_t obj, uint64_t field, uint64_t now);
  bool emitPending(Slot& s, const StateSink& sink);
  void release(uint16_t i);
  std::mutex mu_;  // el sink se llama bajo el candado: debe ser no bloqueante (emit lo es)
  std::vector<Slot> slots_ = std::vector<Slot>(kStateKeys);
  std::vector<uint16_t> head_ = std::vector<uint16_t>(kStateBuckets, kNil);  // cubeta -> primera ranura de su cadena
  uint16_t free_ = 0;
  std::atomic<size_t> used_{0};
};
static_assert(kStateKeys < 0xFFFF, "las ranuras se indexan con uint16_t");

StateCoalescer& stateCoalescer();

}  // namespace insp
