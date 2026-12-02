#include "httpsniff.h"

#include <algorithm>
#include <cctype>
#include <string_view>

namespace insp {
namespace {

std::string lowerStr(std::string_view s) {
  std::string o(s);
  for (char& c : o) c = (char)std::tolower((unsigned char)c);
  return o;
}
std::string_view trim(std::string_view s) {
  while (!s.empty() && (s.front() == ' ' || s.front() == '\t')) s.remove_prefix(1);
  while (!s.empty() && (s.back() == ' ' || s.back() == '\t' || s.back() == '\r' || s.back() == '\n')) s.remove_suffix(1);
  return s;
}

}  // namespace

bool HttpReqSniffer::parseHeaders(size_t end, bool tls) {
  std::string_view h(buf_.data(), end);
  size_t eol = h.find("\r\n");
  std::string_view line = h.substr(0, eol);
  size_t s1 = line.find(' '), s2 = line.rfind(' ');
  if (s1 == std::string_view::npos || s2 == s1 || line.substr(s2 + 1).rfind("HTTP/1.", 0) != 0) return false;
  SniffedRequest r;
  r.method = std::string(line.substr(0, s1));
  r.path = std::string(trim(line.substr(s1 + 1, s2 - s1 - 1)));
  if (r.method.empty() || r.path.empty()) return false;
  uint64_t len = 0;
  bool chunked = false, haveLen = false;
  while (eol != std::string_view::npos && eol + 2 <= h.size()) {
    size_t from = eol + 2;
    eol = h.find("\r\n", from);
    std::string_view l = h.substr(from, eol == std::string_view::npos ? std::string_view::npos : eol - from);
    size_t c = l.find(':');
    if (c == std::string_view::npos) continue;
    std::string name = lowerStr(trim(l.substr(0, c)));
    std::string_view val = trim(l.substr(c + 1));
    if (name == "host") r.host = std::string(val);
    else if (name == "expect") r.expectContinue = lowerStr(val) == "100-continue";
    else if (name == "content-length") {
      if (val.empty() || val.size() > 18) return false;
      uint64_t v = 0;
      for (char d : val) { if (d < '0' || d > '9') return false; v = v * 10 + (uint64_t)(d - '0'); }
      if (haveLen && v != len) return false;   // Content-Length distintos: RFC 9112 6.3, se rinde
      len = v; haveLen = true;
    } else if (name == "transfer-encoding") chunked = lowerStr(val).find("chunked") != std::string::npos;
    else if (name == "upgrade") r.tunnelOrUpgrade = true;
  }
  r.url = (r.path.rfind("http://", 0) == 0 || r.path.rfind("https://", 0) == 0)
              ? r.path : std::string(tls ? "https://" : "http://") + r.host + r.path;
  bool tunnel = r.method == "CONNECT" || r.tunnelOrUpgrade;
  if (r.method == "CONNECT") r.tunnelOrUpgrade = true;
  pending_.push_back(std::move(r));
  outstanding_++;
  awaiting_ = true;
  if (outstanding_ > 1) pipelinedEver_ = true;
  if (tunnel) { gaveUp_ = true; return true; }   // lo que sigue ya no es HTTP/1.1 (tunel o protocolo nuevo): no se mira mas
  chunked_ = chunked;
  remaining_ = chunked ? 0 : len;
  st_ = chunked ? St::ChunkSize : (len ? St::Body : St::Headers);
  return true;
}

void HttpReqSniffer::feedWrite(const uint8_t* p, size_t n, bool tls) {
  size_t i = 0;
  while (i < n && !gaveUp_) {
    switch (st_) {
      case St::Headers: {
        // Busca \r\n\r\n incluyendo lo ya acumulado (el separador puede quedar partido entre escrituras).
        size_t before = buf_.size();
        size_t room = kMaxHeaders + 4 - before;   // nunca crece mas del tope (+ el separador)
        buf_.append((const char*)p + i, std::min(n - i, room));
        size_t from = before >= 3 ? before - 3 : 0;
        size_t e = buf_.find("\r\n\r\n", from);
        if (e == std::string::npos) {
          if (buf_.size() >= kMaxHeaders + 4) giveUp();
          return;
        }
        size_t consumedOfThis = e + 4 - before;   // bytes de este bloque que pertenecen a las cabeceras
        i += consumedOfThis;
        bool ok = parseHeaders(e, tls);
        buf_.clear();
        if (!ok) { giveUp(); return; }
        break;
      }
      case St::Body: {
        uint64_t take = remaining_ < n - i ? remaining_ : n - i;
        remaining_ -= take; i += (size_t)take;
        if (remaining_ == 0) st_ = St::Headers;
        break;
      }
      case St::ChunkSize:
      case St::Trailers: {
        char c = (char)p[i++];
        buf_.push_back(c);
        if (buf_.size() > 1024) { giveUp(); return; }
        if (c != '\n') break;
        std::string_view line = trim(std::string_view(buf_));
        if (st_ == St::Trailers) {
          if (line.empty()) st_ = St::Headers;     // linea en blanco: fin de los trailers
        } else {
          size_t semi = line.find(';');
          std::string_view hexs = trim(line.substr(0, semi));
          if (hexs.empty() || hexs.size() > 15) { giveUp(); return; }
          uint64_t sz = 0;
          for (char d : hexs) {
            int v = (d >= '0' && d <= '9') ? d - '0' : (d >= 'a' && d <= 'f') ? d - 'a' + 10 : (d >= 'A' && d <= 'F') ? d - 'A' + 10 : -1;
            if (v < 0) { giveUp(); return; }
            sz = sz * 16 + (uint64_t)v;
          }
          if (sz == 0) st_ = St::Trailers; else { remaining_ = sz + 2; st_ = St::ChunkData; }
        }
        buf_.clear();
        break;
      }
      case St::ChunkData: {
        uint64_t take = remaining_ < n - i ? remaining_ : n - i;
        remaining_ -= take; i += (size_t)take;
        if (remaining_ == 0) st_ = St::ChunkSize;
        break;
      }
    }
  }
}

std::optional<SniffedRequest> HttpReqSniffer::takeRequest() {
  if (pending_.empty()) return std::nullopt;
  SniffedRequest r = std::move(pending_.front());
  pending_.pop_front();
  return r;
}

void HttpReqSniffer::noteResponseStarted() {
  if (!awaiting_) return;
  awaiting_ = false;
  if (outstanding_ > 0) outstanding_--;
}

}  // namespace insp
