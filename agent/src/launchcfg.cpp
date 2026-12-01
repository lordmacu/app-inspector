#include "launchcfg.h"

#include <cstdio>

namespace insp {

LaunchConfig parseLaunchConfig(std::string_view text) {
  LaunchConfig c;
  while (!text.empty()) {
    size_t e = text.find('\n');
    std::string_view l = text.substr(0, e);
    text = e == std::string_view::npos ? std::string_view() : text.substr(e + 1);
    if (!l.empty() && l.back() == '\r') l.remove_suffix(1);
    size_t s = l.find_first_not_of(' ');
    if (s == std::string_view::npos || l[s] == '#') continue;
    size_t sp = l.find(' ');
    std::string_view key = l.substr(0, sp);
    std::string_view v = sp == std::string_view::npos ? std::string_view() : l.substr(sp + 1);
    if (v.empty()) { c.badLines++; continue; }
    if (key == "hook") {
      if (c.hooks.size() < kLaunchMaxHooks) c.hooks.emplace_back(v);
      else c.badLines++;
    } else if (key == "inc") {
      c.include.emplace_back(v);
    } else if (key == "exc") {
      c.exclude.emplace_back(v);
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
