#pragma once
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <deque>
#include <vector>

namespace insp {

// Piezas PURAS (sin syscalls, sin perf real ni /proc) del modo breakpoint-de-hardware de native-hook.

constexpr uint64_t kPerfSampleIp = 1ULL << 0;
constexpr uint64_t kPerfSampleTid = 1ULL << 1;
constexpr uint64_t kPerfSampleTime = 1ULL << 2;
constexpr uint64_t kPerfSampleRegsUser = 1ULL << 12;

// PERF_RECORD_LOST (type 2): cuerpo {u64 id, u64 lost}. Devuelve las muestras perdidas (0 si el cuerpo es corto).
constexpr uint32_t kPerfRecordLost = 2;
uint64_t parseLostRecord(const uint8_t* body, size_t n);

// Posicion del registro `reg` (0..32) entre los pedidos por `mask` (el kernel los entrega en orden de bit creciente).
size_t regIndexInMask(uint64_t mask, unsigned reg);

// Causa real de un rechazo al armar un watchpoint o gancho de hardware (mensaje en espanol con el remedio).
enum class HwRefusal { TableFull, CpuWatchpoints, CpuBreakpoints };
const char* hwRefusalMessage(HwRefusal why, bool watch);

// Tids de `current` que no estan en `known` (los hilos nuevos), en el orden de `current`.
std::vector<int> diffTids(const std::vector<int>& known, const std::vector<int>& current);

// Cantidad de registros que pide la mascara (popcount).
size_t sampleRegCount(uint64_t regMask);

struct ParsedSample {
  uint64_t ip;
  uint32_t tid;
  uint64_t time;         // PERF_SAMPLE_TIME (reloj de perf; solo comparable entre samples)
  const uint64_t* regs;  // apunta dentro de `rec` (popcount(regMask) valores); nullptr si abi == 0
};

// Parsea el cuerpo de un PERF_RECORD_SAMPLE con sample_type = IP | TID | TIME | REGS_USER: u64 ip, u32 pid, u32 tid, u64 time, u64 abi,
// y si abi != 0, popcount(regMask) x u64. false si el sample_type trae otros campos o el cuerpo esta truncado.
// `rec` debe estar alineado a 8 bytes (regs se lee como u64*).
bool parseSampleRecord(const uint8_t* rec, size_t recSize, uint64_t sampleType, uint64_t regMask, ParsedSample& out);

// Captura-en-retorno: entradas pendientes de un hilo (acotadas). Cada RET toma la entrada MAS RECIENTE con time < su time.
struct EntryRec { uint64_t time; std::vector<uint64_t> regs; };
constexpr size_t kMaxPendingEntries = 8;
inline void pushEntry(std::deque<EntryRec>& q, uint64_t time, std::vector<uint64_t> regs) {
  q.push_back({time, std::move(regs)});
  if (q.size() > kMaxPendingEntries) q.pop_front();
}
inline bool takeEntryFor(std::deque<EntryRec>& q, uint64_t retTime, EntryRec& out) {
  for (size_t i = q.size(); i-- > 0;)
    if (q[i].time < retTime) { out = std::move(q[i]); q.erase(q.begin() + static_cast<std::ptrdiff_t>(i)); return true; }
  return false;
}

// Lee los registros del ring buffer de datos entre `tail` y `head` (contadores crecientes; posicion = valor % dataSize).
// Cada registro = perf_event_header {u32 type, u16 misc, u16 size} + cuerpo; si cruza el final se copia a un buffer
// contiguo. Llama onRecord(uint32_t type, const uint8_t* body, size_t bodySize) (body alineado a 8). Devuelve cuantos
// registros entrego; un registro corrupto (size < 8 o mas alla de head) corta la lectura. `newTail` (opcional) recibe el
// tail a escribir de vuelta en data_tail.
template <typename F>
size_t readRing(const uint8_t* data, uint64_t dataSize, uint64_t tail, uint64_t head, F&& onRecord,
                uint64_t* newTail = nullptr) {
  size_t count = 0;
  std::vector<uint64_t> buf;
  while (dataSize != 0 && head - tail >= 8) {
    uint8_t hdr[8];
    for (int i = 0; i < 8; i++) hdr[i] = data[(tail + i) % dataSize];
    uint32_t type;
    uint16_t size;
    std::memcpy(&type, hdr, 4);
    std::memcpy(&size, hdr + 6, 2);
    if (size < 8 || size > head - tail) break;
    size_t body = size - 8;
    buf.assign((body + 7) / 8 + 1, 0);
    uint8_t* dst = reinterpret_cast<uint8_t*>(buf.data());
    uint64_t start = (tail + 8) % dataSize;
    size_t first = body;
    if (start + body > dataSize) first = static_cast<size_t>(dataSize - start);
    std::memcpy(dst, data + start, first);
    if (first < body) std::memcpy(dst + first, data, body - first);
    onRecord(type, dst, body);
    tail += size;
    count++;
  }
  if (newTail) *newTail = tail;
  return count;
}

}  // namespace insp
