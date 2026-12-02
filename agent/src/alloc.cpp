#include "alloc.h"

#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <cstdlib>
#include <deque>
#include <mutex>
#include <string>
#include <unordered_map>

#include "classreg.h"
#include "emitter.h"
#include "memthread.h"

namespace insp {

namespace {
constexpr int kProbe = 256;
thread_local const AllocTable* tOwner;  // trivial: seguro en cualquier hilo, tambien al morir
thread_local uint64_t tGen;
thread_local uint32_t tCount, tPick, tRng;
thread_local bool tSkip, tIn;
std::atomic<bool> gAvail{false};

uint64_t mix(uint64_t h, uint64_t v) {
  h ^= v + 0x9e3779b97f4a7c15ull + (h << 6) + (h >> 2);
  h *= 0xff51afd7ed558ccdull;
  return h ^ (h >> 33);
}
uint64_t hashKey(const SiteKey& k) {
  uint64_t h = mix(k.n, k.classId);
  for (int i = 0; i < k.n; i++) h = mix(mix(h, reinterpret_cast<uintptr_t>(k.m[i])), static_cast<uint64_t>(k.loc[i]));
  return h;
}
bool same(const SiteKey& a, const SiteKey& b) {
  if (a.classId != b.classId || a.n != b.n) return false;
  for (int i = 0; i < a.n; i++) if (a.m[i] != b.m[i] || a.loc[i] != b.loc[i]) return false;
  return true;
}
uint64_t nowNs() {
  timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return static_cast<uint64_t>(t.tv_sec) * 1000000000ull + static_cast<uint64_t>(t.tv_nsec);
}
}  // namespace

void AllocTable::begin(uint32_t sampleEvery) {
  if (!slots_) slots_ = static_cast<Slot*>(calloc(kSlots, sizeof(Slot)));  // atomics en cero = valor inicial valido
  every_.store(std::max<uint32_t>(sampleEvery, 1));
  total_ = 0; totalBytes_ = 0; sampled_ = 0; lost_ = 0;
  gen_.fetch_add(1, std::memory_order_release);
}

// Exactamente una de cada N por hilo, pero en una posicion al azar de cada bloque de N: con un periodo fijo, un
// bucle que asigna siempre en el mismo orden (Burbuja, [B, Burbuja, ...) caeria siempre en el mismo tipo.
bool AllocTable::sample() noexcept {
  uint64_t g = gen_.load(std::memory_order_relaxed);
  uint32_t n = every_.load(std::memory_order_relaxed);
  if (tOwner != this || tGen != g) {
    tOwner = this; tGen = g; tCount = 0;
    if (tRng == 0) tRng = static_cast<uint32_t>(reinterpret_cast<uintptr_t>(&tRng) >> 4) | 1;
    tRng ^= tRng << 13; tRng ^= tRng >> 17; tRng ^= tRng << 5;
    tPick = tRng % n;
  }
  bool hit = tCount == tPick;
  if (++tCount >= n) {
    tCount = 0;
    tRng ^= tRng << 13; tRng ^= tRng >> 17; tRng ^= tRng << 5;
    tPick = tRng % n;
  }
  return hit;
}

void AllocTable::addTotal(uint64_t bytes) noexcept {
  total_.fetch_add(1, std::memory_order_relaxed);
  totalBytes_.fetch_add(bytes, std::memory_order_relaxed);
}

void AllocTable::add(const SiteKey& k, uint64_t bytes) noexcept {
  uint64_t g = gen_.load(std::memory_order_acquire);
  sampled_.fetch_add(1, std::memory_order_relaxed);
  if (!slots_) { addLost(); return; }
  size_t h = static_cast<size_t>(hashKey(k));
  for (int p = 0; p < kProbe; p++) {
    Slot& s = slots_[(h + static_cast<size_t>(p)) & (kSlots - 1)];
    uint64_t t = s.tag.load(std::memory_order_acquire);
    for (;;) {
      uint64_t tg = t >> 2, st = t & 3;
      if (tg > g) { addLost(); return; }  // ya empezo otra corrida: este callback es de la anterior
      if (tg == g && st == 2) {
        if (!same(s.key, k)) break;  // otro sitio: siguiente casilla
        s.count.fetch_add(1, std::memory_order_relaxed);
        s.bytes.fetch_add(bytes, std::memory_order_relaxed);
        return;
      }
      if (tg == g) { t = s.tag.load(std::memory_order_acquire); continue; }  // otro hilo la esta escribiendo
      if (s.tag.compare_exchange_strong(t, (g << 2) | 1, std::memory_order_acq_rel)) {  // libre o de una corrida vieja
        s.key = k;
        s.count.store(1, std::memory_order_relaxed);
        s.bytes.store(bytes, std::memory_order_relaxed);
        s.tag.store((g << 2) | 2, std::memory_order_release);
        return;
      }
    }
  }
  addLost();
}

AllocTable::Snapshot AllocTable::snapshot() const {
  Snapshot r;
  r.every = every_.load();
  r.total = total_.load(); r.totalBytes = totalBytes_.load(); r.sampled = sampled_.load(); r.lost = lost_.load();
  if (!slots_) return r;
  uint64_t g = gen_.load(std::memory_order_acquire);
  std::unordered_map<uint32_t, ClassRow> byClass;
  for (size_t i = 0; i < kSlots; i++) {
    const Slot& s = slots_[i];
    if (s.tag.load(std::memory_order_acquire) != ((g << 2) | 2)) continue;
    SiteRow row{s.key, s.count.load(), s.bytes.load()};
    r.sites.push_back(row);
    ClassRow& c = byClass[row.key.classId];
    c.classId = row.key.classId; c.count += row.count; c.bytes += row.bytes;
  }
  for (auto& kv : byClass) r.classes.push_back(kv.second);
  auto byBytes = [](const auto& a, const auto& b) { return a.bytes != b.bytes ? a.bytes > b.bytes : a.count > b.count; };
  std::sort(r.classes.begin(), r.classes.end(), byBytes);
  std::sort(r.sites.begin(), r.sites.end(), byBytes);
  return r;
}

AllocTable& allocTable() {
  static AllocTable* t = new AllocTable;  // lo leen callbacks hasta el final del proceso
  return *t;
}

void allocIgnoreThisThread() { tSkip = true; }
void allocSetAvailable(bool on) { gAvail.store(on); }

// Callback: sin JNI que ejecute Java; solo JVMTI de consulta (GetTag/SetTag/GetClassSignature/GetStackTrace).
void JNICALL onVMObjectAlloc(jvmtiEnv* ti, JNIEnv*, jthread thread, jobject, jclass klass, jlong size) {
  if (tSkip || tIn) return;
  tIn = true;
  AllocTable& tab = allocTable();
  try {
    tab.addTotal(static_cast<uint64_t>(size));
    if (tab.sample()) {
      SiteKey k;
      ClassRegistry& reg = classRegistry();
      jlong tag = 0;
      if (ti->GetTag(klass, &tag) == JVMTI_ERROR_NONE) k.classId = reg.idForTag(tag);
      if (!k.classId && tag == 0) {  // clase nunca vista: se registra y se etiqueta una vez
        char* sig = nullptr;
        if (ti->GetClassSignature(klass, &sig, nullptr) == JVMTI_ERROR_NONE && sig) {
          uint32_t id = reg.add(sig);
          if (id && ti->SetTag(klass, reg.tagFor(id)) == JVMTI_ERROR_NONE) k.classId = id;
        }
        if (sig) ti->Deallocate(reinterpret_cast<unsigned char*>(sig));
      }
      jvmtiFrameInfo f[4];
      jint n = 0;
      if (ti->GetStackTrace(thread, 0, 4, f, &n) == JVMTI_ERROR_NONE && n > 0 && n <= 4) {
        k.n = static_cast<uint8_t>(n);
        for (jint i = 0; i < n; i++) { k.m[i] = f[i].method; k.loc[i] = f[i].location; }
      }
      tab.add(k, static_cast<uint64_t>(size));
    }
  } catch (...) { tab.addLost(); }
  tIn = false;
}

// ---- corrida (inspector-mem) ----
namespace {
std::mutex gMu;
uint64_t gOwnerGen = 0;  // conexion que corre (0 = ninguna)
uint32_t gStopReq = 0;   // reqId del ALLOC_STOP pendiente

void dealloc(jvmtiEnv* ti, void* p) { if (p) ti->Deallocate(static_cast<unsigned char*>(p)); }

struct Names { std::string cls, method; };
Names namesOf(jvmtiEnv* ti, JNIEnv* jni, jmethodID m) {
  Names r;
  char* name = nullptr;
  if (ti->GetMethodName(m, &name, nullptr, nullptr) == JVMTI_ERROR_NONE && name) r.method = name;
  dealloc(ti, name);
  jclass k = nullptr;
  if (ti->GetMethodDeclaringClass(m, &k) == JVMTI_ERROR_NONE && k) {
    char* sig = nullptr;
    if (ti->GetClassSignature(k, &sig, nullptr) == JVMTI_ERROR_NONE && sig) r.cls = sig;
    dealloc(ti, sig);
    jni->DeleteLocalRef(k);
  }
  return r;
}

int32_t lineOf(jvmtiEnv* ti, jmethodID m, int64_t loc) {
  jint n = 0;
  jvmtiLineNumberEntry* t = nullptr;
  int32_t line = -1;
  if (ti->GetLineNumberTable(m, &n, &t) == JVMTI_ERROR_NONE && t) {
    jlocation best = -1;
    for (jint i = 0; i < n; i++)
      if (t[i].start_location <= loc && t[i].start_location >= best) { best = t[i].start_location; line = t[i].line_number; }
  }
  dealloc(ti, t);
  return line;
}

constexpr size_t kTopClasses = 2000, kTopSites = 500;
}  // namespace

bool allocStopRequest(uint64_t gen, uint32_t reqId) {
  std::lock_guard<std::mutex> g(gMu);
  if (gOwnerGen == 0 || gOwnerGen != gen || gStopReq != 0) return false;
  gStopReq = reqId;
  return true;
}

void allocRun(jvmtiEnv* ti, JNIEnv* jni, const MemCmd& c) {
  MemReply r(c.gen, c.reqId);
  if (!gAvail.load()) { r.status(2, 0, 0, "asignaciones no soportadas por este agente"); return; }
  if (c.sampleEvery == 0 || c.maxMs == 0) { r.status(6, 0, 0, "cadaN y maxMs tienen que ser mayores que 0"); return; }
  const uint64_t maxNs = static_cast<uint64_t>(std::min<uint32_t>(c.maxMs, 600'000)) * 1'000'000ull;
  AllocTable& tab = allocTable();
  tab.begin(c.sampleEvery);
  {
    std::lock_guard<std::mutex> g(gMu);
    gOwnerGen = c.gen;
    gStopReq = 0;
  }
  uint64_t t0 = nowNs();
  jvmtiError e = ti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_VM_OBJECT_ALLOC, nullptr);
  if (e != JVMTI_ERROR_NONE) {
    { std::lock_guard<std::mutex> g(gMu); gOwnerGen = 0; }
    r.status(4, 0, 0, "no se pudo habilitar VMObjectAlloc: error de JVMTI " + std::to_string(e));
    return;
  }
  bool alive = r.status(0, 0, 0, "");
  while (alive && nowNs() - t0 < maxNs) {
    usleep(20 * 1000);
    if (emitterClientGen() != c.gen) alive = false;
    std::lock_guard<std::mutex> g(gMu);
    if (gStopReq != 0) break;
  }
  ti->SetEventNotificationMode(JVMTI_DISABLE, JVMTI_EVENT_VM_OBJECT_ALLOC, nullptr);
  uint64_t dur = nowNs() - t0;
  uint32_t stopReq;
  {
    std::lock_guard<std::mutex> g(gMu);
    gOwnerGen = 0;  // desde aqui un ALLOC_STOP ya no es de nadie
    stopReq = gStopReq;
    gStopReq = 0;
  }
  if (!alive) return;  // el cliente se fue: no se manda nada
  usleep(50 * 1000);   // callbacks en vuelo que ya pasaron el chequeo del evento
  AllocTable::Snapshot s = tab.snapshot();

  std::deque<std::string> keep;  // estable: los string_view de las tramas apuntan aqui
  static const std::string kUnknown = "(desconocida)";
  ClassRegistry& reg = classRegistry();
  auto sigOf = [&](uint32_t id) -> const std::string& { const std::string* p = reg.sig(id); return p ? *p : kUnknown; };
  std::vector<MemRow> classes;
  for (size_t i = 0; i < s.classes.size() && i < kTopClasses; i++)
    classes.push_back(MemRow{sigOf(s.classes[i].classId), s.classes[i].count, s.classes[i].bytes});
  std::unordered_map<jmethodID, Names> cache;
  std::vector<MemSite> sites;
  for (size_t i = 0; i < s.sites.size() && i < kTopSites; i++) {
    const auto& row = s.sites[i];
    MemSite ms{sigOf(row.key.classId), row.count, row.bytes, {}};
    for (int j = 0; j < row.key.n; j++) {
      auto it = cache.find(row.key.m[j]);
      if (it == cache.end()) it = cache.emplace(row.key.m[j], namesOf(ti, jni, row.key.m[j])).first;
      keep.push_back(it->second.cls);
      keep.push_back(it->second.method);
      ms.frames.push_back(MemFrame{keep[keep.size() - 2], keep.back(), lineOf(ti, row.key.m[j], row.key.loc[j])});
    }
    sites.push_back(std::move(ms));
  }
  std::vector<uint8_t> f;
  WireWriter w(f);
  writeAllocStats(w, c.reqId, 0, dur, s.every, s.total, s.totalBytes, s.sampled, s.lost, classes, sites);
  r.final(f);
  if (stopReq) MemReply(c.gen, stopReq).status(0, 0, 0, "");
}

}  // namespace insp
