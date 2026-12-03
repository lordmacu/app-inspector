#pragma once
#include <cstddef>
#include <cstdint>

#include "jvmti.h"

namespace insp {

// Registro de todo lo que la intervencion tiene activo (fase 7, Task 3) y "deshacer todo". Cada parte (reglas de
// valores, puntos de parada, reglas de red, hilos en pausa, ALPN degradado, pasos) se registra con su cuenta y su
// limpieza; asi clearAll se prueba con partes falsas. Solo desde el hilo servidor (IV_CLEAR_ALL y la desconexion).
enum class IvPartKind : uint8_t { Rules, Breakpoints, NetRules, Alpn, Steps, NativeHooks, Parked, Count };
struct IvPart {
  size_t (*count)() = nullptr;                       // activos ahora (Alpn: > 0 = degradando)
  void (*clear)(jvmtiEnv*, uint8_t reason) = nullptr;  // Parked: reanuda todos con ese motivo
};
void ivRegisterPart(IvPartKind kind, IvPart part);

struct IvSnapshot {
  size_t rules, breakpoints, netRules, parked;
  bool alpnDegrading;
};

enum : uint8_t { kIvReasonClearAll = 2, kIvReasonDisconnected = 3 };
// Reglas, puntos, red, ALPN y pasos (en ese orden: nada vuelve a pausar) y al final pide reanudar todos los hilos en
// pausa con `reason`. Cada parte en su propio try: una que falla no deja a las demas sin limpiar.
void ivClearAll(jvmtiEnv* ti, uint8_t reason /* 2 deshacer, 3 desconexion */);
IvSnapshot ivSnapshot();

#ifdef INSPECTOR_TESTING
void ivResetPartsForTest();
#endif

}  // namespace insp
