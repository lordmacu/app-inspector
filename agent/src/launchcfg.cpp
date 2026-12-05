#include "launchcfg.h"

#include <cstdio>

namespace insp {

namespace {

bool blank(char c) { return c == ' ' || c == '\t' || c == '\r'; }

std::string_view trim(std::string_view v) {
  while (!v.empty() && blank(v.front())) v.remove_prefix(1);
  while (!v.empty() && blank(v.back())) v.remove_suffix(1);
  return v;
}

}  // namespace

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
