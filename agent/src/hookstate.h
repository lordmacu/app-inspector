#pragma once
#include <cstddef>
#include <cstdint>
#include <cstring>

namespace insp {

// Piezas puras del motor de ganchos (sin JNI/JVMTI), con tests en agent_tests.

// --- Estado de un gancho y sus transiciones ---
enum : uint8_t { kHookPending = 0, kHookAvailable = 1, kHookUnavailable = 2 };

// Nuevo estado al pedir `want` estando en `cur`. false = no hay transicion (no se registra HOOK_DEF): ya esta en ese
// estado, o pide "no disponible" sobre uno disponible sin force (no se baja un gancho que funciona en otra clase).
inline bool hookTransition(uint8_t cur, uint8_t want, bool force) {
  if (cur == want) return false;
  if (cur == kHookAvailable && !force) return false;
  return true;
}

// --- Id de cable de una ranura del motor ---
// Ranuras [0, staticCount) = tabla fija (id = indice); las dinamicas (HOOKS_ADD / cfg=) van detras y salen desde 0x4000.
constexpr uint16_t kDynamicHookBase = 0x4000;
inline uint16_t hookWireId(uint16_t slot, size_t staticCount) {
  return slot < staticCount ? slot : static_cast<uint16_t>(kDynamicHookBase + (slot - staticCount));
}

// --- Pila por hilo de estados guardados en la entrada, emparejados con el retorno por profundidad de pila ---
//
// E es trivial y tiene `int32_t depth`, `const void* key` (el metodo armado) y `bool ambiguous`. Sin constructor ni destructor: vive en
// un thread_local trivial (ver el invariante de thread_local de agent.cpp). Las entradas que se descartan pasan por
// `release` (p. ej. para soltar global refs).
//
// Reglas:
// - Un frame solo existe una vez por profundidad: al entrar a profundidad d, todo lo guardado a profundidad >= d es de
//   frames que ya no existen (salieron por excepcion, sin pasar por un return*) y se descarta.
// - En el retorno a profundidad d se descarta lo mas profundo (> d) y se toma el tope si es (d, key).
// - Llena: se descarta la mas vieja (la de mas abajo) y push devuelve true para que el llamador la cuente como descarte.
template <class E, int N>
struct FrameStack {
  E items[N];
  int n;

  template <class R>
  void popFrom(int32_t depth, R&& release) {
    while (n > 0 && items[n - 1].depth >= depth) release(items[--n]);
  }

  // true si hubo que desalojar la entrada mas vieja.
  template <class R>
  bool push(const E& e, R&& release) {
    popFrom(e.depth, release);
    bool evicted = false;
    if (n == N) {
      release(items[0]);
      std::memmove(&items[0], &items[1], sizeof(E) * (N - 1));
      n--;
      evicted = true;
    }
    items[n++] = e;
    return evicted;
  }

  // Retorno a `depth` del metodo `key`: si su entrada esta, la mueve a `out` (el llamador la suelta) y devuelve true.
  template <class R>
  bool popMatch(int32_t depth, const void* key, E& out, R&& release) {
    popFrom(depth + 1, release);
    if (n > 0 && items[n - 1].depth == depth && items[n - 1].key == key) {
      out = items[--n];
      return true;
    }
    return false;
  }

  // El tope es (depth, key): la entrada de ese frame ya se guardo (p. ej. la location 0 es cabeza de un bucle).
  bool topIs(int32_t depth, const void* key) const {
    return n > 0 && items[n - 1].depth == depth && items[n - 1].key == key;
  }

  // El tope pasa a ambiguo (location 0 cabeza de un bucle: no se sabe si es otra vuelta del mismo frame o una llamada
  // nueva tras una que salio por excepcion). Suelta lo capturado (release) y deja la entrada para que el retorno la
  // desapile, pero sin datos: nunca se usa lo de otra llamada.
  template <class R>
  void markTopAmbiguous(R&& release) {
    if (n == 0) return;
    release(items[n - 1]);
    items[n - 1].ambiguous = true;
  }

  template <class R>
  void clear(R&& release) {
    while (n > 0) release(items[--n]);
  }
};

}  // namespace insp
