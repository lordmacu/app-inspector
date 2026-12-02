#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <sstream>
#include "doctest.h"
#include "nativescan.h"

using namespace insp;

static std::string readSample() {
  const char* dir = std::getenv("INSPECTOR_TEST_DATA");
  std::ifstream f(std::string(dir ? dir : "agent/test/data") + "/maps-sample.txt");
  std::stringstream ss;
  ss << f.rdbuf();
  return ss.str();
}

static bool has(const std::vector<NativeLib>& v, NativeKind k, const std::string& name) {
  for (const NativeLib& l : v) if (l.kind == k && l.name == name) return true;
  return false;
}

TEST_CASE("maps-sample: clasifica") {
  std::string m = readSample();
  REQUIRE(!m.empty());
  std::vector<NativeLib> v = scanMaps(m);
  CHECK(has(v, NativeKind::Flutter, "libflutter.so"));
  CHECK(has(v, NativeKind::DartAot, "libapp.so"));
  CHECK(has(v, NativeKind::Cronet, "libcronet.119.0.so"));
  CHECK(has(v, NativeKind::OwnSsl, "libssl.so"));
  CHECK(has(v, NativeKind::Unity, "libunity.so"));
  CHECK(has(v, NativeKind::WebView, "libwebviewchromium.so"));
  CHECK(v.size() == 6);  // libapp.so de /system/framework no cuenta
}

TEST_CASE("libssl del sistema y de apex no cuentan") {
  CHECK(scanPaths({"/system/lib64/libssl.so", "/apex/com.android.conscrypt/lib64/libcrypto.so", "/vendor/lib64/libssl.so",
                   "/system/lib64/libc.so"}).empty());
  CHECK(scanPaths({"/data/app/x/lib/arm64/libcrypto.so"}).size() == 1);
  CHECK(scanPaths({"/system/framework/libapp.so"}).empty());
}

TEST_CASE("varios mapeos del mismo archivo = una entrada") {
  std::vector<NativeLib> v = scanMaps(readSample());
  size_t cronet = 0;
  for (const NativeLib& l : v) if (l.kind == NativeKind::Cronet) cronet++;
  CHECK(cronet == 1);
  CHECK(pathsFromMaps("1-2 r--p 0 00:00 1  /a/b.so\n3-4 r-xp 0 00:00 1  /a/b.so\n5-6 rw-p 0 00:00 0  [anon:x]\n5-6 rw-p 0 00:00 0\n").size() == 1);
}

TEST_CASE("dlpi_name dentro del APK (base.apk!/lib/…)") {
  std::vector<std::string> p = pathsFromMaps("1-2 r--p 0 fd:21 7  /data/app/~~a/com.x-1/base.apk\n");
  p.push_back("/data/app/~~a/com.x-1/base.apk!/lib/arm64-v8a/libcronet_fx.so");
  std::vector<NativeLib> v = scanPaths(p);
  REQUIRE(v.size() == 1);
  CHECK(v[0].kind == NativeKind::Cronet);
  CHECK(v[0].name == "libcronet_fx.so");
  CHECK(scanPaths({"/data/app/~~a/com.x-1/base.apk!/lib/arm64-v8a/libapp.so"}).size() == 1);
}
