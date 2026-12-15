#pragma once
#include <cstdint>
#include <cstring>
#include <string_view>
#include <vector>

#include "nativescan.h"

namespace insp {

// Version del protocolo que anuncia HELLO (ver docs/protocol.md).
constexpr uint16_t kProtocolVersion = 3;

// Tipos de mensaje agente -> Inspector.
constexpr uint8_t MSG_HELLO = 0x01;
constexpr uint8_t MSG_METHOD_DEF = 0x02;
constexpr uint8_t MSG_ENTER = 0x03;
constexpr uint8_t MSG_EXIT = 0x04;
constexpr uint8_t MSG_DROPPED = 0x05;
constexpr uint8_t MSG_THREAD = 0x06;
constexpr uint8_t MSG_HOOK_DEF = 0x07;  // u16 hookId, str categoria, str nombre
constexpr uint8_t MSG_HOOK = 0x08;      // u64 ts, u32 tid, u16 hookId, u8 fase, u64 objId, u8 n, value x n
constexpr uint8_t MSG_HOOKS_RESULT = 0x09;  // v3, respuesta a HOOKS_ADD: u32 reqId, u8 status, u16 n, (u16 hookId, u8 estado) x n

constexpr uint8_t MSG_NATIVE_LIBS = 0x0A;  // v3, sin subir version: u16 n, (u8 tipo, str nombre, str ruta) x n (conjunto completo)

// Fase 5 (memoria, ver docs/protocol.md): mensajes 0x0B-0x10 y comandos 0x86-0x8B; todos los comandos llevan u32 reqId != 0.
constexpr uint8_t MSG_AGENT_CAPS = 0x0B;         // u32 bits
constexpr uint8_t MSG_REPLY_STATUS = 0x0C;       // u32 reqId, u8 status, u32 count, u64 pausaNs, str mensaje
constexpr uint8_t MSG_HEAP_HISTO_RESULT = 0x0D;
constexpr uint8_t MSG_HEAP_OBJECT = 0x0E;
constexpr uint8_t MSG_HEAP_REFS = 0x0F;
constexpr uint8_t MSG_ALLOC_STATS = 0x10;
constexpr uint8_t CMD_HEAP_HISTO = 0x86;    // u32 reqId, u16 top
constexpr uint8_t CMD_HEAP_FIND = 0x87;     // u32 reqId, str classSig, u32 max, u8 flags, u32 hash [, u8 donde, u8 modo, u32 n, bytes]
constexpr uint8_t CMD_OBJ_OPEN = 0x88;      // u32 reqId, u64 handle, u32 indice, u32 desde
constexpr uint8_t CMD_OBJ_REFERRERS = 0x89; // u32 reqId, u64 handle, u16 max
constexpr uint8_t CMD_ALLOC_START = 0x8A;   // u32 reqId, u32 cadaN, u32 maxMs
constexpr uint8_t CMD_ALLOC_STOP = 0x8B;    // u32 reqId
// Bits de AGENT_CAPS (4/8/16 son de la fase 7 y 32 de la fase 9).
constexpr uint32_t CAP_HEAP = 1, CAP_ALLOC = 2, CAP_CAPTURE = 64, CAP_HEAP_TEXT = 128;

// Fase 7 (intervencion, ver docs/protocol.md): mensajes 0x11-0x14 y comandos 0x8C-0x96 (la fase 9 usa 0x16-0x17 / 0x97-0x98; 0x15 sin uso).
constexpr uint8_t MSG_IV_PARKED = 0x11;
constexpr uint8_t MSG_IV_RESUMED = 0x12;
constexpr uint8_t MSG_IV_FRAME = 0x13;
constexpr uint8_t MSG_IV_EVENT = 0x14;
constexpr uint8_t CMD_IV_BP_SET = 0x8C;
constexpr uint8_t CMD_IV_BP_CLEAR = 0x8D;
constexpr uint8_t CMD_IV_RESUME = 0x8E;
constexpr uint8_t CMD_IV_INSPECT = 0x8F;
constexpr uint8_t CMD_IV_SET_LOCAL = 0x90;
constexpr uint8_t CMD_IV_RULE_SET = 0x91;
constexpr uint8_t CMD_IV_RULE_CLEAR = 0x92;
constexpr uint8_t CMD_IV_NET_RULE_SET = 0x93;
constexpr uint8_t CMD_IV_NET_RULE_CLEAR = 0x94;
constexpr uint8_t CMD_IV_CLEAR_ALL = 0x95;
constexpr uint8_t CMD_IV_FORCE_RETURN = 0x96;  // u32 reqId, u32 parkId, value: fuerza el retorno del marco 0 del hilo en pausa (G2)
constexpr uint32_t CAP_INTERVENE = 4, CAP_STEP = 8, CAP_EARLY_RETURN = 16;

// Fase 9 (API, ver docs/protocol.md): mensajes 0x16-0x17 y comandos 0x97-0x98. 0x15 queda reservado sin uso (0x96 = CMD_IV_FORCE_RETURN).
constexpr uint8_t MSG_CALL_RESULT = 0x16;
constexpr uint8_t MSG_METHODS = 0x17;
constexpr uint8_t CMD_CALL = 0x97;
constexpr uint8_t CMD_CLASS_METHODS = 0x98;
constexpr uint32_t CAP_CALL = 32;
// Memoria nativa (solo lectura): MSG_MODULES / MSG_NATIVE_BYTES y comandos 0x99-0x9A, llegan al hilo de memoria.
constexpr uint8_t MSG_MODULES = 0x18;       // u32 reqId, u16 n, (str nombre, str ruta, u64 base, u64 tam) x n
constexpr uint8_t MSG_NATIVE_BYTES = 0x19;  // u32 reqId, u64 addr, u32 n, n bytes
constexpr uint8_t CMD_MODULES = 0x99;       // u32 reqId
constexpr uint8_t CMD_NATIVE_READ = 0x9A;   // u32 reqId, u64 addr, u32 len (<= kNativeReadMax)
constexpr uint8_t MSG_NATIVE_HITS = 0x1A;   // u32 reqId, u8 truncated, u64 escaneados, u16 n, (u64 addr, u8 offPatron, u8 nCtx, nCtx bytes) x n
constexpr uint8_t CMD_NATIVE_FIND = 0x9B;   // u32 reqId, u16 max, str modulo ("" = todo), u16 len (1..256), len bytes de patron
// Ganchos nativos arbitrarios (inline-hook Dobby): engancha cualquier funcion de un .so por patron de bytes o direccion
// y vuelca registros x0..x7 + memoria apuntada al canal de ganchos (categoria "nhook"). SET requiere allow intervene.
// MSG_NATIVE_HOOK_LIST usa 0x1B (0x1A lo tomo MSG_NATIVE_HITS de native-find).
constexpr uint8_t MSG_NATIVE_HOOK_LIST = 0x1B;  // u32 reqId, u16 n, (u16 id, u64 addr, str desc, str dump, u64 hits) x n
constexpr uint8_t CMD_NATIVE_HOOK_SET = 0x9C;   // u32 reqId, str modulo, str loc, u16 maxHits, str dumpSpec[, u8 hw]
constexpr uint8_t CMD_NATIVE_HOOK_CLEAR = 0x9D; // u32 reqId, u16 id (0xFFFF = todos)
constexpr uint8_t CMD_NATIVE_HOOK_LIST = 0x9E;  // u32 reqId
// Estado en vivo (docs/protocol.md): STATE_WATCH u32 reqId, u8 tipo, ... ; STATE_UNWATCH u32 reqId, u16 watchId;
// STATE_FRAMEWORKS u32 reqId, u8 on (0|1): enciende o apaga los ganchos de categoria state (contenedores estandar).
constexpr uint8_t CMD_STATE_WATCH = 0x9F, CMD_STATE_UNWATCH = 0xA0, CMD_STATE_FRAMEWORKS = 0xA1;
// Lectura por rangos de un handle (String/byte[]/char[]/arreglo primitivo), sin el recorte de 8 KB: llega al hilo de
// memoria. CMD_HANDLE_READ: u32 reqId, u64 handle, u32 offset, u32 len (<= 16384). Respuesta MSG_HANDLE_BYTES:
// u32 reqId, u8 kind (0 String utf-8, 1 byte[], 2 char[] utf-16le, 3 otro arreglo primitivo le), u64 total, u32 off, u32 n, n bytes.
// 0xA2 lo tomó CMD_PIN (Task G); este usa 0xA3.
constexpr uint8_t CMD_HANDLE_READ = 0xA3;
constexpr uint8_t MSG_HANDLE_BYTES = 0x1C;
// CLASSES (0xA4): enumera clases cargadas por interfaz (mode 0, query = nombre con puntos) o por firma de retorno
// (mode 1, query = retorno JNI p. ej. "[B"). u32 reqId, u8 mode, u8 inApp, u32 from, u16 limit, str query.
// Respuesta MSG_CLASSES: u32 reqId, u8 truncated, u32 total, u32 scannedTo, u16 n,
// (str sig, str super, u16 nIf, str iface x nIf, u16 nM, (str nombre, str sig) x nM) x n. total = conteo completo.
constexpr uint8_t CMD_CLASSES = 0xA4;
constexpr uint8_t MSG_CLASSES = 0x1D;
// 256 = vigila campos, 512 = acepta los comandos, 1024 = acepta STATE_FRAMEWORKS (motor de ganchos dinamicos listo)
// PIN u32 reqId, u8 modo (1 fijar, 2 soltar, 3 soltar todos), u64 handle -> REPLY_STATUS (0 ok, 3 ya no existe, 5 tope, 6 no fijable).
constexpr uint8_t CMD_PIN = 0xA2;
constexpr uint32_t CAP_STATE = 256, CAP_STATE_CMDS = 512, CAP_STATE_FW = 1024, CAP_HOLD = 2048;
// 4096 = CLASSES acepta el modo 2 (assignable-to); un agente viejo lo rechaza sin responder.
constexpr uint32_t CAP_CLASSES_ASSIGNABLE = 4096;
constexpr uint32_t CAP_CLASSES_DECLARES = 16384;  // CLASSES acepta el modo 3 (query = nombre de metodo exacto); su respuesta lleva u32 nativeSkipped al final
constexpr uint32_t CAP_CLASSES_ANNOTATIONS = 32768;  // CLASSES acepta el modo 4 (anotado) y responde con la cola de anotaciones
constexpr uint32_t CAP_NATIVE_FIND_RANGE = 8192;  // NATIVE_FIND acepta la cola from/to/after (un agente viejo cierra la conexion si la recibe)
constexpr uint32_t CAP_NHOOK_INSN = 262144;  // NATIVE_HOOK_SET acepta loc "insn:FAMILIA" (localizar por patron de instrucciones ARMv8)
constexpr uint32_t CAP_CLASSES_ALL = 524288;  // CLASSES acepta el modo 5 (todas las clases inApp con sus metodos armables)
// DEX_SCAN (0xA5): busca dex en memoria por magic + cabecera valida. u32 reqId, u16 max (1..64), u8 flags (bit0 all), u64 from, u64 to (0 = sin limite).
// Respuesta MSG_DEX_HITS: u32 reqId, u8 truncated, u64 scanned, u64 nextFrom, u16 n, (u64 addr, u32 size, u8 ver, u8 flags[bit0 checksumOk, bit1 fileBacked], str region) x n.
constexpr uint8_t CMD_DEX_SCAN = 0xA5;
constexpr uint8_t MSG_DEX_HITS = 0x1E;
constexpr uint32_t CAP_DEX_SCAN = 65536;
// CLASS_DUMP (0xA6): u32 reqId, str classSig (JNI) [, u8 formato: 0 dex (RetransformClasses), 1 listing (texto con GetBytecodes)]. REPLY_STATUS 0: count = total de bytes, message = handle decimal de un byte[] fijado (se lee con HANDLE_READ).
constexpr uint8_t CMD_CLASS_DUMP = 0xA6;
constexpr uint32_t CAP_CLASS_DUMP = 1048576;  // JVMTI concedio can_retransform_classes + can_generate_all_class_hook_events
constexpr uint32_t CAP_CALL_OBSERVE = 131072;  // CALL acepta API_OBSERVE (16): solo disparan las capturas armadas durante la llamada
// REPLY_STATUS / CALL_RESULT / METHODS: 10 firma de clase ambigua, 11 la app lanzo una excepcion, 12 vencio el tiempo.
constexpr uint8_t ST_AMBIGUOUS = 10, ST_EXCEPTION = 11, ST_TIMEOUT = 12;


// Estado de una linea de HOOKS_ADD en HOOKS_RESULT (ver docs/protocol.md).
struct HookAddResult {
  uint16_t hookId;  // 0xFFFF si la linea es invalida
  uint8_t state;    // 0 instalado, 1 pendiente, 2 no disponible, 3 linea invalida
};

// Little-endian. Trama: u32 len | u8 type | payload (ver protocol.md).
class WireWriter {
 public:
  explicit WireWriter(std::vector<uint8_t>& out) : o_(out) {}
  void begin(uint8_t type) { start_ = o_.size(); u32(0); u8(type); }
  void end() { uint32_t n = (uint32_t)(o_.size() - start_ - 4); for (int i = 0; i < 4; i++) o_[start_ + i] = (uint8_t)(n >> (8 * i)); }
  void u8(uint8_t v) { o_.push_back(v); }
  void u16(uint16_t v) { raw(v); }
  void u32(uint32_t v) { raw(v); }
  void u64(uint64_t v) { raw(v); }
  void i32(int32_t v) { raw((uint32_t)v); }
  void i64(int64_t v) { raw((uint64_t)v); }
  void f32(float v) { uint32_t b; std::memcpy(&b, &v, 4); raw(b); }
  void f64(double v) { uint64_t b; std::memcpy(&b, &v, 8); raw(b); }
  void str(std::string_view s) { u32((uint32_t)s.size()); o_.insert(o_.end(), s.begin(), s.end()); }

  void valueVoid() { u8(0); }
  void valueNull() { u8(1); }
  void valueInt(int32_t v) { u8(2); i32(v); }
  void valueLong(int64_t v) { u8(3); i64(v); }
  void valueFloat(float v) { u8(4); f32(v); }
  void valueDouble(double v) { u8(5); f64(v); }
  void valueBool(bool v) { u8(6); u8(v ? 1 : 0); }
  void valueChar(uint16_t v) { u8(7); u16(v); }
  // Corta en maxBytes sin partir un caracter UTF-8 y marca truncated.
  void valueString(std::string_view s, size_t maxBytes);
  void valueObject(std::string_view sig, uint32_t hash) { u8(9); str(sig); u32(hash); }
  void valueArray(std::string_view sig, uint32_t length, uint32_t hash) { u8(10); str(sig); u32(length); u32(hash); }
  void valueBoxedHeader(std::string_view sig) { u8(11); str(sig); }  // seguido de un value
  void valueUnreadable() { u8(12); }
  // BYTES (13): u8 truncated, u32 totalLen (largo original), u32 n, n bytes; n = min(totalLen, maxBytes).
  void valueBytes(const uint8_t* p, size_t n, size_t maxBytes);

  // Trama HOOKS_RESULT completa (begin/end incluidos). status: 0 ok, 1 rechazado (> 64 lineas), 2 sin breakpoints.
  void hooksResult(uint32_t reqId, uint8_t status, const std::vector<HookAddResult>& r) {
    begin(MSG_HOOKS_RESULT); u32(reqId); u8(status); u16(static_cast<uint16_t>(r.size()));
    for (const HookAddResult& x : r) { u16(x.hookId); u8(x.state); }
    end();
  }

  // Trama NATIVE_LIBS completa (begin/end incluidos).
  void nativeLibs(const std::vector<NativeLib>& libs) {
    begin(MSG_NATIVE_LIBS); u16(static_cast<uint16_t>(libs.size()));
    for (const NativeLib& l : libs) { u8(static_cast<uint8_t>(l.kind)); str(l.name); str(l.path); }
    end();
  }

 private:
  template <class T> void raw(T v) { for (size_t i = 0; i < sizeof(T); i++) o_.push_back((uint8_t)(v >> (8 * i))); }
  std::vector<uint8_t>& o_;
  size_t start_ = 0;
};

}  // namespace insp
