#pragma once
#include <cstddef>
#include <cstdint>
#include <memory>
#include <string>
#include <string_view>
#include <vector>

#include "wire.h"

namespace insp {

// Protocolo de intervencion (fase 7, Task 1). Parte pura: parsers de los comandos 0x8C-0x95, escritores de 0x11-0x14 y el
// valor de entrada `ivalue`. Sin JNI. El cableado (server.cpp, emitter, wire.h) llega con la fase 5.
// TODO(fase7-T1): mover estas constantes a wire.h.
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
constexpr uint32_t CAP_INTERVENE = 4, CAP_STEP = 8, CAP_EARLY_RETURN = 16;

constexpr size_t kMaxIvCommand = 64 * 1024;
constexpr size_t kMaxNetBody = 4 * 1024 * 1024;
constexpr size_t kMaxNetPattern = 512, kMaxHttpMethod = 16;   // IV_NET_RULE_SET: el glob corre en el hilo de la app (costo ~ patron x URL; ver kMaxMatchUrl en urlpattern.h)
constexpr uint32_t kParkAll = 0xFFFFFFFFu;
// TODO(fase7-T1): server.cpp debe compartir UNA definicion del tope por tipo con maxCommandBytes (aqui el tope es del
// payload; el servidor compara la trama completa, con el byte de tipo).
// TODO(fase7-T3): los String hacia Java se crean con NewString (UTF-16), no NewStringUTF (Modified UTF-8: un emoji o un NUL
// romperian con CheckJNI); lo mismo al comparar condiciones de texto.

// `kind` de ivalue: espacio propio (no son los tags de valor de HOOK).
enum IvKind : uint8_t { IV_NULL = 0, IV_INT = 1, IV_LONG = 2, IV_FLOAT = 3, IV_DOUBLE = 4, IV_BOOL = 5, IV_CHAR = 6,
                        IV_BYTE = 7, IV_SHORT = 8, IV_STRING = 9, IV_HANDLE = 10, IV_BOXED = 11 };

struct IValue {
  uint8_t kind = IV_NULL;
  int64_t i = 0;       // int, long, bool, char, byte, short
  double d = 0;        // float, double
  std::string s;       // String
  uint64_t handle = 0;
  std::string boxSig;
  std::unique_ptr<IValue> boxed;  // 1 nivel, primitivo adentro

  IValue() = default;
  IValue(IValue&&) = default;
  IValue& operator=(IValue&&) = default;
  IValue(const IValue& o) : kind(o.kind), i(o.i), d(o.d), s(o.s), handle(o.handle), boxSig(o.boxSig),
                            boxed(o.boxed ? std::make_unique<IValue>(*o.boxed) : nullptr) {}   // copia profunda (IvCmd se encola)
  IValue& operator=(const IValue& o) { if (this != &o) *this = IValue(o); return *this; }
};

// false: mal formado (tipo desconocido, corto, boxed anidado o no primitivo). `off` avanza solo si devuelve true.
bool readIValue(const uint8_t* p, size_t n, size_t& off, IValue& out, int depth = 0);
// false (sin escribir nada) si el valor no se puede codificar: kind desconocido, IV_BOXED sin interior o con interior no primitivo.
[[nodiscard]] bool writeIValue(WireWriter& w, const IValue& v);

struct IvCmd {
  uint8_t type = 0;
  uint32_t reqId = 0;
  uint16_t id = 0;
  std::string classSig, method, sig, cond, httpMethod, pattern;
  int32_t line = -1;
  uint8_t flags = 0, mode = 0, action = 0, argIndex = 0;
  uint32_t timeoutMs = 0, parkId = 0;
  uint16_t depth = 0, slot = 0;
  IValue value;
  std::vector<uint8_t> body;
};

// p/n = payload (sin el byte de tipo). false: mal formado, reqId 0, bytes sobrantes, cuerpo > 4 MiB, patron > 512 bytes, metodo
// HTTP > 16 bytes, o `mode` (0..3), `action` (0..1) o `flags` (BP 0..3, regla 0..1) fuera de rango.
bool parseIvCmd(uint8_t type, const uint8_t* p, size_t n, IvCmd& out);
inline bool isIvCommand(uint8_t type) { return type >= CMD_IV_BP_SET && type <= CMD_IV_CLEAR_ALL; }
// 0x93 -> 4 MiB + 64 KiB; resto 64 KiB.
size_t maxCommandBytes(uint8_t type);

void writeIvEvent(WireWriter&, uint64_t ts, uint32_t tid, uint8_t kind, uint16_t ruleId, uint64_t objId, std::string_view detail);
void writeIvResumed(WireWriter&, uint32_t parkId, uint8_t reason, uint64_t pauseNs);
// Cabecera de IV_PARKED (sin end()): luego nFrames x writeIvFrameInfo, luego u16 nl y los locales.
void beginIvParked(WireWriter&, uint32_t parkId, uint16_t bpId, uint8_t reason, uint64_t ts, uint32_t tid, uint32_t timeoutMs,
                   uint64_t thisHandle, uint16_t nFrames);
void writeIvFrameInfo(WireWriter&, std::string_view cls, std::string_view method, std::string_view sig, int64_t location, int32_t line);
void beginIvFrame(WireWriter&, uint32_t reqId, uint32_t parkId, uint16_t depth, uint16_t nLocals);   // luego locales
struct LocalOut { std::string name, sig; uint16_t slot; uint64_t handle; };  // + el valor, con el escritor de siempre
void writeLocalHead(WireWriter&, const LocalOut&);

}  // namespace insp
