#include "launchcfg.h"

#include <cstdio>
#include <cstdlib>

namespace insp {

namespace {

bool blank(char c) { return c == ' ' || c == '\t' || c == '\r'; }

std::string_view trim(std::string_view v) {
  while (!v.empty() && blank(v.front())) v.remove_prefix(1);
  while (!v.empty() && blank(v.back())) v.remove_suffix(1);
  return v;
}

// Parte v por '|' en a lo sumo max campos (el ultimo se queda con el resto).
std::vector<std::string_view> splitBar(std::string_view v, size_t max) {
  std::vector<std::string_view> out;
  while (out.size() + 1 < max) {
    size_t p = v.find('|');
    if (p == std::string_view::npos) break;
    out.push_back(v.substr(0, p));
    v.remove_prefix(p + 1);
  }
  out.push_back(v);
  return out;
}

// Entero decimal completo dentro de [lo, hi].
bool num(std::string_view s, long lo, long hi, long& out) {
  if (s.empty() || s.size() > 11) return false;
  std::string t(s);
  char* end = nullptr;
  long n = std::strtol(t.c_str(), &end, 10);
  if (!end || *end || n < lo || n > hi) return false;
  out = n;
  return true;
}

}  // namespace

bool parseNhookLine(std::string_view v, NhookLine& out) {
  auto f = splitBar(v, 6);  // el 6o campo (all) es opcional: una linea de 5 (cliente/cfg viejo) sigue valiendo
  long hw = 0, mh = 0, all = 0;
  if ((f.size() != 5 && f.size() != 6) || f[0].empty() || f[1].empty() || !num(f[3], 0, 1, hw) || !num(f[4], 1, 65535, mh)) return false;
  if (f.size() == 6 && !num(f[5], 0, 1, all)) return false;
  out.module = std::string(f[0]);
  out.loc = std::string(f[1]);
  out.dump = std::string(f[2]);
  out.hw = hw == 1;
  out.maxHits = static_cast<uint16_t>(mh);
  out.all = all == 1;
  return true;
}

bool parseBpLine(std::string_view v, BpLine& out) {
  auto f = splitBar(v, 7);
  long line = 0, flags = 0, to = 0;
  if (f.size() != 7 || f[0].size() < 3 || f[0].front() != 'L' || f[0].back() != ';' || f[1].empty() || f[2].empty() ||
      !num(f[3], -1, 0x7FFFFFFF, line) || !num(f[4], 0, 3, flags) || !num(f[5], 0, 600000, to))
    return false;
  out.classSig = std::string(f[0]);
  out.method = std::string(f[1]);
  out.sig = std::string(f[2]);
  out.line = static_cast<int32_t>(line);
  out.flags = static_cast<uint8_t>(flags);
  out.timeoutMs = static_cast<uint32_t>(to);
  out.cond = std::string(f[6]);
  return true;
}

LaunchConfig parseLaunchConfig(std::string_view text) {
  LaunchConfig c;
  while (!text.empty()) {
    size_t e = text.find('\n');
    std::string_view l = trim(text.substr(0, e));
    text = e == std::string_view::npos ? std::string_view() : text.substr(e + 1);
    if (l.empty() || l[0] == '#') continue;
    size_t sp = l.find_first_of(" \t");
    std::string_view key = l.substr(0, sp);
    std::string_view v = sp == std::string_view::npos ? std::string_view() : trim(l.substr(sp + 1));
    if (v.empty()) { c.badLines++; continue; }
    if (key == "hook") {
      if (c.hooks.size() < kLaunchMaxHooks) c.hooks.emplace_back(v);
      else c.badLines++;
    } else if (key == "watch") {
      if (c.watches.size() < kLaunchMaxWatches) c.watches.emplace_back(v);
      else c.badLines++;
    } else if (key == "nhook") {
      if (c.nhooks.size() < kLaunchMaxNhooks) c.nhooks.emplace_back(v);
      else c.badLines++;
    } else if (key == "bp") {
      if (c.bps.size() < kLaunchMaxBps) c.bps.emplace_back(v);
      else c.badLines++;
    } else if (key == "inc") {
      c.include.emplace_back(v);
    } else if (key == "exc") {
      c.exclude.emplace_back(v);
    } else if (key == "allow" && v == "call") {
      c.allowCall = true;
    } else if (key == "allow" && v == "intervene") {
      c.allowIntervene = true;
    } else if (key == "frameworks" && v == "on") {
      c.frameworks = true;
    } else {
      c.badLines++;
    }
  }
  return c;
}

bool readLaunchConfigFile(const char* path, std::string& out) {
  FILE* f = std::fopen(path, "re");
  if (!f) return false;
  out.assign(kLaunchMaxBytes + 1, '\0');
  size_t n = std::fread(&out[0], 1, out.size(), f);
  std::fclose(f);
  out.resize(n);
  return n <= kLaunchMaxBytes;
}

}  // namespace insp
