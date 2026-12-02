#pragma once
#include <atomic>
#include <cstdint>
#include <vector>

#include <jni.h>
#include "jvmti.h"
#include "memwire.h"

namespace insp {

// Asignaciones muestreadas (fase 5, Task 4). La tabla la escriben los callbacks de VMObjectAlloc (cualquier hilo de la
// app): sin locks, sin memoria dinamica, nunca se libera. La corrida (allocRun) es de inspector-mem.
struct SiteKey {
  uint32_t classId = 0;
  jmethodID m[4] = {};
  int64_t loc[4] = {};
  uint8_t n = 0;
};

class AllocTable {  // 16 Ki sitios, direccionamiento abierto con CAS; una generacion por corrida
 public:
  static constexpr size_t kSlots = 16 * 1024;
  struct SiteRow { SiteKey key; uint64_t count, bytes; };
  struct ClassRow { uint32_t classId; uint64_t count, bytes; };
  struct Snapshot {
    uint32_t every = 0;
    uint64_t total = 0, totalBytes = 0, sampled = 0, lost = 0;
    std::vector<ClassRow> classes;  // por bytes (desc)
    std::vector<SiteRow> sites;     // por bytes (desc)
  };

  void begin(uint32_t sampleEvery);                     // nueva generacion (con el evento deshabilitado)
  bool sample() noexcept;                               // contador por hilo: true 1 de cada N
  void add(const SiteKey& k, uint64_t bytes) noexcept;  // sin locks; llena -> lost++
  void addTotal(uint64_t bytes) noexcept;               // todas las asignaciones
  void addLost() noexcept { lost_.fetch_add(1, std::memory_order_relaxed); }
  Snapshot snapshot() const;

 private:
  struct Slot {
    std::atomic<uint64_t> tag;  // (generacion << 2) | estado: 0 libre, 1 escribiendo, 2 listo
    SiteKey key;
    std::atomic<uint64_t> count, bytes;
  };
  Slot* slots_ = nullptr;  // calloc (paginas en cero perezosas); nunca se libera
  // Cada grupo en su linea de cache: total/bytes reciben fetch_add de todos los hilos en cada asignacion y gen_/every_ se
  // leen en cada callback (sin esto, false sharing).
  alignas(64) std::atomic<uint64_t> gen_{0};
  std::atomic<uint32_t> every_{1};
  alignas(64) std::atomic<uint64_t> total_{0}, totalBytes_{0};
  alignas(64) std::atomic<uint64_t> sampled_{0}, lost_{0};
};

AllocTable& allocTable();  // la del proceso

// Callback de VMObjectAlloc (registrado siempre, habilitado solo durante una corrida).
void JNICALL onVMObjectAlloc(jvmtiEnv*, JNIEnv*, jthread, jobject, jclass klass, jlong size);
// Tope de la ventana de muestreo (spec 8b.1: 60 s), aplicado a maxMs aunque el cliente pida mas.
constexpr uint32_t kAllocMaxMs = 60'000;
inline uint32_t allocClampMs(uint32_t ms) { return ms < kAllocMaxMs ? ms : kAllocMaxMs; }
// El hilo actual (inspector-mem) no se cuenta ni se muestrea.
void allocIgnoreThisThread();
// El agente tiene can_generate_vm_object_alloc_events (agent.cpp, Agent_OnLoad).
void allocSetAvailable(bool);

// inspector-mem: corre una corrida completa (ALLOC_START): REPLY_STATUS al empezar, ALLOC_STATS al terminar (STOP,
// maxMs). Si el cliente se va no manda nada.
void allocRun(jvmtiEnv*, JNIEnv*, const MemCmd&);
// Hilo servidor: ALLOC_STOP. true = es de la conexion que corre; la corrida responde el REPLY_STATUS tras sus ALLOC_STATS.
bool allocStopRequest(uint64_t gen, uint32_t reqId);

}  // namespace insp
