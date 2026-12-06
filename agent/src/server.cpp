#include "server.h"

#include <errno.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <algorithm>
#include <cstddef>
#include <cstdio>
#include <cstring>

#include "emitter.h"

namespace insp {

namespace {

constexpr uint32_t kMaxCommand = 64 * 1024;

uint32_t rd32(const uint8_t* p) { return p[0] | p[1] << 8 | p[2] << 16 | static_cast<uint32_t>(p[3]) << 24; }

bool readFull(int fd, uint8_t* b, size_t n) {
  for (size_t off = 0; off < n;) {
    ssize_t k = read(fd, b + off, n - off);
    if (k < 0 && errno == EINTR) continue;
    if (k <= 0) return false;
    off += static_cast<size_t>(k);
  }
  return true;
}

bool readList(const uint8_t* p, size_t n, size_t& off, std::vector<std::string>& out) {
  if (off + 2 > n) return false;
  size_t count = p[off] | p[off + 1] << 8;
  off += 2;
  for (size_t i = 0; i < count; i++) {
    if (off + 4 > n) return false;
    size_t len = rd32(p + off);
    off += 4;
    if (len > n - off) return false;
    out.emplace_back(reinterpret_cast<const char*>(p + off), len);
    off += len;
  }
  return true;
}

// Un comando que el agente no puede atender igual termina en REPLY_STATUS (2 = no soportado, 6 = contenido invalido).
void replyStatus(uint32_t reqId, uint8_t status, const std::string& msg) {
  std::vector<uint8_t> f;
  WireWriter w(f);
  writeReplyStatus(w, reqId, status, 0, 0, msg);
  emitterReply(emitterClientGen(), f.data(), f.size());
}
void replyUnsupported(uint32_t reqId) { replyStatus(reqId, 2, "no soportado"); }

// Tope del payload (len - 1) por tipo: hay que conocerlo antes de leer el cuerpo.
size_t maxPayload(uint8_t type) {
  return isIvCommand(type) ? maxCommandBytes(type) : isApiCommand(type) ? maxApiCommandBytes(type) : kMaxCommand - 1;
}

// Lee comandos hasta EOF, error o trama invalida.
void readCommands(int fd, const ServerHooks& h) {
  std::vector<uint8_t> b;
  for (;;) {
    uint8_t hdr[4];
    if (!readFull(fd, hdr, 4)) return;
    uint32_t len = rd32(hdr);
    if (len < 1) return;
    uint8_t type;
    if (!readFull(fd, &type, 1)) return;
    // Tope por tipo: hay que conocer el tipo antes de decidir cuanto se lee.
    if (len - 1 > maxPayload(type)) return;
    b.resize(len);
    b[0] = type;
    if (len > 1 && !readFull(fd, b.data() + 1, len - 1)) return;
    switch (b[0]) {
      case 0x81: h.start(); break;
      case 0x82: h.stop(); break;
      case 0x83: {
        std::vector<std::string> inc, exc;
        if (!parseFilters(b.data() + 1, len - 1, inc, exc)) return;
        h.filters(std::move(inc), std::move(exc));
        break;
      }
      case 0x84: {
        uint32_t maxStr = 0, maxBytes = 0;
        bool hasMaxBytes = false;
        if (!parseLimits(b.data() + 1, len - 1, maxStr, hasMaxBytes, maxBytes)) return;
        h.limits(maxStr, hasMaxBytes, maxBytes);
        break;
      }
      case 0x85: {
        uint32_t reqId = 0;
        std::vector<std::string> lines;
        if (!parseHooksAdd(b.data() + 1, len - 1, reqId, lines)) return;
        h.hooksAdd(reqId, std::move(lines));
        break;
      }
      case CMD_HEAP_HISTO: case CMD_HEAP_FIND: case CMD_OBJ_OPEN: case CMD_OBJ_REFERRERS: case CMD_ALLOC_START:
      case CMD_ALLOC_STOP: case CMD_MODULES: case CMD_NATIVE_READ: case CMD_NATIVE_FIND:
      case CMD_NATIVE_HOOK_SET: case CMD_NATIVE_HOOK_CLEAR: case CMD_NATIVE_HOOK_LIST: case CMD_PIN: case CMD_HANDLE_READ:
      case CMD_CLASSES: case CMD_DEX_SCAN: {
        MemCmd cmd;
        if (!parseMemCmd(b[0], b.data() + 1, len - 1, cmd)) return;
        cmd.gen = emitterClientGen();
        if (h.mem) h.mem(cmd);
        break;
      }
      case CMD_IV_BP_SET: case CMD_IV_BP_CLEAR: case CMD_IV_RESUME: case CMD_IV_INSPECT: case CMD_IV_SET_LOCAL:
      case CMD_IV_RULE_SET: case CMD_IV_RULE_CLEAR: case CMD_IV_NET_RULE_SET: case CMD_IV_NET_RULE_CLEAR:
      case CMD_IV_CLEAR_ALL: {
        IvCmd cmd;
        if (!parseIvCmd(b[0], b.data() + 1, len - 1, cmd)) return;
        if (h.iv) {
          h.iv(cmd);
        } else {  // todo comando de intervencion termina en un REPLY_STATUS: agente sin intervencion = no soportado
          std::vector<uint8_t> f;
          WireWriter w(f);
          writeReplyStatus(w, cmd.reqId, 2, 0, 0, "no soportado: este agente no interviene");
          emitterQueueReply(f.data(), f.size());
        }
        break;
      }
      case CMD_CLASS_METHODS: {
        ApiCmd cmd;
        if (!parseApiCmd(b[0], b.data() + 1, len - 1, cmd)) return;
        if (!h.mem) { replyUnsupported(cmd.reqId); break; }
        MemCmd m;
        m.type = cmd.type; m.reqId = cmd.reqId; m.gen = emitterClientGen(); m.classSig = std::move(cmd.classSig); m.flags = cmd.flags;
        h.mem(m);
        break;
      }
      case CMD_CALL: {
        ApiCmd cmd;
        if (!parseApiCmd(b[0], b.data() + 1, len - 1, cmd)) return;
        cmd.gen = emitterClientGen();
        if (h.call) h.call(cmd); else replyUnsupported(cmd.reqId);
        break;
      }
      case CMD_STATE_WATCH: case CMD_STATE_UNWATCH: case CMD_STATE_FRAMEWORKS: {
        StateCmd c;
        if (!parseStateCmd(b[0], b.data() + 1, len - 1, c)) return;
        if (!c.bad.empty()) replyStatus(c.reqId, 6, c.bad);  // contenido invalido: se contesta y la conexion sigue
        else if (h.state) h.state(c); else replyUnsupported(c.reqId);
        break;
      }
      default: break;  // comando desconocido: se ignora
    }
    std::fill(b.begin(), b.end(), 0);  // el patron de un native-find no debe quedar en la memoria que el propio comando escanea
    if (b.capacity() > kMaxCommand) std::vector<uint8_t>().swap(b);  // no retener los 4 MiB de un 0x93
  }
}

}  // namespace

#ifdef INSPECTOR_TESTING
void serverReadCommandsForTest(int fd, const ServerHooks& h) { readCommands(fd, h); }
#endif

bool parseFilters(const uint8_t* p, size_t n, std::vector<std::string>& include, std::vector<std::string>& exclude) {
  size_t off = 0;
  include.clear();
  exclude.clear();
  return readList(p, n, off, include) && readList(p, n, off, exclude) && off == n;
}

bool parseLimits(const uint8_t* p, size_t n, uint32_t& maxStringBytes, bool& hasMaxBytes, uint32_t& maxBytes) {
  if (n != 4 && n != 8) return false;
  maxStringBytes = rd32(p);
  hasMaxBytes = n == 8;
  if (hasMaxBytes) maxBytes = rd32(p + 4);
  return true;
}

bool parseHooksAdd(const uint8_t* p, size_t n, uint32_t& reqId, std::vector<std::string>& lines) {
  lines.clear();
  if (n < 4) return false;
  reqId = rd32(p);
  size_t off = 4;
  return readList(p, n, off, lines) && off == n;
}

int serverListen(int pid) {
  int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  if (fd < 0) return -1;
  sockaddr_un a{};
  a.sun_family = AF_UNIX;
  int n = snprintf(a.sun_path + 1, sizeof a.sun_path - 1, "inspector.%d", pid);  // sun_path[0] = 0: abstracto
  socklen_t len = static_cast<socklen_t>(offsetof(sockaddr_un, sun_path) + 1 + n);
  if (bind(fd, reinterpret_cast<sockaddr*>(&a), len) != 0 || listen(fd, 1) != 0) { close(fd); return -1; }
  return fd;
}

void serverLoop(int listenFd, int allowedUid, const ServerHooks& h) {
  for (;;) {
    int c = accept4(listenFd, nullptr, nullptr, SOCK_CLOEXEC);
    if (c < 0) {
      if (errno != EINTR) usleep(100 * 1000);
      continue;
    }
    ucred cr{};
    socklen_t l = sizeof cr;
    if (getsockopt(c, SOL_SOCKET, SO_PEERCRED, &cr, &l) != 0 ||
        (cr.uid != static_cast<uid_t>(allowedUid) && cr.uid != 0)) {
      close(c);
      continue;
    }
    // Sin SO_SNDTIMEO: una pausa larga del Inspector no corta la sesion (el emisor deja de drenar y los rings
    // descartan contando); un cliente muerto da EOF/EPIPE y el shutdown de abajo destraba un envio en curso.
    emitterAttach(c);
    try {  // sin memoria en un comando: se corta este cliente, nunca se tumba la app
      h.connected();
      readCommands(c, h);
    } catch (...) {
    }
    shutdown(c, SHUT_RDWR);  // destraba un send en curso del emisor
    emitterDetach(c);
    try { h.disconnected(); } catch (...) {}
    close(c);
  }
}

}  // namespace insp
