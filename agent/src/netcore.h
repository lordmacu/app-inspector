#pragma once
#include <cstddef>
#include <cstdint>
#include <memory>
#include <optional>
#include <string>
#include <string_view>
#include <unordered_map>
#include <vector>

#include "httpsniff.h"
#include "netserve.h"

namespace insp {

// Estado puro de las reglas de red (fase 7, Task 5): reglas, una entrada por conexion (objId) con su sniffer y su respuesta
// preparada, y las decisiones (servir / IV_EVENT). Sin JNI ni locks: ivnet.cpp lo protege con un mutex y aporta la
// identidad real de la conexion (`tag` = weak ref; la comparacion la hace ivnet, aqui solo se guarda).
struct NetRule {
  uint16_t id = 0;
  std::string method, pattern;   // method vacio = cualquiera
  bool once = false;
  std::vector<uint8_t> body;     // respuesta HTTP/1.1 completa
};

struct NetEvent {
  uint8_t kind;   // IV_EVENT.tipo: 3 servida, 8 no aplicada
  uint16_t rule;
  uint64_t objId;
  std::string detail;
};

class NetCore {
 public:
  static constexpr size_t kMaxRules = 64, kMaxConns = 256;
  static constexpr size_t kMaxRuleBytes = 16u << 20;    // suma de los cuerpos de todas las reglas
  static constexpr size_t kMaxServedBytes = 32u << 20;  // suma de las respuestas preparadas sin terminar
  static constexpr size_t kMaxDetail = 1024;

  // 0 ok (reemplaza la del mismo id), 5 tope de reglas o de bytes, 6 cuerpo que no empieza con "HTTP/1.".
  uint8_t setRule(NetRule r, std::string& msg);
  bool clearRule(uint16_t id);
  // Reglas y conexiones fuera; los tags de las conexiones pasan a released() (ivnet suelta las weak refs).
  void clearAll();
  size_t rules() const { return rules_.size(); }
  bool active() const { return !rules_.empty() || !conns_.empty(); }
  bool mayMatchHost(std::string_view hostPort) const;

  // --- conexiones ---
  // tag de la conexion objId (nullptr si no se sigue).
  void* tag(uint64_t objId) const;
  // Conexion nueva (o el tag anterior murio): entrada limpia con este tag. false si no hay lugar (no se sigue).
  bool track(uint64_t objId, void* tag, bool tls, bool nio);
  // Dos conexiones vivas con el mismo objId: no se sirve nada mas por esta entrada (un 8 por entrada en `out`).
  void markAmbiguous(uint64_t objId, std::vector<NetEvent>& out);
  // Escritura perdida (HOOK descartado o bytes ilegibles): el sniffer ya no sabe donde esta; no se aplican reglas.
  void markUnsafe(uint64_t objId);
  void markAllUnsafe();   // no se sabe que conexion perdio la escritura
  // Bytes en claro escritos por la app. Empareja cada peticion completa con las reglas; eventos 8 en `out`.
  void onWrite(uint64_t objId, const uint8_t* p, size_t n, std::vector<NetEvent>& out);

  struct ReadOut {
    int n = 0;            // > 0 bytes en dst, -1 fin (para siempre), 0 si cap <= 0
    bool first = false;   // primer trozo de esta respuesta: emitir IV_EVENT 3 (`event`)
    NetEvent event{};
  };
  // Lectura de la app (entrada de read([BII)I). false = lectura real. Con true, `dst` (cap bytes) tiene el trozo.
  bool onRead(uint64_t objId, uint8_t* dst, int cap, ReadOut& out);
  // ForceEarlyReturn fallo tras onRead: se abandona la respuesta (lecturas reales desde aqui).
  void dropServed(uint64_t objId);
  // Restante de la respuesta preparada de objId (0 si no hay): ivnet dimensiona el bufer temporal.
  size_t servedLeft(uint64_t objId) const;

  // Sin reglas: se sueltan las conexiones que no estan sirviendo (sus tags a released()).
  void sweepIdle();
  std::vector<void*>& released() { return released_; }
  size_t conns() const { return conns_.size(); }

 private:
  struct Conn {
    void* tag = nullptr;
    HttpReqSniffer sn;
    bool tls = false, nio = false, unsafe = false, ambiguous = false, dead = false, announced = false;
    std::optional<ServedResponse> served;
    NetEvent ev{};   // el IV_EVENT 3 de la respuesta en curso
    uint64_t seq = 0;
  };
  const NetRule* match(const SniffedRequest& r) const;
  void drop(std::unordered_map<uint64_t, Conn>::iterator it);
  bool makeRoom();

  std::vector<NetRule> rules_;
  size_t ruleBytes_ = 0, servedBytes_ = 0;
  uint64_t seq_ = 0;
  std::unordered_map<uint64_t, Conn> conns_;
  std::vector<void*> released_;
};

}  // namespace insp
