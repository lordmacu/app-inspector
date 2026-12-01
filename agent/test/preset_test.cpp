#include <cstdlib>
#include <fstream>
#include <string>
#include <vector>

#include "doctest.h"
#include "filter.h"

// Archivo dorado compartido con el test de Kotlin (PresetGoldenTest): agent/test/data/preset.txt.
// tools/native-test.ps1 lo sube a /data/local/tmp/agent_test_data (o la ruta de INSPECTOR_TEST_DATA).
TEST_CASE("preset app == archivo dorado") {
  const char* dir = std::getenv("INSPECTOR_TEST_DATA");
  std::string path = std::string(dir ? dir : "/data/local/tmp/agent_test_data") + "/preset.txt";
  std::ifstream in(path);
  REQUIRE_MESSAGE(in.good(), "falta " << path);
  std::vector<std::string> golden;
  for (std::string line; std::getline(in, line);) {
    while (!line.empty() && (line.back() == '\r' || line.back() == ' ')) line.pop_back();
    if (line.empty() || line[0] == '#') continue;
    golden.push_back(line);
  }
  CHECK(golden == insp::Filter::appExclude());
}
