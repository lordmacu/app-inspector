#include "ivwire.h"

#include <cstring>

namespace insp {
namespace {

struct Rd {
  const uint8_t* p; size_t n; size_t off;
  bool have(size_t k) const { return n - off >= k; }
  template <class T> bool num(T& v) {
    if (!have(sizeof(T))) return false;
    uint64_t x = 0;
    for (size_t i = 0; i < sizeof(T); i++) x |= (uint64_t)p[off + i] << (8 * i);
    off += sizeof(T);
    v = (T)x;
    return true;
  }
  bool str(std::string& s) {
    uint32_t len;
    if (!num(len) || !have(len)) return false;
    s.assign((const char*)p + off, len);
    off += len;
    return true;
  }
};

// Clase boxed de java.lang <-> tipo primitivo interior.
bool boxMatches(const std::string& sig, uint8_t k) {
  static const struct { const char* sig; uint8_t kind; } kBox[] = {
      {"Ljava/lang/Integer;", IV_INT}, {"Ljava/lang/Long;", IV_LONG}, {"Ljava/lang/Float;", IV_FLOAT},
      {"Ljava/lang/Double;", IV_DOUBLE}, {"Ljava/lang/Boolean;", IV_BOOL}, {"Ljava/lang/Character;", IV_CHAR},
      {"Ljava/lang/Byte;", IV_BYTE}, {"Ljava/lang/Short;", IV_SHORT}};
  for (const auto& b : kBox) if (sig == b.sig) return b.kind == k;
  return false;
}

bool readValue(Rd& r, IValue& out, int depth) {
  uint8_t k;
  if (!r.num(k)) return false;
  IValue v;
  v.kind = k;
  switch (k) {
    case IV_NULL: break;
    case IV_INT: { int32_t x; if (!r.num(x)) return false; v.i = x; break; }
    case IV_LONG: { int64_t x; if (!r.num(x)) return false; v.i = x; break; }
    case IV_FLOAT: { uint32_t b; if (!r.num(b)) return false; float f; std::memcpy(&f, &b, 4); v.d = f; break; }
    case IV_DOUBLE: { uint64_t b; if (!r.num(b)) return false; std::memcpy(&v.d, &b, 8); break; }
    case IV_BOOL: { uint8_t x; if (!r.num(x) || x > 1) return false; v.i = x; break; }
    case IV_CHAR: { uint16_t x; if (!r.num(x)) return false; v.i = x; break; }
    case IV_BYTE: { int8_t x; if (!r.num(x)) return false; v.i = x; break; }
    case IV_SHORT: { int16_t x; if (!r.num(x)) return false; v.i = x; break; }
    case IV_STRING: if (!r.str(v.s)) return false; break;
    case IV_HANDLE: if (!r.num(v.handle)) return false; break;
    case IV_BOXED: {
      if (depth >= 1 || !r.str(v.boxSig)) return false;
      auto in = std::make_unique<IValue>();
      if (!readValue(r, *in, depth + 1) || in->kind < IV_INT || in->kind > IV_SHORT) return false;  // solo primitivos
      if (!boxMatches(v.boxSig, in->kind)) return false;       // la clase tiene que cuadrar con el primitivo
      v.boxed = std::move(in);
      break;
    }
    case IV_BYTES: {
      uint32_t n;
      if (!r.num(n) || n > kMaxLiteralArrayBytes || !r.have(n)) return false;
      v.bytes.assign(r.p + r.off, r.p + r.off + n);
      r.off += n;
      break;
    }
    case IV_INTS: case IV_LONGS: {
      uint32_t n;
      size_t sz = k == IV_INTS ? 4 : 8;
      if (!r.num(n) || n > kMaxLiteralArrayBytes / sz || !r.have(n * sz)) return false;
      for (uint32_t j = 0; j < n; j++) {
        if (k == IV_INTS) { int32_t x; r.num(x); v.nums.push_back(x); }
        else { int64_t x; r.num(x); v.nums.push_back(x); }
      }
      break;
    }
    case IV_STRINGS: {
      uint32_t n;
      if (!r.num(n) || n > kMaxLiteralArrayBytes / 4 || !r.have((size_t)n * 4)) return false;  // cada texto ocupa >= 4 bytes
      size_t total = 0;
      for (uint32_t j = 0; j < n; j++) {
        std::string t;
        if (!r.str(t)) return false;
        total += t.size();
        if (total > kMaxLiteralArrayBytes) return false;
        v.strs.push_back(std::move(t));
      }
      break;
    }
    default: return false;
  }
  out = std::move(v);
  return true;
}

}  // namespace

bool readIValue(const uint8_t* p, size_t n, size_t& off, IValue& out, int depth) {
  if (off > n) return false;
  Rd r{p, n, off};
  if (!readValue(r, out, depth)) return false;
  off = r.off;
  return true;
}

bool writeIValue(WireWriter& w, const IValue& v) {
  if (v.kind > IV_STRINGS) return false;
  if (v.kind == IV_BOXED && (!v.boxed || v.boxed->kind < IV_INT || v.boxed->kind > IV_SHORT || !boxMatches(v.boxSig, v.boxed->kind))) return false;
  w.u8(v.kind);
  switch (v.kind) {
    case IV_INT: w.i32((int32_t)v.i); break;
    case IV_LONG: w.i64(v.i); break;
    case IV_FLOAT: w.f32((float)v.d); break;
    case IV_DOUBLE: w.f64(v.d); break;
    case IV_BOOL: w.u8(v.i ? 1 : 0); break;
    case IV_CHAR: w.u16((uint16_t)v.i); break;
    case IV_BYTE: w.u8((uint8_t)v.i); break;
    case IV_SHORT: w.u16((uint16_t)v.i); break;
    case IV_STRING: w.str(v.s); break;
    case IV_HANDLE: w.u64(v.handle); break;
    case IV_BOXED: w.str(v.boxSig); return writeIValue(w, *v.boxed);
    case IV_BYTES: w.u32((uint32_t)v.bytes.size()); for (uint8_t b : v.bytes) w.u8(b); break;
    case IV_INTS: w.u32((uint32_t)v.nums.size()); for (int64_t x : v.nums) w.i32((int32_t)x); break;
    case IV_LONGS: w.u32((uint32_t)v.nums.size()); for (int64_t x : v.nums) w.i64(x); break;
    case IV_STRINGS: w.u32((uint32_t)v.strs.size()); for (const auto& t : v.strs) w.str(t); break;
    default: break;
  }
  return true;
}

size_t maxCommandBytes(uint8_t type) { return type == CMD_IV_NET_RULE_SET ? kMaxNetBody + kMaxIvCommand : kMaxIvCommand; }

bool parseIvCmd(uint8_t type, const uint8_t* p, size_t n, IvCmd& out) {
  if (!isIvCommand(type) || n > maxCommandBytes(type)) return false;
  IvCmd c;
  c.type = type;
  Rd r{p, n, 0};
  if (!r.num(c.reqId) || c.reqId == 0) return false;
  bool ok = true;
  switch (type) {
    case CMD_IV_BP_SET:
      ok = r.num(c.id) && r.str(c.classSig) && r.str(c.method) && r.str(c.sig) && r.num(c.line) && r.num(c.flags) &&
           r.num(c.timeoutMs) && r.str(c.cond) && c.flags <= 3;
      if (ok && r.off < n) {  // sufijo de accion (G3): u8 hasAction [+ u8 tipo + params]; un agente viejo no lo recibe
        uint8_t has = 0;
        ok = r.num(has);
        if (ok && has) {
          c.hasAction = true;
          ok = r.num(c.actionType) && c.actionType <= 1;
          if (ok && c.actionType == 0) ok = r.num(c.depth) && r.num(c.slot) && readValue(r, c.value, 0);  // set-local
          else if (ok) ok = readValue(r, c.value, 0);  // force-return
        }
      }
      break;
    case CMD_IV_BP_CLEAR: case CMD_IV_RULE_CLEAR: case CMD_IV_NET_RULE_CLEAR: ok = r.num(c.id); break;
    case CMD_IV_RESUME: ok = r.num(c.parkId) && r.num(c.mode) && c.mode <= 4; break;
    case CMD_IV_INSPECT: ok = r.num(c.parkId) && r.num(c.depth); break;
    case CMD_IV_SET_LOCAL: ok = r.num(c.parkId) && r.num(c.depth) && r.num(c.slot) && readValue(r, c.value, 0); break;
    case CMD_IV_FORCE_RETURN: ok = r.num(c.parkId) && readValue(r, c.value, 0); break;
    case CMD_IV_RULE_SET:
      ok = r.num(c.id) && r.str(c.classSig) && r.str(c.method) && r.str(c.sig) && r.num(c.action) && r.num(c.argIndex) &&
           readValue(r, c.value, 0) && r.str(c.cond) && r.num(c.flags) && c.action <= 1 && c.flags <= 1;
      break;
    case CMD_IV_NET_RULE_SET: {
      uint32_t len = 0;
      ok = r.num(c.id) && r.str(c.httpMethod) && r.str(c.pattern) && r.num(c.flags) && c.flags <= 1 && r.num(len)
           && c.httpMethod.size() <= kMaxHttpMethod && c.pattern.size() <= kMaxNetPattern && len <= kMaxNetBody && r.have(len);
      if (ok) { c.body.assign(p + r.off, p + r.off + len); r.off += len; }
      break;
    }
    case CMD_IV_CLEAR_ALL: break;
  }
  if (!ok || r.off != n) return false;
  out = std::move(c);
  return true;
}

void writeIvEvent(WireWriter& w, uint64_t ts, uint32_t tid, uint8_t kind, uint16_t ruleId, uint64_t objId, std::string_view detail) {
  w.begin(MSG_IV_EVENT); w.u64(ts); w.u32(tid); w.u8(kind); w.u16(ruleId); w.u64(objId); w.str(detail); w.end();
}
void writeIvResumed(WireWriter& w, uint32_t parkId, uint8_t reason, uint64_t pauseNs) {
  w.begin(MSG_IV_RESUMED); w.u32(parkId); w.u8(reason); w.u64(pauseNs); w.end();
}
void beginIvParked(WireWriter& w, uint32_t parkId, uint16_t bpId, uint8_t reason, uint64_t ts, uint32_t tid, uint32_t timeoutMs,
                   uint64_t thisHandle, uint16_t nFrames) {
  w.begin(MSG_IV_PARKED); w.u32(parkId); w.u16(bpId); w.u8(reason); w.u64(ts); w.u32(tid); w.u32(timeoutMs); w.u64(thisHandle);
  w.u16(nFrames);
}
void writeIvFrameInfo(WireWriter& w, std::string_view cls, std::string_view method, std::string_view sig, int64_t location, int32_t line) {
  w.str(cls); w.str(method); w.str(sig); w.i64(location); w.i32(line);
}
void beginIvFrame(WireWriter& w, uint32_t reqId, uint32_t parkId, uint16_t depth, uint16_t nLocals) {
  w.begin(MSG_IV_FRAME); w.u32(reqId); w.u32(parkId); w.u16(depth); w.u16(nLocals);
}
void writeLocalHead(WireWriter& w, const LocalOut& l) { w.str(l.name); w.str(l.sig); w.u16(l.slot); w.u64(l.handle); }

}  // namespace insp
