#include "memwire.h"

#include <algorithm>

#include "emitter.h"

namespace insp {

namespace {
struct Rd {
  const uint8_t* p;
  size_t n, off = 0;
  bool u8(uint8_t& v) { if (off + 1 > n) return false; v = p[off++]; return true; }
  bool u16(uint16_t& v) { if (off + 2 > n) return false; v = static_cast<uint16_t>(p[off] | p[off + 1] << 8); off += 2; return true; }
  bool u32(uint32_t& v) {
    if (off + 4 > n) return false;
    v = p[off] | p[off + 1] << 8 | p[off + 2] << 16 | static_cast<uint32_t>(p[off + 3]) << 24;
    off += 4;
    return true;
  }
  bool u64(uint64_t& v) { uint32_t a, b; if (!u32(a) || !u32(b)) return false; v = a | static_cast<uint64_t>(b) << 32; return true; }
  bool str(std::string& s, size_t max) {
    uint32_t len;
    if (!u32(len) || len > max || len > n - off) return false;
    s.assign(reinterpret_cast<const char*>(p + off), len);
    off += len;
    return true;
  }
};
constexpr size_t kMaxSig = 4096;
}  // namespace

bool parseMemCmd(uint8_t type, const uint8_t* p, size_t n, MemCmd& out) {
  out = MemCmd{};
  out.type = type;
  Rd r{p, n};
  if (!r.u32(out.reqId) || out.reqId == 0) return false;
  bool ok = false;
  switch (type) {
    case CMD_HEAP_HISTO: ok = r.u16(out.top); break;
    case CMD_HEAP_FIND:
      ok = r.str(out.classSig, kMaxSig) && r.u32(out.max) && r.u8(out.flags) && r.u32(out.hash);
      if (ok && (out.flags & FIND_TEXT)) {
        uint32_t len = 0;
        ok = r.u8(out.where) && r.u8(out.mode) && r.u32(len) && len >= 1 && len <= kMaxTextPattern && len <= n - r.off;
        if (ok) { out.pattern.assign(reinterpret_cast<const char*>(p + r.off), len); r.off += len; }
      }
      break;
    case CMD_OBJ_OPEN: ok = r.u64(out.handle) && r.u32(out.index) && r.u32(out.from); break;
    case CMD_OBJ_REFERRERS: { uint16_t m = 0; ok = r.u64(out.handle) && r.u16(m); out.max = m; break; }
    case CMD_ALLOC_START: ok = r.u32(out.sampleEvery) && r.u32(out.maxMs); break;
    case CMD_ALLOC_STOP: ok = true; break;
    case CMD_MODULES: ok = true; break;
    case CMD_NATIVE_READ: ok = r.u64(out.handle) && r.u32(out.max); break;  // handle = direccion, max = largo
    case CMD_HANDLE_READ: ok = r.u64(out.handle) && r.u32(out.from) && r.u32(out.max); break;  // from = offset, max = len
    case CMD_NATIVE_FIND: {
      uint16_t m = 0, len = 0;
      ok = r.u16(m) && r.str(out.classSig, 128) && r.u16(len) && len >= 1 && len <= kMaxTextPattern && len <= n - r.off;  // classSig = modulo
      if (ok) { out.max = m; out.pattern.assign(reinterpret_cast<const char*>(p + r.off), len); r.off += len; }
      // cola opcional posicional (cliente viejo = sin ella): u64 from, u64 to, u64 after
      if (ok && r.off < n) ok = r.u64(out.addrFrom);
      if (ok && r.off < n) ok = r.u64(out.addrTo);
      if (ok && r.off < n) ok = r.u64(out.addrAfter);
      break;
    }
    case CMD_NATIVE_HOOK_SET: {  // classSig = modulo, pattern = loc, top = maxHits, dumpSpec
      uint16_t mh = 0;
      ok = r.str(out.classSig, kMaxSig) && r.str(out.pattern, kMaxSig) && r.u16(mh) && r.str(out.dumpSpec, kMaxSig);
      if (ok && r.off < n) ok = r.u8(out.hw);   // byte final opcional (--hw); ausente = 0 = inline (cliente viejo)
      if (ok && r.off < n) ok = r.u8(out.all);  // byte final opcional (--all, tras hw); ausente = 0 = un solo modulo
      out.top = mh;
      break;
    }
    case CMD_NATIVE_HOOK_CLEAR: ok = r.u16(out.top); break;  // top = id (0xFFFF = todos)
    case CMD_NATIVE_HOOK_LIST: ok = true; break;
    case CMD_CLASSES: {  // mode (0 interfaz, 1 retorno, 2 asignable a clase o interfaz, 3 declara el metodo, 4 anotado, 5 todas las inApp, 6 subcadena del nombre VM-wide), inApp, from, limit, query (nombre de interfaz o retorno JNI)
      uint8_t mode = 0, inApp = 0;
      uint16_t lim = 0;
      ok = r.u8(mode) && r.u8(inApp) && r.u32(out.from) && r.u16(lim) && r.str(out.classSig, kMaxSig) && mode <= 6;  // 6 = MODE_NAME (apiclasses.h; no se incluye por ser test de host)
      out.mode = mode;
      out.all = inApp;
      out.max = lim;
      break;
    }
    case CMD_CLASS_DUMP:  // byte final opcional: formato (0 = dex, 1 = listing); ausente = 0 (cliente viejo); se guarda en out.all
      ok = r.str(out.classSig, kMaxSig) && !out.classSig.empty();
      if (ok && r.off < n) ok = r.u8(out.all) && out.all <= 1;
      break;
    case CMD_DEX_SCAN: {  // max = tope de dex (1..64), all = flags bit0, addrFrom/addrTo
      uint16_t m = 0;
      uint8_t fl = 0;
      ok = r.u16(m) && r.u8(fl) && r.u64(out.addrFrom) && r.u64(out.addrTo) && m >= 1 && m <= 64;
      out.max = m;
      out.all = fl & 1;
      break;
    }
    case CMD_PIN: ok = r.u8(out.flags) && r.u64(out.handle) && out.flags >= 1 && out.flags <= 3 && (out.flags == 3 || out.handle != 0); break;
    default: break;
  }
  return ok && r.off == n;
}

void writeReplyStatus(WireWriter& w, uint32_t reqId, uint8_t status, uint32_t count, uint64_t pauseNs, std::string_view msg, uint32_t cursor) {
  w.begin(MSG_REPLY_STATUS); w.u32(reqId); w.u8(status); w.u32(count); w.u64(pauseNs); w.str(msg);
  if (cursor) w.u32(cursor);
  w.end();
}

void writeAgentCaps(WireWriter& w, uint32_t bits) { w.begin(MSG_AGENT_CAPS); w.u32(bits); w.end(); }

void beginHeapObject(WireWriter& w, uint32_t reqId, uint64_t handle, std::string_view sig, uint32_t hash, uint64_t size,
                     uint32_t arrayLen, uint32_t from, uint16_t nFields) {
  w.begin(MSG_HEAP_OBJECT); w.u32(reqId); w.u64(handle); w.str(sig); w.u32(hash); w.u64(size); w.u32(arrayLen);
  w.u32(from); w.u16(nFields);
}

void writeFieldOwners(WireWriter& w, const std::vector<std::string>& ownerPerField) {
  std::vector<std::string> table;
  std::vector<uint16_t> idx;
  for (const std::string& o : ownerPerField) {
    size_t i = std::find(table.begin(), table.end(), o) - table.begin();
    if (i == table.size()) table.push_back(o);
    idx.push_back(static_cast<uint16_t>(i));
  }
  w.u16(static_cast<uint16_t>(table.size()));
  for (const std::string& s : table) w.str(s);
  for (uint16_t i : idx) w.u16(i);
}

void writeAllocStats(WireWriter& w, uint32_t reqId, uint8_t status, uint64_t durationNs, uint32_t sampleEvery,
                     uint64_t totalCount, uint64_t totalBytes, uint64_t sampled, uint64_t lost,
                     const std::vector<MemRow>& classes, const std::vector<MemSite>& sites) {
  w.begin(MSG_ALLOC_STATS); w.u32(reqId); w.u8(status); w.u64(durationNs); w.u32(sampleEvery); w.u64(totalCount);
  w.u64(totalBytes); w.u64(sampled); w.u64(lost);
  // Ademas de los topes de u16/u8, la trama entera cabe en kMemReplyMaxBytes (emitterReply rechaza una mayor).
  size_t room = kMemReplyMaxBytes - 128;  // cabecera fija + holgura
  size_t nc = 0, ns = 0;
  for (; nc < std::min<size_t>(classes.size(), 0xFFFF); nc++) {
    size_t sz = 4 + classes[nc].sig.size() + 16;
    if (sz > room) break;
    room -= sz;
  }
  std::vector<size_t> nfs;
  for (; ns < std::min<size_t>(sites.size(), 0xFFFF); ns++) {
    size_t sz = 4 + sites[ns].sig.size() + 16 + 1, nf = 0;
    for (; nf < std::min<size_t>(sites[ns].frames.size(), 0xFF); nf++) {
      size_t fz = 4 + sites[ns].frames[nf].cls.size() + 4 + sites[ns].frames[nf].method.size() + 4 + 4;
      if (sz + fz > room) break;
      sz += fz;
    }
    if (sz > room) break;
    room -= sz;
    nfs.push_back(nf);
  }
  ns = nfs.size();
  w.u16(static_cast<uint16_t>(nc));
  for (size_t i = 0; i < nc; i++) { w.str(classes[i].sig); w.u64(classes[i].count); w.u64(classes[i].bytes); }
  w.u16(static_cast<uint16_t>(ns));
  for (size_t i = 0; i < ns; i++) {
    const MemSite& s = sites[i];
    w.str(s.sig); w.u64(s.count); w.u64(s.bytes); w.u8(static_cast<uint8_t>(nfs[i]));
    for (size_t j = 0; j < nfs[i]; j++) { w.str(s.frames[j].cls); w.str(s.frames[j].method); w.i32(s.frames[j].line); w.i32(s.frames[j].pc); }
  }
  w.end();
}

// --- CopyWriter ---

CopyWriter::CopyWriter(std::vector<uint8_t>& out, size_t cap) : out_(out), cap_(cap), base_(out.size()), w_(out) {}

void CopyWriter::settle() {
  if (rootOpen_) {  // el value raiz ya esta escrito: si se paso del tope no hay copia
    rootOpen_ = false;
    if (out_.size() - base_ + 2 > cap_) rootBad_ = true;  // +2: nNodos
  }
  if (fieldMark_ != SIZE_MAX) {
    if (out_.size() - base_ > cap_) { out_.resize(fieldMark_); fields_--; cut_ = true; }
    fieldMark_ = SIZE_MAX;
  }
}

WireWriter* CopyWriter::root(std::string_view step, uint16_t child) {
  if (!fits(1 + 1 + 4 + step.size() + 2 + 1 + 2)) return nullptr;  // +2: nNodos
  w_.u8(1); w_.u8(0); w_.str(step); w_.u16(child);
  rootOpen_ = true;
  return &w_;
}

void CopyWriter::beginNodes() {
  settle();
  nodesAt_ = out_.size();
  w_.u16(0);
}

bool CopyWriter::node(std::string_view sig, uint32_t hash, uint32_t arrayLen, uint16_t nFields) {
  settle();
  if (inNode_) endNode(fields_);
  if (rootBad_ || !nodesAt_ || nodes_ == 0xFFFF || !fits(4 + sig.size() + 4 + 4 + 2)) { cut_ = true; return false; }
  w_.str(sig); w_.u32(hash); w_.u32(arrayLen);
  fieldsAt_ = out_.size();
  w_.u16(nFields);
  inNode_ = true;
  fields_ = 0;
  nodes_++;
  return true;
}

WireWriter* CopyWriter::field(std::string_view name, std::string_view type, uint16_t child) {
  settle();
  if (!inNode_) return nullptr;
  if (!fits(4 + name.size() + 4 + type.size() + 2 + 1)) { cut_ = true; return nullptr; }
  fieldMark_ = out_.size();
  w_.str(name); w_.str(type); w_.u16(child);
  fields_++;
  return &w_;
}

void CopyWriter::endNode(uint16_t) {
  settle();
  if (!inNode_) return;
  out_[fieldsAt_] = static_cast<uint8_t>(fields_);
  out_[fieldsAt_ + 1] = static_cast<uint8_t>(fields_ >> 8);
  inNode_ = false;
}

size_t CopyWriter::finish(uint8_t flags, uint16_t) {
  settle();
  if (inNode_) endNode(fields_);
  if (!nodesAt_ && !rootBad_ && out_.size() > base_) beginNodes();  // copia sin nodos (raiz primitiva)
  if (rootBad_ || !nodesAt_) { out_.resize(base_); return 0; }
  out_[base_ + 1] = flags | (cut_ ? kCopyCut : 0);
  out_[nodesAt_] = static_cast<uint8_t>(nodes_);
  out_[nodesAt_ + 1] = static_cast<uint8_t>(nodes_ >> 8);
  return out_.size() - base_;
}

}  // namespace insp
