#pragma once
#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#include "apiwire.h"
#include "ivwire.h"
#include "memwire.h"
#include "statewire.h"

namespace insp {

struct ServerHooks {
  void (*start)();
  void (*stop)();
  void (*filters)(std::vector<std::string> include, std::vector<std::string> exclude);
  // hasMaxBytes = false con el CMD_LIMITS de 4 bytes (v1): maxBytes queda como estaba.
  void (*limits)(uint32_t maxStringBytes, bool hasMaxBytes, uint32_t maxBytes);
  void (*disconnected)();
  void (*connected)();  // despues de emitterAttach: cliente nuevo autenticado
  // HOOKS_ADD (v3): contesta con un HOOKS_RESULT del mismo reqId por emitterQueueReply.
  void (*hooksAdd)(uint32_t reqId, std::vector<std::string> lines);
  // Memoria (fase 5, 0x86-0x8B): ya parseado, con cmd.gen = emitterClientGen(). nullptr = se ignora. Mal formado corta la conexion.
  void (*mem)(const MemCmd&);
  // Intervencion (fase 7, 0x8C-0x95): ya parseado (0x93 admite hasta 4 MiB + 64 KiB, el resto 64 KiB). Mal formado corta.
  // nullptr = REPLY_STATUS 2 (no soportado) por emitterQueueReply. Si no, el que lo atiende contesta siempre.
  void (*iv)(const IvCmd&);
  // API (fase 9): CALL (0x97) ya parseado (<= 64 KiB). nullptr = el servidor contesta REPLY_STATUS 2 (no soportado). Mal formado corta.
  // CLASS_METHODS (0x98) llega por `mem` como MemCmd{type 0x98, reqId, gen, classSig, flags = ApiCmd.flags}; sin `mem`, status 2.
  void (*call)(const ApiCmd&);
  // Estado en vivo (0x9F-0xA0): ya parseado. nullptr = el servidor contesta REPLY_STATUS 2 (no soportado). Mal formado corta.
  void (*state)(const StateCmd&);
};

// Abre el socket abstracto @inspector.<pid> (CLOEXEC). -1 si falla.
int serverListen(int pid);

// Un cliente a la vez: SO_PEERCRED uid == allowedUid o 0 (si no, cierra); lee comandos 0x81-0x8B. No retorna.
void serverLoop(int listenFd, int allowedUid, const ServerHooks& h);

// Payload de CMD_FILTERS: u16 n, str x n (include), u16 m, str x m (exclude). false si esta mal formado.
bool parseFilters(const uint8_t* p, size_t n, std::vector<std::string>& include, std::vector<std::string>& exclude);

// Payload de CMD_LIMITS: u32 maxStringBytes (v1, 4 bytes) [+ u32 maxBytes (v2, 8 bytes)]. false si es otro largo.
bool parseLimits(const uint8_t* p, size_t n, uint32_t& maxStringBytes, bool& hasMaxBytes, uint32_t& maxBytes);

// Payload de CMD_HOOKS_ADD: u32 reqId, u16 n, str x n (lineas de la gramatica de ganchos). false si esta mal formado;
// n > 64 se acepta aqui (el agente responde status 1).
bool parseHooksAdd(const uint8_t* p, size_t n, uint32_t& reqId, std::vector<std::string>& lines);

#ifdef INSPECTOR_TESTING
// Solo tests: lee comandos de fd hasta EOF o trama invalida (el cuerpo de serverLoop sin socket de escucha).
void serverReadCommandsForTest(int fd, const ServerHooks& h);
#endif

}  // namespace insp
