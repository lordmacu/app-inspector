#pragma once
#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace insp {

struct ServerHooks {
  void (*start)();
  void (*stop)();
  void (*filters)(std::vector<std::string> include, std::vector<std::string> exclude);
  // hasMaxBytes = false con el CMD_LIMITS de 4 bytes (v1): maxBytes queda como estaba.
  void (*limits)(uint32_t maxStringBytes, bool hasMaxBytes, uint32_t maxBytes);
  void (*disconnected)();
  void (*connected)();  // despues de emitterAttach: cliente nuevo autenticado
};

// Abre el socket abstracto @inspector.<pid> (CLOEXEC). -1 si falla.
int serverListen(int pid);

// Un cliente a la vez: SO_PEERCRED uid == allowedUid o 0 (si no, cierra); lee comandos 0x81-0x84. No retorna.
void serverLoop(int listenFd, int allowedUid, const ServerHooks& h);

// Payload de CMD_FILTERS: u16 n, str x n (include), u16 m, str x m (exclude). false si esta mal formado.
bool parseFilters(const uint8_t* p, size_t n, std::vector<std::string>& include, std::vector<std::string>& exclude);

// Payload de CMD_LIMITS: u32 maxStringBytes (v1, 4 bytes) [+ u32 maxBytes (v2, 8 bytes)]. false si es otro largo.
bool parseLimits(const uint8_t* p, size_t n, uint32_t& maxStringBytes, bool& hasMaxBytes, uint32_t& maxBytes);

}  // namespace insp
