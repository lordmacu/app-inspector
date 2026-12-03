#include "nettls.h"
#include "wire.h"

namespace insp {

void buildNativeTlsFrame(std::vector<uint8_t>& out, uint64_t ts, uint32_t tid, uint16_t hookId, bool outgoing,
                         uint64_t connId, const uint8_t* p, size_t n, size_t maxBytes) {
  WireWriter w(out);
  w.begin(MSG_HOOK); w.u64(ts); w.u32(tid); w.u16(hookId); w.u8(outgoing ? 0 : 1);
  w.u64(connId); w.u8(1);
  w.valueBytes(p, n, maxBytes);
  w.end();
}

}  // namespace insp
