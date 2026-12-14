#pragma once
#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#include "nativehookspec.h"

namespace insp {

// Modo breakpoint-de-hardware de native-hook: perf_event_open(PERF_TYPE_BREAKPOINT) por hilo, sin tocar el codigo.
// Un unico hilo lector hace poll() de todos los fds y emite un evento `nhook` por muestra.
// Registros disponibles: x0..x30 = regs[0..30], sp = regs[31], pc = regs[32].

struct HwHookInfo {
  int slot;
  uint64_t addr;
  uint16_t wireId;
  std::string desc;
  std::vector<DumpReg> dump;
  uint64_t hits;
  size_t threads;
};

// Devuelve la ranura (0..kNhookSlots-1) o -1 con `err` en espanol.
int hwHookSet(uint64_t addr, const std::vector<DumpReg>& dump, uint16_t wireId, const std::string& desc, std::string& err,
              uint32_t maxEvents = 0);
// Captura-EN-RETORNO: breakpoint de ejecucion en la ENTRADA (guarda los registros del volcado por hilo) y en cada RET
// (`retAddrs`), donde lee w0 (= valor devuelto = largo), derefea el buffer guardado y emite "x..=.. ret=0x<w0>". Para
// SSL_read y cia.: el claro solo esta en el buffer al retornar. Una ranura (como hwHookSet). Ranura o -1 con `err`.
int hwHookSetReturn(uint64_t entryAddr, const std::vector<uint64_t>& retAddrs, const std::vector<DumpReg>& dump,
                    uint16_t wireId, const std::string& desc, std::string& err, uint32_t maxEvents = 0);
// Watchpoint de ESCRITURA de `len` (1, 2, 4 u 8) bytes en las mismas ranuras y con el mismo lector; cada muestra va a
// stateHwHit. No cuenta en hwHookInstalled (no es un gancho: nativeHookClearAll no lo quita). Ranura o -1 con `err`.
int hwWatchSet(uint64_t addr, uint8_t len, uint16_t wireId, const std::string& desc, std::string& err);
bool hwHookClear(int slot);
void hwHookList(std::vector<HwHookInfo>& out);
size_t hwHookInstalled() noexcept;

}  // namespace insp
