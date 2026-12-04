#pragma once
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <mutex>
#include <string_view>
#include <vector>

#include "emitter.h"
#include "jvmti.h"
#include "memwire.h"

namespace insp {

// Casillero unico del hilo inspector-mem (spec §8b.1 punto 1): el hilo servidor deposita y el hilo de memoria toma.
// Con un pedido esperando o un trabajo en curso (entre take y done) tryPost devuelve false: el servidor responde
// "ocupado" (status 1) enseguida. Solo hilos del agente (nunca callbacks de la app).
class MemSlot {
 public:
  bool tryPost(MemCmd c) {
    std::lock_guard<std::mutex> g(mu_);
    if (has_ || busy_) return false;
    cmd_ = std::move(c);
    has_ = true;
    cv_.notify_one();
    return true;
  }
  // Espera hasta timeoutMs un pedido; true = hay trabajo en curso hasta done().
  bool take(MemCmd& out, int timeoutMs) {
    std::unique_lock<std::mutex> g(mu_);
    if (!cv_.wait_for(g, std::chrono::milliseconds(timeoutMs), [&] { return has_; })) return false;
    out = std::move(cmd_);
    has_ = false;
    busy_ = true;
    return true;
  }
  void done() {
    std::lock_guard<std::mutex> g(mu_);
    busy_ = false;
  }

 private:
  std::mutex mu_;
  std::condition_variable cv_;
  MemCmd cmd_;
  bool has_ = false, busy_ = false;
};

// Respuestas de UN pedido segun el contrato de emitterReply (emitter.h): al primer false no sale ninguna trama de datos
// mas de ese pedido (asi los pares HEAP_OBJECT + HEAP_REFS no se desparejan) y el cierre es REPLY_STATUS 5; el
// REPLY_STATUS final se reintenta cada 10 ms hasta que entra o cambia el cliente (emitterReply nunca bloquea).
class MemReply {
 public:
  using SendFn = bool (*)(uint64_t gen, const uint8_t* frame, size_t n) noexcept;
  using GenFn = uint64_t (*)() noexcept;
  using SleepFn = void (*)(int ms);
  static void sleepMs(int ms) { usleep(static_cast<useconds_t>(ms) * 1000); }

  MemReply(uint64_t gen, uint32_t reqId, SendFn send = emitterReply, GenFn curGen = emitterClientGen,
           SleepFn sleep = sleepMs)
      : gen_(gen), reqId_(reqId), send_(send), curGen_(curGen), sleep_(sleep) {}

  uint32_t reqId() const { return reqId_; }
  bool failed() const { return failed_; }

  // Trama de datos completa. false si no salio (esta o una anterior de este pedido).
  bool data(const std::vector<uint8_t>& frame) {
    if (failed_) return false;
    if (send_(gen_, frame.data(), frame.size())) return true;
    failed_ = true;
    return false;
  }

  // Cierre: REPLY_STATUS (5 si fallo una trama de datos). false si el cliente cambio antes de que entrara.
  bool status(uint8_t st, uint32_t count, uint64_t pauseNs, std::string_view msg, uint32_t cursor = 0) {
    if (failed_) { st = 5; msg = "respuesta truncada: la cola de respuestas está llena"; }
    std::vector<uint8_t> f;
    WireWriter w(f);
    writeReplyStatus(w, reqId_, st, count, pauseNs, msg, cursor);
    for (;;) {
      if (send_(gen_, f.data(), f.size())) return true;
      if (curGen_() != gen_) return false;
      sleep_(10);
    }
  }

  // Trama terminal de datos (HEAP_HISTO_RESULT, HEAP_REFS): si no entra, el pedido se cierra con REPLY_STATUS 5.
  void final(const std::vector<uint8_t>& frame) {
    if (!data(frame)) status(5, 0, 0, "");
  }

 private:
  uint64_t gen_;
  uint32_t reqId_;
  SendFn send_;
  GenFn curGen_;
  SleepFn sleep_;
  bool failed_ = false;
};

// Una vuelta del hilo de memoria: espera un pedido y, si un cliente se fue (clearFlag), borra sus handles ANTES de
// atender el pedido tomado. Si se borraran despues, un objeto que el cliente A dejo etiquetado le saldria al cliente B
// con el handle de A y quedaria sin tag enseguida: el siguiente open/refs de B daria "no existe" con el objeto vivo.
template <class Clear, class Run>
bool memServeOnce(MemSlot& slot, std::atomic<bool>& clearFlag, int timeoutMs, Clear&& clear, Run&& run) {
  MemCmd c;
  bool got = slot.take(c, timeoutMs);
  if (clearFlag.exchange(false)) clear();
  if (got) {
    run(c);
    slot.done();
  }
  return got;
}

// --- Hilo inspector-mem (memthread.cpp) ---
// Cuerpo del hilo (startAgentThread en VMInit). Atiende el casillero y, sin trabajo, borra los handles del cliente que
// se fue.
void JNICALL memThreadMain(jvmtiEnv* ti, JNIEnv* jni, void*);
// Hilo servidor: deposita el pedido (false = ocupado).
bool memPost(const MemCmd& c);
// Hilo servidor, al irse el cliente: el hilo de memoria borra los handles de objeto emitidos en cuanto este libre.
void memRequestClear();

}  // namespace insp
