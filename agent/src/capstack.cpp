#include "capstack.h"

namespace insp {

std::string frameText(const std::string& cls, const std::string& m, const std::string& sig, int line) {
  return cls + "|" + m + "|" + sig + "|" + std::to_string(line);
}

std::string joinFrames(const std::vector<std::string>& frames) {
  std::string out;
  for (size_t i = 0; i < frames.size(); i++) {
    if (i) out += '\n';
    out += frames[i];
  }
  return out;
}

}  // namespace insp

namespace insp {

size_t stackBudget(uint32_t bytes) {
  size_t room = bytes > kStackHeaderMargin ? bytes - kStackHeaderMargin : 0;
  return room < kStackMaxBytes ? room : kStackMaxBytes;
}

std::string fitFrames(const std::vector<std::string>& frames, size_t budget, bool& truncated) {
  size_t total = 0;
  for (size_t i = 0; i < frames.size(); i++) total += frames[i].size() + (i ? 1 : 0);
  bool all = !truncated && total <= budget;  // un corte previo (plazo) obliga a reservar sitio para el marcador
  // shortcut: con budget < 3 ni el marcador cabe y sale "" (inalcanzable con los defaults; kCopyCut delata el corte), subir si hace falta.
  size_t cap = all ? budget : (budget > kStackMarker.size() + 1 ? budget - kStackMarker.size() - 1 : 0);
  std::string out;
  for (const std::string& f : frames) {
    size_t need = f.size() + (out.empty() ? 0 : 1);
    if (out.size() + need > cap) { all = false; break; }
    if (!out.empty()) out += '\n';
    out += f;
  }
  if (!all) truncated = true;
  // marcador final de corte: el render lo tolera; solo si cabe
  if (truncated && out.size() + (out.empty() ? 0 : 1) + kStackMarker.size() <= budget)  // el salto solo cuenta tras un marco
    out += (out.empty() ? "" : "\n") + kStackMarker;
  return out;
}

}  // namespace insp
