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
