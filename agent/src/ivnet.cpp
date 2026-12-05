#include "ivnet.h"

#include <android/log.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cstring>
#include <mutex>
#include <vector>

#include "emitter.h"
#include "hooks.h"
#include "hooktable.h"
#include "ivvalue.h"
#include "netcore.h"
#include "wire.h"

namespace insp {

namespace {

// Nunca se liberan (ningun destructor estatico corre bajo un callback al salir). Orden de locks: gMu y gPeerMu nunca anidados.
std::mutex gMu;
NetCore& gCore = *new NetCore;
std::atomic<bool> gActive{false};
std::atomic<bool> gCanForce{false};
char gNoRef;   // tag de una conexion seguida sin objeto (NIO): no hay weak ref que soltar

constexpr size_t kServeChunk = 64 * 1024;   // tope de un trozo servido (el app puede pedir mas; read() admite menos)
constexpr size_t kWriteChunk = 4096;

void publish() { gActive.store(gCore.active(), std::memory_order_release); }

// Con gMu: suelta las weak refs de las conexiones que salieron (el hilo servidor no tiene JNIEnv a mano).
void purge(JNIEnv* jni) {
  for (void* t : gCore.released())
    if (t != &gNoRef) jni->DeleteWeakGlobalRef(static_cast<jweak>(t));
  gCore.released().clear();
}

JavaVM* gVm = nullptr;

// Con gMu, desde el hilo servidor (clear): igual que ivRulesClearAll, el JNIEnv sale de GetEnv; si no hay, queda para despues.
void purgeServer() {
  JNIEnv* jni = nullptr;
  if (gVm && gVm->GetEnv(reinterpret_cast<void**>(&jni), JNI_VERSION_1_6) == JNI_OK && jni) purge(jni);
}

// Con gMu: true si objId esta seguido y es este objeto. Si no esta y `create` (escritura con reglas), lo empieza a seguir.
bool identify(JNIEnv* jni, uint64_t objId, jobject conn, bool tls, bool nio, bool create, std::vector<NetEvent>& ev) {
  void* t = gCore.tag(objId);
  if (t) {
    if (!conn || t == &gNoRef || jni->IsSameObject(static_cast<jweak>(t), conn)) return true;
    if (!jni->IsSameObject(static_cast<jweak>(t), nullptr)) {   // otra conexion viva con el mismo objId
      gCore.markAmbiguous(objId, ev);
      return false;
    }
    // el objeto anterior murio: es otra conexion (se empieza de cero)
  }
  if (!create || gCore.rules() == 0) return false;
  void* tag = &gNoRef;
  if (conn) {
    jweak w = jni->NewWeakGlobalRef(conn);
    if (!w) { if (jni->ExceptionCheck()) jni->ExceptionClear(); return false; }
    tag = w;
  }
  if (!gCore.track(objId, tag, tls, nio)) {
    if (tag != &gNoRef) jni->DeleteWeakGlobalRef(static_cast<jweak>(tag));
    return false;
  }
  return true;
}

void emitEvent(uint8_t kind, uint16_t rule, uint64_t objId, std::string_view detail) {
  std::vector<uint8_t> f;   // propio: no pisa la trama HOOK que el hilo puede tener a medio armar
  WireWriter w(f);
  writeIvEvent(w, hookNowNanos(), static_cast<uint32_t>(gettid()), kind, rule, objId, detail);
  emit(f.data(), f.size(), Channel::Hooks);
}

void emitEvents(const std::vector<NetEvent>& ev) {
  for (const NetEvent& e : ev) emitEvent(e.kind, e.rule, e.objId, e.detail);
}

int ivReadHook() {
  static const int id = [] {
    size_t n = 0;
    const HookSpec* t = hookTable(&n);
    for (size_t i = 0; i < n; i++)
      if (std::strcmp(t[i].name, kNetIvReadName) == 0 && (t[i].flags & kHookVirtual)) return static_cast<int>(i);
    return -1;
  }();
  return id;
}

// HOOK sintetico net.iv.read: el trozo servido como lectura entrante de la conexion (fase 1, como tls.read).
void emitServed(uint64_t objId, const uint8_t* p, int n) {
  int id = ivReadHook();
  if (id < 0 || hooksUnavailable(static_cast<uint16_t>(id))) return;
  HookFrameBusy busy;
  std::vector<uint8_t>& f = hookFrameBuf();
  WireWriter w(f);
  w.begin(MSG_HOOK); w.u64(hookNowNanos()); w.u32(static_cast<uint32_t>(gettid())); w.u16(static_cast<uint16_t>(id));
  w.u8(1); w.u64(objId); w.u8(1);
  w.valueBytes(p, static_cast<size_t>(n), hookValueCap(currentMaxBytes(), 1, kHookRingBytes));
  w.end();
  if (!emit(f.data(), f.size(), Channel::Hooks)) hooksNoteDrop(static_cast<uint16_t>(id));
  hookFrameDone();
}

void clearExc(JNIEnv* jni) { if (jni->ExceptionCheck()) jni->ExceptionClear(); }

// --- ALPN ---

struct PeerFields { jclass cls; jfieldID host, port; };
std::mutex gPeerMu;
PeerFields gPeer[8];
size_t gPeerN = 0;

// Campo de instancia declarado en k o en sus superclases (por JVMTI: sin NoSuchFieldError).
jfieldID scanField(jvmtiEnv* ti, JNIEnv* jni, jclass k, const char* name, const char* sig) {
  jclass cur = static_cast<jclass>(jni->NewLocalRef(k));
  for (int depth = 0; cur && depth < 16; depth++) {
    jint n = 0;
    jfieldID* fs = nullptr;
    jfieldID found = nullptr;
    if (ti->GetClassFields(cur, &n, &fs) == JVMTI_ERROR_NONE) {
      for (jint i = 0; i < n && !found; i++) {
        char *nm = nullptr, *sg = nullptr;
        if (ti->GetFieldName(cur, fs[i], &nm, &sg, nullptr) != JVMTI_ERROR_NONE) continue;
        jint mods = 0;
        if (std::strcmp(nm, name) == 0 && std::strcmp(sg, sig) == 0 &&
            ti->GetFieldModifiers(cur, fs[i], &mods) == JVMTI_ERROR_NONE && !(mods & 0x0008))
          found = fs[i];
        ti->Deallocate(reinterpret_cast<unsigned char*>(nm));
        ti->Deallocate(reinterpret_cast<unsigned char*>(sg));
      }
      ti->Deallocate(reinterpret_cast<unsigned char*>(fs));
    }
    if (found) { jni->DeleteLocalRef(cur); return found; }
    jclass sup = jni->GetSuperclass(cur);
    jni->DeleteLocalRef(cur);
    cur = sup;
  }
  if (cur) jni->DeleteLocalRef(cur);
  return nullptr;
}

// host[:puerto] del socket Conscrypt (peerHostname / peerPort de AbstractConscryptSocket), como la autoridad de la URL.
bool peerOf(jvmtiEnv* ti, JNIEnv* jni, jobject socket, std::string& out) {
  jclass k = jni->GetObjectClass(socket);
  if (!k) return false;
  PeerFields pf{nullptr, nullptr, nullptr};
  {
    std::lock_guard<std::mutex> g(gPeerMu);
    for (size_t i = 0; i < gPeerN && !pf.cls; i++)
      if (jni->IsSameObject(gPeer[i].cls, k)) pf = gPeer[i];
    if (!pf.cls) {
      pf.host = scanField(ti, jni, k, "peerHostname", "Ljava/lang/String;");
      pf.port = scanField(ti, jni, k, "peerPort", "I");
      pf.cls = k;
      if (gPeerN < 8) {
        jclass gk = static_cast<jclass>(jni->NewGlobalRef(k));
        if (gk) gPeer[gPeerN++] = {gk, pf.host, pf.port};
        clearExc(jni);
      }
    }
  }
  if (!pf.host) return false;
  auto s = static_cast<jstring>(jni->GetObjectField(socket, pf.host));
  if (!s) return false;
  jsize len = jni->GetStringLength(s), ulen = jni->GetStringUTFLength(s);
  if (len <= 0 || ulen > 1024) return false;
  std::string host(static_cast<size_t>(ulen) + 1, '\0');   // + el NUL que ART puede escribir
  jni->GetStringUTFRegion(s, 0, len, &host[0]);
  if (jni->ExceptionCheck()) { jni->ExceptionClear(); return false; }
  host.resize(static_cast<size_t>(ulen));
  jint port = pf.port ? jni->GetIntField(socket, pf.port) : 0;
  out = host.find(':') != std::string::npos && host[0] != '[' ? "[" + host + "]" : host;   // IPv6 entre corchetes
  if (port > 0) out += ":" + std::to_string(port);
  return true;
}

struct AlpnClasses { jclass string, stringArr, bytes, params; jfieldID protocols; };
const AlpnClasses& alpnClasses(JNIEnv* jni) {
  static const AlpnClasses c = [jni] {
    AlpnClasses r{globalClass(jni, "java/lang/String"), globalClass(jni, "[Ljava/lang/String;"), globalClass(jni, "[B"),
                  globalClass(jni, "javax/net/ssl/SSLParameters"), nullptr};
    if (r.params) {
      r.protocols = jni->GetFieldID(r.params, "applicationProtocols", "[Ljava/lang/String;");
      clearExc(jni);
    }
    return r;
  }();
  return c;
}

bool isH2(JNIEnv* jni, jobject s) {
  if (!s || jni->GetStringLength(static_cast<jstring>(s)) != 2) return false;
  jchar ch[2] = {0, 0};
  jni->GetStringRegion(static_cast<jstring>(s), 0, 2, ch);
  return !jni->ExceptionCheck() && ch[0] == 'h' && ch[1] == '2';
}

// String[] sin "h2" (arreglo nuevo), o nullptr si no habia "h2" o no se pudo.
jobject stripH2Strings(JNIEnv* jni, const AlpnClasses& k, jobject arr) {
  if (!arr || !k.string || !k.stringArr || !jni->IsInstanceOf(arr, k.stringArr)) return nullptr;
  auto a = static_cast<jobjectArray>(arr);
  jsize n = jni->GetArrayLength(a);
  if (n <= 0 || n > 64) return nullptr;
  std::vector<jobject> keep;
  for (jsize i = 0; i < n; i++) {
    jobject e = jni->GetObjectArrayElement(a, i);
    if (jni->ExceptionCheck()) { jni->ExceptionClear(); return nullptr; }
    if (!isH2(jni, e)) keep.push_back(e);
  }
  clearExc(jni);
  if (keep.size() == static_cast<size_t>(n)) return nullptr;
  jobjectArray out = jni->NewObjectArray(static_cast<jsize>(keep.size()), k.string, nullptr);
  if (!out) { clearExc(jni); return nullptr; }
  for (size_t i = 0; i < keep.size(); i++) jni->SetObjectArrayElement(out, static_cast<jsize>(i), keep[i]);
  if (jni->ExceptionCheck()) { jni->ExceptionClear(); return nullptr; }
  return out;
}

// byte[] en formato de cable ALPN (largo + nombre) sin la entrada "\x02h2", o nullptr si no estaba o esta mal formado.
jobject stripH2Bytes(JNIEnv* jni, const AlpnClasses& k, jobject arr) {
  if (!arr || !k.bytes || !jni->IsInstanceOf(arr, k.bytes)) return nullptr;
  auto a = static_cast<jbyteArray>(arr);
  jsize n = jni->GetArrayLength(a);
  if (n <= 0 || n > 4096) return nullptr;
  std::vector<uint8_t> in(static_cast<size_t>(n)), out;
  jni->GetByteArrayRegion(a, 0, n, reinterpret_cast<jbyte*>(in.data()));
  if (jni->ExceptionCheck()) { jni->ExceptionClear(); return nullptr; }
  for (size_t i = 0; i < in.size();) {
    size_t l = in[i];
    if (l == 0 || i + 1 + l > in.size()) return nullptr;
    if (!(l == 2 && in[i + 1] == 'h' && in[i + 2] == '2')) out.insert(out.end(), in.begin() + i, in.begin() + i + 1 + l);
    i += 1 + l;
  }
  if (out.size() == in.size()) return nullptr;
  jbyteArray r = jni->NewByteArray(static_cast<jsize>(out.size()));
  if (!r) { clearExc(jni); return nullptr; }
  jni->SetByteArrayRegion(r, 0, static_cast<jsize>(out.size()), reinterpret_cast<const jbyte*>(out.data()));
  if (jni->ExceptionCheck()) { jni->ExceptionClear(); return nullptr; }
  return r;
}

}  // namespace

bool ivnetActive() { return gActive.load(std::memory_order_acquire); }

void ivnetOnWrite(JNIEnv* jni, uint64_t objId, const uint8_t* p, size_t n, bool tls, jobject conn) {
  if (!ivnetActive() || !objId || !n) return;
  std::vector<NetEvent> ev;
  {
    std::lock_guard<std::mutex> g(gMu);
    purge(jni);
    if (identify(jni, objId, conn, tls, false, true, ev)) gCore.onWrite(objId, p, n, ev);
    publish();
  }
  emitEvents(ev);
}

void ivnetOnNioWrite(JNIEnv* jni, uint64_t objId, const uint8_t* p, size_t n, bool tls, bool lost) {
  if (!ivnetActive() || !objId) return;
  std::vector<NetEvent> ev;
  {
    std::lock_guard<std::mutex> g(gMu);
    purge(jni);
    if (identify(jni, objId, nullptr, tls, true, !lost, ev)) {
      if (lost) gCore.markUnsafe(objId);
      else gCore.onWrite(objId, p, n, ev);
    }
    publish();
  }
  emitEvents(ev);
}

void ivnetOnWriteLost(uint64_t objId) {
  if (!ivnetActive()) return;
  std::lock_guard<std::mutex> g(gMu);
  if (objId) gCore.markUnsafe(objId);
  else gCore.markAllUnsafe();
}

bool ivnetOnReadEntry(jvmtiEnv* ti, JNIEnv* jni, jthread th, uint64_t objId, jbyteArray buf, jint off, jint len, jobject conn) {
  if (!ivnetActive() || !objId || !buf) return false;
  jsize alen = jni->GetArrayLength(buf);
  if (off < 0 || len < 0 || off > alen - len) return false;   // la lectura real lanza su IndexOutOfBounds
  std::vector<NetEvent> ev;
  std::vector<uint8_t> tmp;
  NetCore::ReadOut out;
  bool serve = false;
  {
    std::lock_guard<std::mutex> g(gMu);
    purge(jni);
    if (identify(jni, objId, conn, false, false, false, ev)) {
      size_t want = std::min({static_cast<size_t>(len), gCore.servedLeft(objId), kServeChunk});
      tmp.resize(want ? want : 1);
      int cap = want ? static_cast<int>(want) : (len > 0 ? 1 : 0);   // sin respuesta en curso solo cabe el fin (-1)
      serve = gCore.onRead(objId, tmp.data(), cap, out);
    }
    publish();
  }
  emitEvents(ev);
  if (!serve) return false;
  if (out.n > 0) {
    jni->SetByteArrayRegion(buf, off, out.n, reinterpret_cast<const jbyte*>(tmp.data()));
    if (jni->ExceptionCheck()) jni->ExceptionClear();
  }
  jvmtiError e = ti->ForceEarlyReturnInt(th, out.n);
  if (e != JVMTI_ERROR_NONE) {   // no se pudo: se abandona la respuesta y la app lee lo real
    {
      std::lock_guard<std::mutex> g(gMu);
      gCore.dropServed(objId);
      publish();
    }
    emitEvent(8, out.event.rule, objId, "ForceEarlyReturnInt fallo (" + std::to_string(static_cast<int>(e)) + ")");
    return false;
  }
  if (out.first) emitEvent(out.event.kind, out.event.rule, objId, out.event.detail);
  if (out.n > 0) emitServed(objId, tmp.data(), out.n);
  return true;
}

void ivnetOnAlpnEntry(jvmtiEnv* ti, JNIEnv* jni, jthread th, jobject socket, int variant) {
  if (!ivnetActive() || !socket) return;
  {
    std::lock_guard<std::mutex> g(gMu);
    if (gCore.rules() == 0) return;
  }
  std::string hostPort;
  if (!peerOf(ti, jni, socket, hostPort)) return;
  {
    std::lock_guard<std::mutex> g(gMu);
    if (!gCore.mayMatchHost(hostPort)) return;
  }
  // arg0 de un metodo de instancia: this esta en maxLocals - argsSize, los argumentos despues.
  jmethodID m = nullptr;
  jlocation loc = 0;
  jint maxLocals = 0, argsSize = 0;
  if (ti->GetFrameLocation(th, 0, &m, &loc) != JVMTI_ERROR_NONE || ti->GetMaxLocals(m, &maxLocals) != JVMTI_ERROR_NONE ||
      ti->GetArgumentsSize(m, &argsSize) != JVMTI_ERROR_NONE || argsSize < 2)
    return;
  jint slot = maxLocals - argsSize + 1;
  jobject arg = nullptr;
  if (ti->GetLocalObject(th, 0, slot, &arg) != JVMTI_ERROR_NONE || !arg) return;
  const AlpnClasses& k = alpnClasses(jni);
  bool changed = false;
  if (variant == 0) {
    if (k.params && k.protocols && jni->IsInstanceOf(arg, k.params)) {
      jobject nw = stripH2Strings(jni, k, jni->GetObjectField(arg, k.protocols));
      if (nw) {
        jni->SetObjectField(arg, k.protocols, nw);
        changed = !jni->ExceptionCheck();
        clearExc(jni);
      }
    }
  } else {
    jobject nw = variant == 1 ? stripH2Strings(jni, k, arg) : stripH2Bytes(jni, k, arg);
    changed = nw && ti->SetLocalObject(th, 0, slot, nw) == JVMTI_ERROR_NONE;
  }
  if (!changed) return;
  jint h = 0;
  uint64_t objId = ti->GetObjectHashCode(socket, &h) == JVMTI_ERROR_NONE ? static_cast<uint32_t>(h) : 0;
  size_t colon = hostPort.rfind(':');
  std::string host = colon != std::string::npos && hostPort.back() != ']' ? hostPort.substr(0, colon) : hostPort;
  static const char* const kWhat[] = {"setSSLParameters", "setApplicationProtocols", "setAlpnProtocols"};
  __android_log_print(ANDROID_LOG_INFO, "inspector", "red: ALPN sin h2 en %s (%s)", hostPort.c_str(), kWhat[variant == 0 ? 0 : variant == 1 ? 1 : 2]);
  emitEvent(4, 0, objId, host);
}

void ivnetSetCanForceReturn(bool on) { gCanForce.store(on); }

uint8_t ivnetRuleSet(const IvCmd& cmd, std::string& msg) {
  if (!gCanForce.load()) { msg = "sin can_force_early_return"; return 2; }
  NetRule r;
  r.id = cmd.id;
  r.method = cmd.httpMethod;
  r.pattern = cmd.pattern;
  r.once = (cmd.flags & 1) != 0;
  r.body = cmd.body;
  std::lock_guard<std::mutex> g(gMu);
  uint8_t st = gCore.setRule(std::move(r), msg);
  publish();
  return st;
}

void ivnetSetVm(JavaVM* vm) { gVm = vm; }

bool ivnetRuleClear(uint16_t id) {
  std::lock_guard<std::mutex> g(gMu);
  bool ok = gCore.clearRule(id);
  purgeServer();
  publish();
  return ok;
}

void ivnetClearAll() {
  std::lock_guard<std::mutex> g(gMu);
  gCore.clearAll();
  purgeServer();  // sin reglas los ganchos salen antes de purge(): nadie mas soltaria estas weak refs
  publish();
}

size_t ivnetRuleCount() {
  std::lock_guard<std::mutex> g(gMu);
  return gCore.rules();
}

bool ivnetAlpnDegrading() { return ivnetRuleCount() > 0; }

}  // namespace insp
