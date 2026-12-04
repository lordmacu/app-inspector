#pragma once
#include <cstddef>
#include <cstdint>
#include <string>

#include "memwire.h"

namespace insp {

// Ids de cable de los ganchos nativos (uno por ranura); fuera del rango de los dinamicos (0x4000..) y de la tabla fija.
constexpr uint16_t kNativeHookWireBase = 0x6000;

// Hilo inspector-mem: SET (0x9C), CLEAR (0x9D) y LIST (0x9E) de ganchos nativos arbitrarios por inline-hook Dobby.
// El permiso (allow intervene) lo comprueba el hilo servidor antes de depositarlos.
void nativeHookSet(const MemCmd& c);
void nativeHookClear(const MemCmd& c);
void nativeHookList(const MemCmd& c);

// Ranuras ocupadas (compuerta de emision: no se emiten HOOK si no hay ganchos instalados).
size_t nativeHookInstalled() noexcept;

// Quita todos (inline y hw); parte NativeHooks de "deshacer todo" (iv undo-all, permiso apagado, desconexion).
size_t nativeHookClearAll();

uint64_t nativeModuleBase(const std::string& module);  // base del modulo (basename de dlpi_name) o 0 si no esta cargado
std::string nativeSelfMaps();                          // /proc/self/maps (tope 8 MiB)

}  // namespace insp
