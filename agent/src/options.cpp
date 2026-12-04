#include "options.h"

namespace insp {

static int parseUid(std::string_view v) {
  if (v.empty() || v.size() > 9) return -1;
  int n = 0;
  for (char c : v) { if (c < '0' || c > '9') return -1; n = n * 10 + (c - '0'); }
  return n;
}

Options parseOptions(std::string_view s) {
  Options o;
  while (!s.empty()) {
    size_t e = s.find(';');
    std::string_view kv = s.substr(0, e);
    s = e == std::string_view::npos ? std::string_view() : s.substr(e + 1);
    size_t eq = kv.find('=');
    if (eq == std::string_view::npos) continue;
    std::string_view k = kv.substr(0, eq), v = kv.substr(eq + 1);
    if (k == "uid") o.uid = parseUid(v);
    else if (k == "proc") o.process = std::string(v);
    else if (k == "trace") o.traceFromStart = v == "1";
    else if (k == "main") o.traceMain = v == "1";
    else if (k == "exc" && (v == "0" || v == "1" || v == "2")) o.exc = v[0] - '0';
    else if (k == "hooks" && (v == "0" || v == "1")) o.hooks = v == "1";
    else if (k == "stats" && (v == "0" || v == "1")) o.stats = v == "1";
    else if (k == "nativetls" && (v == "0" || v == "1")) o.nativeTls = v == "1";
    else if (k == "memcap") o.memCapModule = std::string(v);
    else if (k == "webviewdbg" && (v == "0" || v == "1")) o.webviewDbg = v == "1";
    else if (k == "cfg") o.cfgPath = std::string(v);
    else if (k == "inc") {
      o.include.clear();
      while (!v.empty()) {
        size_t c = v.find(',');
        if (c != 0) o.include.emplace_back(v.substr(0, c));
        v = c == std::string_view::npos ? std::string_view() : v.substr(c + 1);
      }
    }
  }
  return o;
}

}  // namespace insp
