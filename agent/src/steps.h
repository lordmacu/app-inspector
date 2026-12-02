#pragma once
#include <cstdint>

namespace insp {

// Planificador de pasos (fase 7, Task 4). Puro: decide, en cada evento SingleStep del hilo, si hay que pararse.
// `jmethodID` se representa como puntero opaco para no depender de jni.h.
// Modos = los de IV_RESUME: 1 dentro, 2 por encima, 3 salir del metodo. Profundidad: mayor = mas adentro de la pila.
enum : uint8_t { kStepInto = 1, kStepOver = 2, kStepOut = 3 };

struct StepState {
  uint8_t mode = kStepOver;
  int startDepth = 0;
  int32_t startLine = -1;
  const void* startMethod = nullptr;
};
enum class StepAction : uint8_t { Continue, Stop };

StepAction stepDecide(const StepState&, int depth, const void* method, int32_t line);

}  // namespace insp
