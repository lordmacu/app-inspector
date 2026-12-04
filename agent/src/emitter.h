#pragma once
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <string>
#include <string_view>
#include <unordered_set>
#include <vector>
#include "sig.h"
#include "wire.h"

namespace insp {

// Dos canales con presupuestos propios (rings por hilo y backlog sin cliente): la traza (ENTER/EXIT/THREAD/...) y
// los ganchos (HOOK_DEF/HOOK). Una traza "desde el arranque" no deja sin lugar a los ganchos ni al reves.
enum class Channel : uint8_t { Trace = 0, Hooks = 1 };

// Canal de una trama segun su tipo.
inline Channel channelOf(uint8_t type) {
  return type == MSG_HOOK_DEF || type == MSG_HOOK || type == MSG_NATIVE_LIBS || type == MSG_IV_EVENT ? Channel::Hooks : Channel::Trace;
}

// Descartes por canal (DROPPED v2: total, traza, ganchos).
struct DropCounts {
  uint64_t trace = 0, hooks = 0;
  uint64_t total() const { return trace + hooks; }
  void add(Channel ch, uint64_t n = 1) { (ch == Channel::Hooks ? hooks : trace) += n; }
  DropCounts& operator+=(const DropCounts& o) { trace += o.trace; hooks += o.hooks; return *this; }
  bool operator==(const DropCounts& o) const { return trace == o.trace && hooks == o.hooks; }
  bool operator!=(const DropCounts& o) const { return !(*this == o); }
};

// Rings por hilo, uno por canal (mmap anonimo, ver ring.h: el de ganchos no ocupa memoria real hasta que el hilo
// emite un gancho). Una trama mas grande que su ring no cabe y se descarta (contada).
constexpr size_t kRingBytes = 128 * 1024;
constexpr size_t kHookRingBytes = 256 * 1024;
// Backlog sin cliente: tramas completas hasta la cota de su canal; las que no caben se cuentan como descartadas.
constexpr size_t kBacklogBytes = 32u << 20;      // traza
constexpr size_t kHookBacklogBytes = 8u << 20;   // ganchos

struct BacklogBudget {
  size_t trace = kBacklogBytes;
  size_t hooks = kHookBacklogBytes;
};

// Backlog sin cliente: tramas completas en orden de llegada + bytes ocupados por cada canal.
struct Backlog {
  std::vector<uint8_t> bytes;
  size_t traceBytes = 0, hookBytes = 0;
  void release() { std::vector<uint8_t>().swap(bytes); traceBytes = hookBytes = 0; }
};

// Datos fijos de un metodo que pasa el filtro. Inmutable una vez publicado y nunca se libera:
// su direccion es la `key` de METHOD_DEF/ENTER/EXIT.
struct MethodInfo {
  std::string cls, name, sig;
  ParsedSig parsed;
  bool sigOk = false;
  std::vector<int> slots;  // vacio si no se pudieron calcular (nativo, abstracto, firma rara)
};

inline uint64_t methodKey(const MethodInfo* m) { return static_cast<uint64_t>(reinterpret_cast<uintptr_t>(m)); }

// Productores (callbacks de la app): copia la trama al ring del hilo para ese canal. Nunca bloquea, aloca con malloc
// comprobado y no lanza; si no cabe o no hay ring, la descarta y la cuenta (en su canal). true si quedo encolada.
bool emit(const uint8_t* frame, size_t n, Channel ch = Channel::Trace) noexcept;

// Cuenta un evento perdido fuera de los rings (p. ej. cache de metodos saturada); viaja en DROPPED.
void countDropped(Channel ch = Channel::Trace) noexcept;

// Motivo de un descarte fuera de los rings. Solo diagnostico: DROPPED lleva el total por canal; el desglose lo resume el
// hilo emisor en el log (emitterSetTick), nunca un callback.
enum class DropWhy : uint8_t {
  Other = 0,
  Busy,          // callback reentrante (tBusy) o hilo terminando
  HotCap,        // tope por segundo de un gancho caliente (log, sql, prefs.get)
  ExcCap,        // tope por segundo de eventos de excepcion
  Ambiguous,     // entrada en un frame ambiguo (location 0 cabeza de un bucle)
  Evicted,       // pila de estados del hilo llena (kMaxSaved): se desaloja la mas vieja
  NoDepth,       // GetFrameCount fallo: la entrada no se apila
  NoFrame,       // PushLocalFrame fallo
  CppException,  // excepcion C++ en un callback
  CacheFull,     // cache de metodos de la traza saturada
  NoRing,        // sin ring (malloc fallido) o hilo ya sin ring
  Count
};
void countDropped(Channel ch, DropWhy why) noexcept;
uint64_t droppedFor(DropWhy why) noexcept;
const char* dropWhyName(DropWhy why) noexcept;
// Descartes por ring lleno de un canal (suma de todos los rings).
uint64_t ringFullDropped(Channel ch) noexcept;
// Funcion que el hilo emisor llama al final de cada vuelta (logs de diagnostico fuera de los callbacks). nullptr = nada.
void emitterSetTick(void (*fn)()) noexcept;
// Capturas (fase 5): funcion que el emisor llama en cada vuelta, despues de drenar los rings, para agregar a la tanda los
// HOOK de resumen [INT omitidas, INT recortadas] de los ganchos capture cuyos contadores cambiaron sin captura nueva
// (ella misma se limita a una vez por segundo). La registra el motor de ganchos. nullptr = nada.
void emitterSetCaptureSummaries(void (*fn)(std::vector<uint8_t>& out)) noexcept;
// Estado en vivo: igual, para vaciar el agrupador de estado (agrupados=N) en cada vuelta. nullptr = nada.
void emitterSetStateFlush(void (*fn)(std::vector<uint8_t>& out)) noexcept;

// Cota del registro de HOOK_DEF (suma de los largos de las tramas registradas).
constexpr size_t kHookDefRegistryBytes = 1u << 20;

// Registro de HOOK_DEF. Contrato:
// - `frame` es la trama COMPLETA (`u32 len | 0x07 | u16 hookId | str categoria | str nombre`), escrita con WireWriter.
// - Se copia una vez al registro; el emisor manda todo el registro justo despues de cada HELLO (antes del backlog) y,
//   con un cliente ya conectado, los registrados nuevos antes de la siguiente tanda de los rings. Por eso un HOOK_DEF
//   registrado antes de emitir el primer HOOK de ese hookId llega siempre antes que ese HOOK, en cada conexion.
// - Un HOOK_DEF NUNCA se manda con emit() (ni pasa por rings ni backlog). Registrar el mismo hookId otra vez agrega
//   la trama nueva al final (el Inspector se queda con la ultima).
// - Se puede llamar desde cualquier hilo (incluidos callbacks JVMTI como ClassPrepare): toma un mutex corto y aloca;
//   no lanza. false si la trama esta mal formada o el registro llego a kHookDefRegistryBytes (se cuenta un descarte
//   en el canal de ganchos).
// - Si devuelve false, el llamador NO instala los breakpoints de ese gancho (sus HOOK llegarian sin definicion): lo
//   reporta una vez en el log, como un gancho no disponible.
bool emitterRegisterHookDef(const uint8_t* frame, size_t len) noexcept;

// Canal de respuestas (v3): tramas que contestan un comando con reqId (HOOKS_RESULT), fuera de los rings.
constexpr size_t kReplyMaxBytes = 64 * 1024;     // por trama
constexpr size_t kReplyQueueBytes = 256 * 1024;  // cola entera
// Copia la trama COMPLETA (u32 len | type | payload, <= kReplyMaxBytes) a la cola del cliente actual (mutex corto; aloca;
// no lanza). El emisor la manda en su proxima vuelta despues de los HOOK_DEF del registro y antes de lo drenado de los
// rings: todo HOOK_DEF registrado antes de encolar la respuesta llega antes que ella. emitterDetach vacia la cola.
// false (descartada) si la trama esta mal formada, no hay cliente o la cola se llena.
// Solo desde el hilo servidor, durante el comando que se contesta (dentro de ServerHooks): asi el "cliente actual" es
// el que pidio. Otro hilo (p. ej. ClassPrepare) podria encolar para un cliente nuevo: tendria que guardar y comprobar
// la generacion del cliente (gClientGen), que hoy no se expone.
bool emitterQueueReply(const uint8_t* frame, size_t len) noexcept;

// Respuestas de memoria (fase 5): van por la misma cola, con su trama maxima y presupuesto propios (la cola de
// 256 KiB de HOOKS_RESULT no se toca). emitterClientGen() la lee el hilo servidor al recibir el comando (viaja en
// MemCmd.gen); emitterReply la llama cualquier hilo del agente y descarta si gen ya no es el cliente actual, asi nada
// pasa a la conexion siguiente. Nunca bloquea. false: gen vieja, sin cliente, trama mal formada o sin cupo.
//
// Contrato del hilo de memoria (la contrapresion es el false de emitterReply):
// - El emisor solo toma la cola mientras lo pendiente hacia el cliente deja lugar (pend <= kPendMax - cupos); si el cliente
//   no lee, la cola queda llena, el cupo no se repone y emitterReply devuelve false. Los rings nunca se bloquean por esto.
// - Una trama de datos (HEAP_OBJECT, HEAP_REFS, HEAP_HISTO_RESULT...) solo entra si cabe en kMemReplyQueueBytes -
//   kMemStatusReserve. Esa reserva es SOLO para REPLY_STATUS (tipo 0x0C), asi que el cierre del pedido casi siempre cabe.
// - Al primer false de un pedido el hilo de memoria deja de mandar datos de ESE pedido (flag "fallo" por pedido: ninguna
//   trama posterior, aunque sea mas chica, entra detras de una rechazada; asi los pares HEAP_OBJECT + HEAP_REFS no se
//   desparejan) y cierra con REPLY_STATUS 5 (truncado). Reintenta ese REPLY_STATUS con esperas cortas (el hilo es del
//   agente y puede esperar; emitterReply nunca bloquea) hasta que entra o emitterClientGen() != gen (cliente nuevo/ido).
constexpr size_t kMemReplyMaxBytes = 1 << 20, kMemReplyQueueBytes = 4 << 20, kMemStatusReserve = 64 << 10;
uint64_t emitterClientGen() noexcept;
bool emitterReply(uint64_t gen, const uint8_t* frame, size_t n) noexcept;
// Bits de AGENT_CAPS (wire.h CAP_*). El emisor manda AGENT_CAPS justo despues de cada HELLO y de nuevo si cambian con
// el cliente conectado. Una vez llamada (aunque sea con 0) se manda en CADA conexion: su ausencia significa "agente viejo".
void emitterSetCaps(uint32_t bits) noexcept;
// Agrega a out la trama AGENT_CAPS.
void writeAgentCapsFrame(std::vector<uint8_t>& out, uint32_t bits);

#ifdef INSPECTOR_TESTING
// Solo tests: vacia el registro de HOOK_DEF (es global y solo crece), asi los tests no dependen del orden.
void emitterResetHookDefsForTest();
// Solo tests: vuelve al estado inicial (nunca se llamo emitterSetCaps).
void emitterResetCapsForTest();
// Solo tests: pide a emitterLoop que retorne al empezar su proxima vuelta (cierra su dup del cliente), para hacer join.
void emitterStopForTest();
// Solo tests: nanosegundos sin que el cliente acepte un solo byte (con envio pendiente) para darlo por muerto (10 s por defecto).
void emitterSetStallNsForTest(uint64_t ns);
#endif

// true cuando el hilo ya corrio sus destructores thread_local (ART puede ejecutar Java despues, al desadjuntarlo):
// los callbacks no deben tocar ningun thread_local con destructor.
bool threadExiting() noexcept;

// Construye (si falta) el thread_local del ring de este hilo sin reclamar ring. Ver el invariante en agent.cpp
// (frameBuf): se llama justo despues de construir cualquier thread_local con destructor que usen los callbacks.
void touchThreadRing() noexcept;

// Lugar libre en el ring de ganchos de este hilo (kHookRingBytes si aun no tiene ring; 0 si el hilo esta terminando).
// Solo crece hasta el proximo emit de este hilo: un productor puede ajustar su trama antes de empujarla.
size_t hookRingFree() noexcept;

// --- Tramas de ganchos grandes fuera del ring ---
// Una trama de ganchos de kIndirectMin bytes o mas, o una que no cabe en el lugar libre del ring de su hilo, no se copia
// al ring: va a un bufer propio (malloc) y el ring lleva solo un marcador (u32 largo | kMsgIndirect | u64 puntero | u32 n)
// en su lugar, asi el orden del hilo se conserva. El emisor reemplaza el marcador por la trama al drenar
// (expandIndirect). Asi un evento (p. ej. el write de 1 MiB recortado a 64 KiB, o una rafaga de tls.read con el emisor
// atrasado) no depende de que el emisor haya vaciado el ring de su hilo: solo del presupuesto global de bytes fuera del
// ring (kIndirectBudget). Sin presupuesto o sin memoria, la trama va al ring como siempre (y si no cabe, se cuenta).
constexpr uint8_t kMsgIndirect = 0xFE;  // interno: nunca sale del proceso
constexpr size_t kIndirectMin = 16 * 1024;
constexpr size_t kIndirectBudget = 8u << 20;
constexpr size_t kIndirectMarkerBytes = 4 + 1 + 8 + 4;
// Lugar para la proxima trama de ganchos de este hilo: el mayor entre el libre del ring y el presupuesto fuera del ring
// que queda (si en el ring cabe el marcador).
size_t hookRoom() noexcept;
// Bytes fuera del ring pendientes de drenar (diagnostico y tests); tramas que fueron fuera del ring y, de esas, las que
// en ese momento no cabian en el ring de su hilo (sin esto se habrian recortado o descartado).
size_t indirectBytes() noexcept;
uint64_t indirectFrames() noexcept;
uint64_t indirectRescued() noexcept;
// Copia las tramas de src al final de out reemplazando cada marcador por su trama (y libera el bufer). Reserva antes de
// tocar nada: si la reserva lanza, src queda intacto (el llamador libera con freeIndirect).
void expandIndirect(const std::vector<uint8_t>& src, std::vector<uint8_t>& out);
// Libera los buferes de los marcadores de src (camino de error) y los cuenta como descartes del canal de ganchos.
void freeIndirect(const std::vector<uint8_t>& src, DropCounts& lost) noexcept;
// Solo tests: el marcador de una trama (aloca su copia y descuenta presupuesto como emit). false sin presupuesto/memoria.
bool makeIndirect(const uint8_t* frame, size_t n, std::vector<uint8_t>& marker) noexcept;
// Diagnostico de descartes: tiempo desde la ultima vuelta del emisor y bytes pendientes de enviar al cliente.
uint64_t emitterLagNs() noexcept;
size_t emitterPendBytes() noexcept;

// Cuerpo del hilo emisor: drena los rings cada 20 ms; sin cliente acumula un backlog acotado por canal (budget);
// con cliente manda HELLO, el backlog y luego en vivo. Inserta METHOD_DEF antes del primer uso de cada key por
// conexion. Envia sin timeout y sin el lock del cliente: mientras el cliente no lee, no drena (los rings descartan
// y cuentan). Lo que no llega a enviarse se cuenta en DROPPED. Nunca deja escapar una excepcion.
void emitterLoop(uint32_t pid, std::string process, const std::atomic<bool>* captureOn, BacklogBudget budget = {});

// Servidor: el cliente autenticado pasa a recibir la salida / deja de recibirla (el servidor cierra el fd despues;
// el emisor usa su propio dup, asi que el numero de fd nunca se reutiliza bajo sus pies).
void emitterAttach(int fd);
void emitterDetach(int fd);

// --- Piezas internas expuestas para los tests ---

// Agrega a out los HOOK_DEF registrados a partir del byte `sentBytes` del registro y lo deja al final (0 = todos).
void appendHookDefs(std::vector<uint8_t>& out, size_t& sentBytes);
// Copia tramas completas de src a out; antes del primer ENTER/EXIT de cada key escribe su METHOD_DEF.
void appendWithDefs(std::vector<uint8_t>& out, const std::vector<uint8_t>& src, std::unordered_set<uint64_t>& sent);
// HELLO (version kProtocolVersion) y DROPPED v2 (u64 total, u64 traza, u64 ganchos).
void writeHello(std::vector<uint8_t>& out, uint32_t pid, std::string_view process, bool captureOn);
void writeDropped(std::vector<uint8_t>& out, const DropCounts& d);
// Agrega tramas completas al backlog mientras quepan en el presupuesto de su canal; devuelve cuantas no cupieron (por
// canal). Todo o nada: reserva antes de copiar (crecimiento geometrico acotado por la suma de presupuestos), asi que si
// falta memoria lanza sin haber tocado el backlog.
DropCounts appendBounded(Backlog& backlog, const std::vector<uint8_t>& src, const BacklogBudget& budget = {});
// Tramas de eventos (todo salvo HELLO, METHOD_DEF, DROPPED, HOOK_DEF y HOOKS_RESULT) que no llegaron completas: terminan despues de
// sentBytes. Por canal.
DropCounts countLostFrames(const std::vector<uint8_t>& b, size_t sentBytes);

}  // namespace insp
