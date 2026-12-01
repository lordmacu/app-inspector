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
  void (*limits)(uint32_t maxStringBytes);
  void (*disconnected)();
  void (*connected)();  // despues de emitterAttach: cliente nuevo autenticado
};

// Abre el socket abstracto @inspector.<pid> (CLOEXEC). -1 si falla.
int serverListen(int pid);

// Un cliente a la vez: SO_PEERCRED uid == allowedUid o 0 (si no, cierra); lee comandos 0x81-0x84. No retorna.
void serverLoop(int listenFd, int allowedUid, const ServerHooks& h);

// Payload de CMD_FILTERS: u16 n, str x n (include), u16 m, str x m (exclude). false si esta mal formado.
bool parseFilters(const uint8_t* p, size_t n, std::vector<std::string>& include, std::vector<std::string>& exclude);

}  // namespace insp
