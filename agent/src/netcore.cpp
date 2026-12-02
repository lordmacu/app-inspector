#include "netcore.h"

#include <algorithm>

#include "urlpattern.h"

namespace insp {

namespace {

std::string cut(std::string s) {
  if (s.size() > NetCore::kMaxDetail) s.resize(NetCore::kMaxDetail);
  return s;
}

}  // namespace

uint8_t NetCore::setRule(NetRule r, std::string& msg) {
  static constexpr std::string_view kHttp = "HTTP/1.";
  if (r.body.size() < kHttp.size() || !std::equal(kHttp.begin(), kHttp.end(), r.body.begin())) {
    msg = "la respuesta no empieza con HTTP/1.";
    return 6;
  }
  auto it = std::find_if(rules_.begin(), rules_.end(), [&](const NetRule& o) { return o.id == r.id; });
  size_t old = it == rules_.end() ? 0 : it->body.size();
  if ((it == rules_.end() && rules_.size() >= kMaxRules) || ruleBytes_ - old + r.body.size() > kMaxRuleBytes) {
    msg = "tope de reglas de red";
    return 5;
  }
  ruleBytes_ = ruleBytes_ - old + r.body.size();
  if (it != rules_.end()) *it = std::move(r);
  else rules_.push_back(std::move(r));
  return 0;
}

bool NetCore::clearRule(uint16_t id) {
  auto it = std::find_if(rules_.begin(), rules_.end(), [&](const NetRule& o) { return o.id == id; });
  if (it == rules_.end()) return false;
  ruleBytes_ -= it->body.size();
  rules_.erase(it);
  if (rules_.empty()) sweepIdle();
  return true;
}

void NetCore::clearAll() {
  rules_.clear();
  ruleBytes_ = 0;
  for (auto& [id, c] : conns_) if (c.tag) released_.push_back(c.tag);
  conns_.clear();
  servedBytes_ = 0;
}

bool NetCore::mayMatchHost(std::string_view hostPort) const {
  for (const NetRule& r : rules_) if (patternMayMatchHost(r.pattern, hostPort)) return true;
  return false;
}

void* NetCore::tag(uint64_t objId) const {
  auto it = conns_.find(objId);
  return it == conns_.end() ? nullptr : it->second.tag;
}

void NetCore::drop(std::unordered_map<uint64_t, Conn>::iterator it) {
  if (it->second.tag) released_.push_back(it->second.tag);
  if (it->second.served && !it->second.served->done()) servedBytes_ -= it->second.served->size();
  conns_.erase(it);
}

// Lugar para una conexion mas: primero la mas vieja que no esta sirviendo; si todas sirven, no hay lugar.
bool NetCore::makeRoom() {
  if (conns_.size() < kMaxConns) return true;
  auto victim = conns_.end();
  for (auto it = conns_.begin(); it != conns_.end(); ++it) {
    if (it->second.served && !it->second.served->done()) continue;
    if (victim == conns_.end() || it->second.seq < victim->second.seq) victim = it;
  }
  if (victim == conns_.end()) return false;
  drop(victim);
  return true;
}

bool NetCore::track(uint64_t objId, void* tag, bool tls, bool nio) {
  auto it = conns_.find(objId);
  if (it != conns_.end()) drop(it);
  if (!makeRoom()) return false;
  Conn& c = conns_[objId];
  c.tag = tag;
  c.tls = tls;
  c.nio = nio;
  c.seq = ++seq_;
  return true;
}

void NetCore::markAmbiguous(uint64_t objId, std::vector<NetEvent>& out) {
  auto it = conns_.find(objId);
  if (it == conns_.end() || it->second.ambiguous) return;
  it->second.ambiguous = true;
  out.push_back({8, 0, objId, "conexion ambigua: dos conexiones vivas con el mismo objId"});
}

void NetCore::markUnsafe(uint64_t objId) {
  auto it = conns_.find(objId);
  if (it != conns_.end()) it->second.unsafe = true;
}

void NetCore::markAllUnsafe() {
  for (auto& kv : conns_) kv.second.unsafe = true;
}

const NetRule* NetCore::match(const SniffedRequest& r) const {
  for (const NetRule& rule : rules_)
    if ((rule.method.empty() || rule.method == r.method) && urlMatches(rule.pattern, r.url)) return &rule;
  return nullptr;
}

void NetCore::onWrite(uint64_t objId, const uint8_t* p, size_t n, std::vector<NetEvent>& out) {
  auto it = conns_.find(objId);
  if (it == conns_.end()) return;
  Conn& c = it->second;
  c.sn.feedWrite(p, n, c.tls);
  while (auto req = c.sn.takeRequest()) {
    const NetRule* rule = match(*req);
    if (!rule) continue;
    const char* why = nullptr;
    if (c.nio) why = "conexion NIO: no modificable";
    else if (req->tunnelOrUpgrade) why = "tunel o Upgrade: no modificable";
    else if (c.ambiguous) why = "conexion ambigua: dos conexiones vivas con el mismo objId";
    else if (c.unsafe) why = "conexion insegura: se perdio una escritura";
    else if (c.sn.pipelined()) why = "peticiones encadenadas (pipelining)";
    else if (req->expectContinue) why = "Expect: 100-continue";
    else if (c.dead || c.served) why = "la conexion ya tiene una respuesta falsa";
    else if (servedBytes_ + rule->body.size() > kMaxServedBytes) why = "tope de memoria de respuestas falsas";
    if (why) {
      out.push_back({8, rule->id, objId, cut(std::string(why) + ": " + req->url)});
      continue;
    }
    c.served.emplace(rule->body);
    servedBytes_ += rule->body.size();
    c.ev = {3, rule->id, objId, cut(req->url + " <- regla " + std::to_string(rule->id) + " " +
                                    (rule->method.empty() ? "*" : rule->method) + " " + rule->pattern)};
    c.announced = false;
    if (rule->once) clearRule(rule->id);   // puede barrer conexiones ociosas, nunca esta (sirve)
    return;   // lo que siga en este bloque ya es pipelining: la proxima peticion lo vera
  }
}

bool NetCore::onRead(uint64_t objId, uint8_t* dst, int cap, ReadOut& out) {
  auto it = conns_.find(objId);
  if (it == conns_.end()) return false;
  Conn& c = it->second;
  c.sn.noteResponseStarted();
  if (c.dead) {
    out.n = cap > 0 ? -1 : 0;
    if (out.n < 0 && rules_.empty()) drop(it);   // fin entregado y sin reglas: el gancho vuelve a no hacer nada
    return true;
  }
  if (!c.served) return false;
  out.n = c.served->next(dst, cap);
  if (!c.announced) { out.first = true; out.event = c.ev; c.announced = true; }
  if (c.served->done()) {   // agotada: se libera el cuerpo; la conexion da fin para siempre
    servedBytes_ -= c.served->size();
    c.served.reset();
    c.dead = true;
  }
  return true;
}

void NetCore::dropServed(uint64_t objId) {
  auto it = conns_.find(objId);
  if (it == conns_.end()) return;
  Conn& c = it->second;
  if (c.served && !c.served->done()) servedBytes_ -= c.served->size();
  c.served.reset();
  c.dead = false;
  c.unsafe = true;
}

size_t NetCore::servedLeft(uint64_t objId) const {
  auto it = conns_.find(objId);
  if (it == conns_.end() || !it->second.served) return 0;
  return it->second.served->size();   // cota: el total (el bufer temporal no pasa de ahi)
}

void NetCore::sweepIdle() {
  for (auto it = conns_.begin(); it != conns_.end();) {
    auto next = std::next(it);
    if (!it->second.served && !it->second.dead) drop(it);
    it = next;
  }
}

}  // namespace insp
