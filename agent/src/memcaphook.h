#pragma once

#include <atomic>

namespace insp {

// Engancha un simbolo por GOT una sola vez. `resolve()` da el original (dlsym); `patch()` reescribe los slots del
// modulo y devuelve cuantos. Solo `done` (algun slot reescrito) corta los reintentos: tener `orig` no basta, porque
// en VMInit el .so suele no estar mapeado aun (0 slots) y hay que volver a parchear cuando se cargue.
// Llamar con el mutex del llamador tomado.
template <typename Fn, typename Resolve, typename Patch>
bool gotHookOnce(bool& done, std::atomic<Fn>& orig, Resolve resolve, Patch patch) {
  if (done) return true;
  if (!orig.load(std::memory_order_acquire)) {
    Fn real = resolve();
    if (!real) return false;
    orig.store(real, std::memory_order_release);  // antes de reescribir: el fake puede dispararse de inmediato
  }
  done = patch() > 0;
  return done;
}

}  // namespace insp
