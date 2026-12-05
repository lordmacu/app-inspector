#pragma once
#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#include "memwire.h"
#include "nativehookspec.h"

namespace insp {

// Hilo inspector-mem: SET (0x9C), CLEAR (0x9D) y LIST (0x9E) de ganchos nativos arbitrarios por inline-hook Dobby.
// El permiso (allow intervene) lo comprueba el hilo servidor antes de depositarlos.
void nativeHookSet(const MemCmd& c);
void nativeHookClear(const MemCmd& c);
void nativeHookList(const MemCmd& c);

// Pre-armados del cfg (lineas `nhook`, solo con allow intervene): VMInit los encola y prueba; inspector-scan reintenta tras
// cada carga de librerias los que esperan su modulo. Se arman con el mismo camino que SET (sin respuesta: van al log).
void nativeHookPrearm(const std::vector<std::string>& lines);
void nativeHookPrearmTry();  // barato si no queda ninguno (una carga atomica)

// Ranuras ocupadas (compuerta de emision: no se emiten HOOK si no hay ganchos instalados).
size_t nativeHookInstalled() noexcept;

// Quita todos (inline y hw); parte NativeHooks de "deshacer todo" (iv undo-all, permiso apagado, desconexion).
size_t nativeHookClearAll();

uint64_t nativeModuleBase(const std::string& module);  // base del modulo (basename de dlpi_name) o 0 si no esta cargado
std::string nativeSelfMaps();                          // /proc/self/maps (tope 8 MiB)

}  // namespace insp
