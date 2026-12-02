#pragma once
#include <cstddef>
#include <cstdint>
#include <deque>
#include <optional>
#include <string>

namespace insp {

// Husmeador de peticiones HTTP/1.1 de una conexion (fase 7, Task 5). Puro: recibe los bytes que la app escribe (en claro:
// ya descifrados por tls.write) y arma una SniffedRequest por cada peticion con las cabeceras completas. Un objeto por
// conexion (objId); lo llama el hilo de la app que escribe, lo sincroniza quien lo usa.
struct SniffedRequest {
  std::string method, path, host, url;   // url = esquema://host + ruta (esquema por `tls`)
  bool expectContinue = false;
};

class HttpReqSniffer {
 public:
  static constexpr size_t kMaxHeaders = 32 * 1024;

  void feedWrite(const uint8_t* p, size_t n, bool tls);           // acumula hasta \r\n\r\n (tope 32 KiB: si no, se rinde)
  std::optional<SniffedRequest> takeRequest();                    // una por peticion completa de cabeceras
  void noteResponseStarted();                                     // la primera lectura de la conexion tras una peticion
  bool pipelined() const { return outstanding_ > 1; }             // mas de una peticion sin respuesta
  bool gaveUp() const { return gaveUp_; }                         // no es HTTP/1.x o cabeceras enormes: no se mira mas

 private:
  enum class St : uint8_t { Headers, Body, ChunkSize, ChunkData, Trailers };
  void giveUp() { gaveUp_ = true; buf_.clear(); buf_.shrink_to_fit(); pending_.clear(); }
  bool parseHeaders(size_t end, bool tls);   // buf_[0, end) = cabeceras sin la linea en blanco final

  St st_ = St::Headers;
  std::string buf_;          // cabeceras en curso o linea de chunk en curso
  uint64_t remaining_ = 0;   // bytes de cuerpo / de chunk (+2 del CRLF) que faltan por saltar
  bool chunked_ = false;
  bool gaveUp_ = false;
  int outstanding_ = 0;
  std::deque<SniffedRequest> pending_;
};

}  // namespace insp
