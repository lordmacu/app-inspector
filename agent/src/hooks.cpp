#include "hooks.h"

#include <android/log.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cstdio>
#include <deque>
#include <cstring>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <string_view>
#include <unordered_map>
#include <utility>
#include <vector>

#include "bpmux.h"
#include "budget.h"
#include "capstack.h"
#include "dexscan.h"
#include "lines.h"
#include "fieldcache.h"
#include "emitter.h"
#include "hookspec.h"
#include "hookstate.h"
#include "hooktable.h"
#include "ivnet.h"
#include "sslhook.h"
#include "memwire.h"
#include "nativemem.h"
#include "objcopy_jni.h"
#include "ratelimit.h"
#include "sig.h"
#include "statecore.h"
#include "statewatch.h"
#include "values.h"
#include "wire.h"
#include "util.h"

#define HLOG(...) __android_log_print(ANDROID_LOG_INFO, "inspector", __VA_ARGS__)

namespace insp {

namespace {

constexpr int kMaxArmed = 4096;
constexpr int kMaxSaved = 16;
// Presupuesto por trama HOOK: ver hookValueCap (hooktable.h).
constexpr size_t kValueOverhead = 4096;  // cabecera de un valor (firma de clase de un OBJECT, etc.)

// Un metodo con breakpoints puestos. Inmutable una vez publicado (salvo la cache de campos); nunca se libera (el
// jmethodID puede quedar invalido si la clase se descarga, pero entonces no dispara).
struct Armed {
  jmethodID m = nullptr;
  uint16_t hook = 0;
  bool isStatic = false;
  bool entryBp = false;      // breakpoint en la location 0
  bool entryEvent = false;   // emite HOOK fase 0
  bool saveEntry = false;    // el retorno usa estado guardado en la entrada
  bool zeroIsTarget = false; // la location 0 es destino de un salto: suprimir entradas repetidas
  bool track = false;        // apila la entrada en tSaved (saveEntry || zeroIsTarget)
  std::vector<std::string> params;
  std::string ret;
  std::vector<int> slots;  // registro de cada parametro (vacio si no se pudo calcular)
  std::vector<ReturnSite> sites;
  int nVar[2] = {0, 0};  // valores de tamano variable por fase
  // Tope por segundo para ganchos calientes (Log.*, prefs.get, sql): 0 = sin tope. Lo que excede se cuenta como descarte.
  int cap = 0;
  mutable RateWindow rate;
  bool capture = false;        // categoria capture (fase 5): lo atiende captureFire con la especificacion vigente
  std::string sig;             // firma de esta sobrecarga (con firma * cada una tiene la suya)
  jweak cls = nullptr;         // captura: clase que declara el metodo; si se descargo, el jmethodID pudo reutilizarse
  bool wantId = false;         // THIS_ID o ID_FIELD en alguna fase (el objId se fija en la entrada)
  bool dupNative = false;      // claro de la Conscrypt de plataforma: copia de tls.native.* si nativetls cubre su libssl
  jfieldID idField = nullptr;  // ID_FIELD resuelto en la clase del metodo (nullptr: el objId es el de this)
  // Breakpoints puestos de verdad (fase 6): false si su categoria estaba apagada al armar o se apago despues. Lo cambian
  // arm() y hooksSetCategoryEnabled con gArmMu; el callback lo lee para ignorar un disparo de un armado apagado.
  std::atomic<bool> bpOn{false};
  uint8_t iv = 0;              // papel en las reglas de red (fase 7, ivRole): solo ganchos fijos
  uint8_t alpn = 0;            // kIvAlpn: 0 setSSLParameters, 1 setApplicationProtocols, 2 setAlpnProtocols
  bool state = false;          // categoria state (contenedor): objId = etiqueta de this, escritor y agrupador de estado
  bool stateRet = false;       // categoria stateret: el valor devuelto sale como cambio (fase 1) con el llamador y agrupado
  uint16_t stateKey = 0;       // ranura cuya id es la clave del agrupador (stateKeySlot: misma para el mismo nombre)
};

// Tope por segundo de cada gancho async (por metodo armado): medido en Kino, ver
// docs/notes/2026-12-01-ganchos-async-android15.md. Lo que excede se cuenta como descarte (HotCap) y su retorno no sale.
constexpr int kAsyncCap = 500;

// Papel de un gancho fijo en las reglas de red (ivnet.h).
enum : uint8_t { kIvNone = 0, kIvWrite, kIvNioWrite, kIvRead, kIvAlpn };
uint8_t ivRole(const HookSpec& h) {
  std::string_view cat(h.category), name(h.name);
  if (cat == kIvCategory) return kIvAlpn;
  if (cat != "net" || !(h.flags & kHookConn)) return kIvNone;
  if (name == "tls.write" || name == "tcp.write") {
    if (h.onEntry.has(StepOp::ArgBytes) || h.onEntry.has(StepOp::Arg)) return kIvWrite;
    if (h.onReturn.has(StepOp::BufFromEntry)) return kIvNioWrite;
  }
  if (name == "engine.wrap") return kIvNioWrite;
  if ((name == "tls.read" || name == "tcp.read") && h.onReturn.has(StepOp::RetBytesFromEntry)) return kIvRead;
  return kIvNone;
}

// Ganchos que una app puede disparar miles de veces por segundo.
int hotCap(const HookSpec& h) {
  std::string_view cat(h.category), name(h.name);
  if (cat == "log" || cat == "sql" || name == "prefs.get") return 300;
  if (cat == "async") return kAsyncCap;
  return 0;
}

// Ranuras del motor: [0, gCount) = tabla fija (copia de hookTable()); [gCount, gCount + kMaxDynamic) = ganchos
// dinamicos (cfg= y HOOKS_ADD), cada una llena ANTES de publicar su indice (gDynN, mapa de clases, Armed) con release.
// gStatus/gHits/gHitNs/gHookDrops miden gCount + kMaxDynamic. Armed.hook es la ranura; al cable va hookWireId.
constexpr size_t kMaxDynamic = 256;
HookSpec* gTable;
size_t gCount;
std::atomic<size_t> gDynN{0};  // ranuras dinamicas ocupadas (solo crece)
std::mutex gDynMu;             // altas dinamicas: hilo servidor (HOOKS_ADD) y VMInit (cfg=); nunca un callback
std::atomic<uint8_t>* gStatus;
// "Lcom/x/Y;" -> hookIds; solo lectura tras init. Claves string_view sobre gClassNames (estable: reservado una vez):
// ClassPrepare (miles por arranque) busca sin construir un std::string.
std::unordered_map<std::string_view, std::vector<uint16_t>>* gByClass;
std::vector<std::string>* gClassNames;
// Dinamicos: clase interna ("a/B", clave sobre la cadena internada de la ranura, nunca se libera) -> ranuras. Inmutable
// una vez publicado; cada alta publica una copia (copy-on-write; las viejas no se liberan: un ClassPrepare puede estar
// leyendolas). ClassPrepare lo lee sin locks.
struct DynByClass {
  std::unordered_map<std::string_view, std::vector<uint16_t>> m;
};
std::atomic<const DynByClass*> gDynByClass{nullptr};
// hooksInit termino: 0 = aun no, 1 = sin ganchos dinamicos (sin breakpoints o sin evento), 2 = listo.
std::atomic<int> gInitState{0};
bool gIntervene;        // `allow intervene`: se arman los ganchos de categoria "iv" (ALPN)
bool gTestHooks;        // hooksInit: ganchos de prueba armados (solo la fixture); lo lee la idempotencia de los dinamicos
bool gPrepareOk;        // hooksInit pudo habilitar ClassPrepare (sin el, un dinamico de una clase no cargada no se arma)
bool gDefRejected[kMaxDynamic]; // ranura dinamica cuyo HOOK_DEF rechazo el registro (con gDynMu): responde 0xFFFF
size_t slotCount() { return gCount + gDynN.load(std::memory_order_acquire); }
// Capturas (fase 5), por ranura dinamica: la especificacion vigente (pasos y opciones; inmutable, publicada por puntero
// atomico al repetir la linea; las viejas nunca se liberan, tope kMaxCaptureSpecs distintas por proceso), la cubeta de
// fichas y los contadores. gTable[ranura] conserva clase, metodo, firma, categoria y nombre (no cambian).
struct CaptureSpec {
  Extract onEntry, onReturn;
  const CaptureOpts* opts;  // internadas (hookspec.cpp): punteros iguales = opciones iguales
};
constexpr size_t kMaxCaptureSpecs = 1024;
std::deque<CaptureSpec>& gCapSpecs = *new std::deque<CaptureSpec>;  // con gDynMu; direcciones estables
std::atomic<const CaptureSpec*> gCapSpec[kMaxDynamic];
TokenBucket gCapBucket[kMaxDynamic];  // freno por llamadas (porSeg/rafaga): un metodo caliente de copias vacias
ByteBudget gCapBudget[kMaxDynamic];   // el limitador real: 32 KiB/s y 1 MiB de rafaga por gancho (ratelimit.h)
// Reserva del ring (las capturas no dejan sin lugar a los ganchos comunes del hilo ni al presupuesto fuera del ring de
// todos): se admite si quedan 32 KiB libres en el ring ademas de lo que necesita, o si lo pendiente fuera del ring mas
// lo que necesita no pasa de 2 MiB (indirectBytes: aproximacion, cuenta tambien lo de los ganchos comunes).
constexpr size_t kCaptureRingReserve = 32 * 1024, kCaptureIndirectMax = 2u << 20;
CaptureCounters gCapCount[kMaxDynamic];
std::atomic<bool> gAnyCapture{false};  // hay algun gancho capture: el breakpoint busca todos los armados del metodo
std::mutex gArmMu;
std::atomic<Armed*> gArmed[kMaxArmed];
std::atomic<int> gArmedN{0};
bool gLocals;
// Diagnostico (siempre): descartes por gancho. Con stats=1 ademas disparos y tiempo dentro del callback por gancho, y
// ClassPrepare. Se resumen en el log desde el hilo emisor (hooksLogStats), nunca desde un callback.
bool gStats;
std::atomic<uint64_t>* gHits;
std::atomic<uint64_t>* gHitNs;
std::atomic<uint64_t>* gHookDrops;
std::atomic<uint64_t> gPrepareN{0}, gPrepareNs{0};
// stats=1: llamadas y tiempo de las piezas caras de un disparo (GetLocal*, GetFrameCount, armar+encolar la trama) y,
// en las capturas, el disparo entero (kCostCapture, que contiene a los otros tres: los GetLocal* de this/args/ret cuentan
// en kCostLocal y tambien dentro de kCostCapture), la copia del grafo y kCostCapEmit = cobro + emit + releaseHookFrameIfBig.
enum { kCostLocal = 0, kCostFrameCount, kCostEmit, kCostCapture, kCostCopy, kCostCapEmit, kCostKinds };
std::atomic<uint64_t> gCostN[kCostKinds], gCostNs[kCostKinds];
struct Cost {
  int kind;
  uint64_t t0;
  explicit Cost(int k) : kind(k), t0(gStats ? monoNs() : 0) {}
  ~Cost() {
    if (!t0) return;
    gCostN[kind].fetch_add(1, std::memory_order_relaxed);
    gCostNs[kind].fetch_add(monoNs() - t0, std::memory_order_relaxed);
  }
};
jclass gByteArray;  // global ref de [B: toda operacion de arreglo se hace solo sobre instancias de [B
int gConnHook = -1;  // hookId del gancho virtual net.conn
ConnSeenSet gSeen;   // objIds ya anunciados con net.conn

// Campos de java.nio.Buffer/ByteBuffer y java.net.DatagramPacket (clases de arranque: los jfieldID no caducan).
struct NetFields {
  bool buf = false, packet = false;
  jfieldID position = nullptr, hb = nullptr, offset = nullptr;
  jfieldID pBuf = nullptr, pOffset = nullptr, pLength = nullptr;
} gNet;

// ClassPrepare que llegaron con el hilo ocupado (tBusy) o terminando: se arman en el siguiente callback de ganchos.
std::mutex gDeferMu;
std::vector<jclass>& gDeferred = *new std::vector<jclass>;  // global refs; nunca se libera (sin destructor al salir)
std::atomic<bool> gHasDeferred{false};

// Lo que el retorno necesita de la entrada, por paso de onReturn: refs como global refs (se leen en el retorno: el
// contenido del arreglo o el campo DESPUES de la llamada) y primitivos tal cual. Los registros de argumentos no se
// leen en el retorno: d8/R8 pueden haberlos reutilizado.
struct SavedStep {
  jobject ref;  // global ref (o nullptr)
  jlong prim;   // bits del primitivo (ARG primitivo)
  jint i1, i2;  // offset/largo (ARG_BYTES, RET_BYTES_FROM_ENTRY)
  bool ok;
};
struct Saved {
  int32_t depth;
  const void* key;  // Armed*
  bool ambiguous;   // no se sabe a que llamada pertenece: el retorno no usa lo capturado (UNREADABLE)
  uint64_t objId;
  uint64_t t0;  // instante de la entrada (ELAPSED_US)
  bool skip;  // kHookInner llamado debajo de un kHookOuter: el retorno no emite
  SavedStep st[kMaxSteps];
};

void releaseSaved(JNIEnv* jni, Saved& s) {
  for (SavedStep& st : s.st) {
    if (st.ref) jni->DeleteGlobalRef(st.ref);
    st.ref = nullptr;
    st.ok = false;
  }
}

// Suelta lo capturado de un Saved al salir del ambito (tambien si emitHook lanza).
struct SavedGuard {
  JNIEnv* jni;
  Saved* s;
  ~SavedGuard() { if (s) releaseSaved(jni, *s); }
};
// Tipos triviales: sin destructor thread_local (ver el invariante de agent.cpp). Se vacia en ThreadEnd.
thread_local FrameStack<Saved, kMaxSaved> tSaved;

thread_local std::vector<uint8_t> tHookFrame;
// Este hilo esta armando tHookFrame: un gancho nativo sobre memcpy/memmove (el vector lo llama) NO debe reentrar y
// reescribir el mismo bufer. Trivial: sin destructor thread_local.
thread_local bool tFrameBusy;

// Mismo invariante que frameBuf() en agent.cpp: tRing se construye justo despues de tHookFrame.
std::vector<uint8_t>& hookFrame() {
  std::vector<uint8_t>& f = tHookFrame;
  touchThreadRing();
  f.clear();
  return f;
}

// Una trama de red de 64 KiB deja tHookFrame en ~66 KiB y se reutiliza; mas de la mitad del ring (dos BYTES grandes en
// la misma trama) se devuelve enseguida: un hilo no retiene 128-256 KiB para siempre.
void releaseHookFrameIfBig() {
  if (tHookFrame.capacity() > kHookRingBytes / 2) std::vector<uint8_t>().swap(tHookFrame);
}





// HOOK_DEF al registro del emisor (nunca por emit). Solo en transiciones de estado (hookTransition): una vez por
// gancho, otra si un gancho "no disponible" aparece luego en otro class loader, y "no disponible" forzado si fallo su
// armado y no le queda otro. La trama se arma ANTES del CAS (si falta memoria, el estado no cambia). Devuelve false si
// el registro rechazo el HOOK_DEF: el gancho queda no disponible y NO se le ponen breakpoints.
// byOption: no disponible porque lo apago una opcion del agente; se anuncia "(desactivado) ..." en vez de "(no disponible)".
bool setStatus(uint16_t id, uint8_t st, const char* why, bool force = false, bool byOption = false) {
  const HookSpec& h = gTable[id];
  std::string name = st == kHookUnavailable ? std::string(byOption ? kDisabledPrefix : kUnavailablePrefix) + h.name
                                            : std::string(h.name);
  std::vector<uint8_t> f;
  WireWriter w(f);
  w.begin(MSG_HOOK_DEF); w.u16(hookWireId(id, gCount)); w.str(stateWireCategory(h.category)); w.str(name); w.end();
  uint8_t cur = gStatus[id].load(std::memory_order_acquire);
  for (;;) {
    if (!hookTransition(cur, st, force)) return true;
    if (gStatus[id].compare_exchange_weak(cur, st, std::memory_order_acq_rel)) break;
  }
  if (!emitterRegisterHookDef(f.data(), f.size())) {
    gStatus[id].store(kHookUnavailable, std::memory_order_release);
    HLOG("gancho %u %s: no disponible - HOOK_DEF rechazado por el registro (sin breakpoints)", id, h.name);
    return false;
  }
  HLOG("gancho %u %s %s.%s%s: %s%s%s", hookWireId(id, gCount), h.name, h.cls ? h.cls : "(virtual)", h.method ? h.method : "",
       h.sig ? h.sig : "", st == kHookAvailable ? "activo" : byOption ? "desactivado" : "no disponible", why ? " - " : "", why ? why : "");
  return true;
}

bool isRef(const char* d) { return d[0] == 'L' || d[0] == '['; }

int countVar(const Extract& ex, const Armed& a, bool isReturn) {
  int n = 0;
  for (uint8_t i = 0; i < ex.n; i++) {
    const Step& s = ex.steps[i];
    switch (s.op) {
      case StepOp::Arg: if (isRef(a.params[static_cast<size_t>(s.a)].c_str())) n++; break;
      case StepOp::Ret: if (isReturn && isRef(a.ret.c_str())) n++; break;
      case StepOp::Field: if (isRef(s.fieldSig)) n++; break;
      case StepOp::ArgBytes: case StepOp::RetBytesFromEntry: case StepOp::BufFromEntry: case StepOp::Packet: n++; break;
      case StepOp::EntryArgText: case StepOp::IntentExtras: case StepOp::This: n++; break;
      default: break;
    }
  }
  return n;
}

const Armed* findArmed(jmethodID m) {
  for (int i = std::min(gArmedN.load(std::memory_order_acquire), kMaxArmed) - 1; i >= 0; i--) {
    const Armed* a = gArmed[i].load(std::memory_order_acquire);
    if (a && a->m == m) return a;  // del mas nuevo al mas viejo: un jmethodID reutilizado gana el armado nuevo
  }
  return nullptr;
}

bool armedElsewhere(uint16_t id) {
  for (int i = 0; i < std::min(gArmedN.load(std::memory_order_acquire), kMaxArmed); i++) {
    const Armed* a = gArmed[i].load(std::memory_order_acquire);
    if (a && a->hook == id) return true;
  }
  return false;
}

// Campo de instancia declarado en k con ese nombre y firma (solo JVMTI); nullptr si no esta.
jfieldID declaredField(jvmtiEnv* ti, jclass k, const char* name, const char* sig) {
  jint n = 0;
  jfieldID* fs = nullptr;
  if (!k || ti->GetClassFields(k, &n, &fs) != JVMTI_ERROR_NONE) return nullptr;
  jfieldID found = nullptr;
  for (jint i = 0; i < n && !found; i++) {
    char *fn = nullptr, *fsig = nullptr;
    if (ti->GetFieldName(k, fs[i], &fn, &fsig, nullptr) == JVMTI_ERROR_NONE && fn && fsig &&
        std::strcmp(fn, name) == 0 && std::strcmp(fsig, sig) == 0) {
      jint mods = 0;
      if (ti->GetFieldModifiers(k, fs[i], &mods) == JVMTI_ERROR_NONE && !(mods & 0x0008)) found = fs[i];
    }
    dealloc(ti, fn);
    dealloc(ti, fsig);
  }
  dealloc(ti, fs);
  return found;
}

const Step* findStep(const Extract& ex, StepOp op) {
  for (uint8_t i = 0; i < ex.n; i++)
    if (ex.steps[i].op == op) return &ex.steps[i];
  return nullptr;
}

// Pone los breakpoints de un metodo (sig = su firma: con firma * la de la sobrecarga). Con gArmMu tomado.
void arm(jvmtiEnv* ti, JNIEnv* jni, jclass k, uint16_t id, jmethodID m, const std::string& sig) {
  // Dedup por (m, hook): ClassPrepare + GetLoadedClasses arman la misma clase dos veces. Si un loader de la app se
  // descarga y su ArtMethod* se reutiliza para la misma clase recargada, aqui se saltaria el re-armado (raro); una captura
  // cuya clase ya no existe (weak muerto) no cuenta: se vuelve a armar para la clase recargada (plugin recargado).
  for (int i = 0; i < std::min(gArmedN.load(std::memory_order_acquire), kMaxArmed); i++) {
    const Armed* a = gArmed[i].load(std::memory_order_acquire);
    if (a && a->m == m && a->hook == id && !(a->capture && jni->IsSameObject(a->cls, nullptr))) return;
  }
  const HookSpec& h = gTable[id];
  jint mods = 0;
  if (ti->GetMethodModifiers(m, &mods) != JVMTI_ERROR_NONE) { setStatus(id, kHookUnavailable, "modificadores"); return; }
  if (mods & (0x0100 | 0x0400)) { setStatus(id, kHookUnavailable, "nativo o abstracto"); return; }  // ACC_NATIVE/ABSTRACT
  int idx = gArmedN.load(std::memory_order_acquire);
  if (idx >= kMaxArmed) { setStatus(id, kHookUnavailable, "tabla de armados llena"); return; }

  std::unique_ptr<Armed> a(new (std::nothrow) Armed);
  if (!a) return;
  a->m = m;
  a->hook = id;
  a->isStatic = (mods & 0x0008) != 0;
  a->sig = sig;
  a->capture = h.capture != nullptr;
  splitSignature(sig.c_str(), a->params, a->ret);  // ya validada (o la da JVMTI)
  ParsedSig parsed;
  jint argsSize = 0, maxLocals = 0;
  if (parseSignature(sig.c_str(), parsed) && ti->GetArgumentsSize(m, &argsSize) == JVMTI_ERROR_NONE &&
      ti->GetMaxLocals(m, &maxLocals) == JVMTI_ERROR_NONE)
    a->slots = argSlots(parsed, a->isStatic, maxLocals, argsSize);

  jint n = 0;
  unsigned char* code = nullptr;
  if (ti->GetBytecodes(m, &n, &code) != JVMTI_ERROR_NONE || !code) {
    setStatus(id, kHookUnavailable, "GetBytecodes");
    return;
  }
  // Captura: entrada y retornos siempre, porque sus pasos cambian en caliente (repetir la linea); el callback mira la
  // especificacion vigente. shortcut: sin el control de "location 0 cabeza de un bucle" (una vuelta del bucle repetiria la
  // captura de entrada); agregarlo si aparece un metodo asi.
  bool wantReturn = h.onReturn.n > 0 || a->capture || h.onRetFire;  // onRetFire: lib.load arma los nhook pre-armados al volver
  // El retorno solo lee en vivo el registro del return*; lo demas (ARG, ARG_BYTES, FIELD, THIS_ID, el buffer de
  // RET_BYTES_FROM_ENTRY) se guarda en la entrada. Con solo RET no hace falta breakpoint de entrada.
  const Extract& r = h.onReturn;
  a->saveEntry = r.has(StepOp::Arg) || r.has(StepOp::ArgBytes) || r.has(StepOp::Field) || r.has(StepOp::ThisId) ||
                 r.has(StepOp::RetBytesFromEntry) || r.has(StepOp::IdField) || r.has(StepOp::BufFromEntry) ||
                 r.has(StepOp::Packet) || r.has(StepOp::EntryArgText) || r.has(StepOp::ElapsedUs) ||
                 r.has(StepOp::Outcome) || (wantReturn && (h.flags & kHookInner));  // el "callado" llega al retorno
  a->cap = hotCap(h);
  a->rate.setLimit(a->cap);
  a->zeroIsTarget = !a->capture && isBranchTarget(code, static_cast<size_t>(n), 0);
  // stateret: `this` se toma en la entrada; al volver, R8 puede haber reusado su registro (salía el valor devuelto como dueño).
  a->track = a->saveEntry || a->zeroIsTarget || std::strcmp(h.category, kStateretCategory) == 0;
  if (wantReturn || a->zeroIsTarget) a->sites = findReturns(code, static_cast<size_t>(n));  // con bucle: el retorno desapila
  dealloc(ti, code);
  a->entryEvent = !a->capture && (h.onEntry.n > 0 || !wantReturn);  // sin pasos: el disparo en la entrada es el evento
  a->entryBp = a->capture || a->entryEvent || a->track;
  a->nVar[0] = countVar(h.onEntry, *a, false);
  a->nVar[1] = countVar(h.onReturn, *a, true);
  a->wantId = h.onEntry.has(StepOp::ThisId) || h.onEntry.has(StepOp::IdField) || h.onReturn.has(StepOp::ThisId) ||
              h.onReturn.has(StepOp::IdField);
  if (id < gCount) a->iv = ivRole(h);
  a->dupNative = platformConscryptTls(h);
  a->state = std::strcmp(h.category, kStateCategory) == 0;
  a->stateRet = std::strcmp(h.category, kStateretCategory) == 0;
  if (a->state || a->stateRet) a->stateKey = static_cast<uint16_t>(stateKeySlot(gTable, slotCount(), id));
  if (a->iv == kIvAlpn) a->alpn = std::strcmp(h.method, "setSSLParameters") == 0 ? 0 : std::strcmp(h.method, "setApplicationProtocols") == 0 ? 1 : 2;
  const Step* idf = findStep(h.onEntry, StepOp::IdField);
  if (!idf) idf = findStep(h.onReturn, StepOp::IdField);
  if (idf) {
    a->idField = declaredField(ti, k, idf->field, idf->fieldSig);
    if (!a->idField) HLOG("gancho %u %s: el campo %s no esta en la clase; objId = this", id, h.name, idf->field);
  }
  if (a->zeroIsTarget) HLOG("gancho %u: la location 0 es destino de un salto (se suprimen entradas repetidas)", hookWireId(id, gCount));

  // Captura: weak de la clase (nunca se libera, como el Armed publicado). Sin ella no se arma: un ArtMethod* reutilizado
  // tras descargar el loader dispararia la captura con otros parametros. Recien aqui, despues de las salidas tempranas.
  if (a->capture && !(a->cls = jni->NewWeakGlobalRef(k))) { jni->ExceptionClear(); return; }
  // El HOOK_DEF va al registro ANTES de cualquier breakpoint: ningun HOOK de este gancho sale sin su definicion.
  if (!setStatus(id, kHookAvailable, nullptr)) {
    if (a->cls) jni->DeleteWeakGlobalRef(a->cls);
    return;
  }

  // Publicar antes de poner los breakpoints: uno puede disparar enseguida en otro hilo.
  Armed* pub = a.release();
  gArmed[idx].store(pub, std::memory_order_release);
  gArmedN.store(idx + 1, std::memory_order_release);
  // Categoria apagada (async sin captura): queda publicado sin breakpoints; hooksSetCategoryEnabled los pone despues.
  if (!hooksCategoryEnabled(h.category)) {
    HLOG("gancho %u armado sin breakpoints (categoria %s apagada)", hookWireId(id, gCount), h.category);
    return;
  }
  pub->bpOn.store(true, std::memory_order_release);  // antes del primero: ningun disparo se ignora

  std::vector<jlocation> set;  // los que puso este armado (para deshacerlos si falla alguno)
  bool ok = true;
  // Por bpmux (cuenta de referencias): una regla de intervencion que se va nunca le quita el breakpoint a un gancho.
  auto put = [&](jlocation loc) {
    if (bpmux().add(m, loc, BpListener{BpKind::Hook, id})) set.push_back(loc);
    else ok = false;
  };
  if (pub->entryBp) put(0);
  for (const ReturnSite& s : pub->sites)
    if (ok && !(s.location == 0 && pub->entryBp)) put(s.location);
  if (!ok) {
    // Fallo parcial: se deshace todo (un HOOK nunca sale con medio armado) y se despublica (sin liberar: un callback
    // puede estar leyendolo). "No disponible" solo si el gancho no quedo armado en otra clase.
    for (jlocation loc : set) bpmux().remove(m, loc, BpListener{BpKind::Hook, id});
    gArmed[idx].store(nullptr, std::memory_order_release);
    if (!armedElsewhere(id)) setStatus(id, kHookUnavailable, "SetBreakpoint", true);
    else HLOG("gancho %u: SetBreakpoint fallo en una clase; sigue armado en otra", id);
    return;
  }
  HLOG("gancho %u armado: %zu retornos, entrada=%d", hookWireId(id, gCount), pub->sites.size(), pub->entryBp);
}

void resolveClass(jvmtiEnv* ti, JNIEnv* jni, jclass k, const std::vector<uint16_t>& ids) {
  jint n = 0;
  jmethodID* ms = nullptr;
  if (ti->GetClassMethods(k, &n, &ms) != JVMTI_ERROR_NONE) return;
  std::vector<std::pair<std::string, std::string>> names(static_cast<size_t>(n));
  for (jint i = 0; i < n; i++) {
    char *name = nullptr, *sig = nullptr;
    if (ti->GetMethodName(ms[i], &name, &sig, nullptr) == JVMTI_ERROR_NONE && name && sig)
      names[static_cast<size_t>(i)] = {name, sig};
    dealloc(ti, name);
    dealloc(ti, sig);
  }
  std::lock_guard<std::mutex> g(gArmMu);
  for (uint16_t id : ids) {
    // Firma * (capture): todas las sobrecargas del nombre con el mismo hookId (salvo nativas, abstractas y puentes).
    bool any = std::strcmp(gTable[id].sig, kAnySig) == 0;
    int found = 0;
    for (jint i = 0; i < n && (any || !found); i++) {
      const auto& ns = names[static_cast<size_t>(i)];
      if (ns.first != gTable[id].method || (!any && ns.second != gTable[id].sig)) continue;
      jint mods = 0;
      // nativos, abstractos y puentes/sinteticos (un generico capturaria dos veces la misma llamada)
      if (any && (ti->GetMethodModifiers(ms[i], &mods) != JVMTI_ERROR_NONE || (mods & (0x0100 | 0x0400 | 0x0040 | 0x1000)))) continue;
      arm(ti, jni, k, id, ms[i], ns.second);
      found++;
    }
    if (!found) setStatus(id, kHookUnavailable, "el metodo no existe en esta version");
  }
  dealloc(ti, ms);
}

// Ganchos de la clase k: fijos (gByClass) y dinamicos (gDynByClass). Vectores inmutables; nullptr = ninguno.
struct Hooked {
  const std::vector<uint16_t>* st = nullptr;
  const std::vector<uint16_t>* dyn = nullptr;
  explicit operator bool() const { return st || dyn; }
};

Hooked hookedIds(jvmtiEnv* ti, jclass k) {
  Hooked h;
  char* sig = nullptr;
  if (ti->GetClassSignature(k, &sig, nullptr) != JVMTI_ERROR_NONE || !sig) return h;
  std::string_view s(sig);
  auto it = gByClass->find(s);
  if (it != gByClass->end()) h.st = &it->second;
  if (const DynByClass* d = gDynByClass.load(std::memory_order_acquire); d && s.size() > 2) {
    auto jt = d->m.find(s.substr(1, s.size() - 2));
    if (jt != d->m.end()) h.dyn = &jt->second;
  }
  dealloc(ti, sig);
  return h;
}

void resolveIfHooked(jvmtiEnv* ti, JNIEnv* jni, jclass k) {
  Hooked h = hookedIds(ti, k);
  if (h.st && h.dyn) {  // raro (p. ej. un dinamico sobre Activity): un solo GetClassMethods
    std::vector<uint16_t> ids(*h.st);
    ids.insert(ids.end(), h.dyn->begin(), h.dyn->end());
    resolveClass(ti, jni, k, ids);
  } else if (h.st || h.dyn) {
    resolveClass(ti, jni, k, h.st ? *h.st : *h.dyn);
  }
}

void drainDeferred(jvmtiEnv* ti, JNIEnv* jni) {
  if (!gHasDeferred.load(std::memory_order_acquire)) return;
  std::vector<jclass> todo;
  {
    std::lock_guard<std::mutex> g(gDeferMu);
    todo.swap(gDeferred);
    gHasDeferred.store(false, std::memory_order_release);
  }
  for (jclass k : todo) {
    resolveIfHooked(ti, jni, k);
    jni->DeleteGlobalRef(k);
  }
}


// --- Extraccion de valores (solo JNI/JVMTI de lectura; nunca se ejecuta codigo Java de la app) ---

struct Ctx {
  jvmtiEnv* ti;
  JNIEnv* jni;
  jthread th;
  const Armed* a;
  bool own;  // sin excepcion Java ajena pendiente: se pueden leer objetos
  size_t maxStr, maxBytes;
  bool unwound = false;  // emision tardia de un frame que salio por excepcion (OUTCOME = "threw")
  int64_t bytesTotal = -1;  // largo original del ultimo BYTES escrito (-1: ninguno o ilegible)
  size_t bytesAt = SIZE_MAX;  // offset en la trama del ultimo BYTES escrito (su tag 13)
  bool forced = false;  // ivnet sirvio una respuesta falsa con ForceEarlyReturn: no corren mas oyentes de este disparo
};

bool isByteArray(Ctx& c, jobject o) { return o && gByteArray && c.jni->IsInstanceOf(o, gByteArray); }

// BYTES arr[off..off+len) (acotado al arreglo), cortado en maxBytes con marca y largo original. Si `arr` no es un
// byte[] (registro reutilizado, tabla mal escrita), UNREADABLE: nunca una operacion de arreglo sobre otra cosa.
void writeByteSlice(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, jobject arr, jlong off, jlong len) {
  if (!arr) { w.valueNull(); return; }
  if (!isByteArray(c, arr)) { w.valueUnreadable(); return; }
  auto ba = static_cast<jbyteArray>(arr);
  jlong alen = c.jni->GetArrayLength(ba);
  off = std::max<jlong>(0, std::min(off, alen));
  len = std::max<jlong>(0, std::min(len, alen - off));
  size_t total = static_cast<size_t>(len);
  c.bytesTotal = static_cast<int64_t>(total);
  size_t k = std::min(total, c.maxBytes);
  size_t mark = f.size();
  c.bytesAt = mark;
  w.u8(13); w.u8(k < total ? 1 : 0); w.u32(static_cast<uint32_t>(total)); w.u32(static_cast<uint32_t>(k));
  if (k) {
    size_t at = f.size();
    f.resize(at + k);
    c.jni->GetByteArrayRegion(ba, static_cast<jsize>(off), static_cast<jsize>(k), reinterpret_cast<jbyte*>(&f[at]));
    if (c.jni->ExceptionCheck()) {
      c.jni->ExceptionClear();
      f.resize(mark);
      c.bytesAt = SIZE_MAX;
      w.valueUnreadable();
    }
  }
}

// Lee el parametro i (en la entrada): ref local u bits del primitivo segun el descriptor.
bool readParam(Ctx& c, int i, SavedStep& st) {
  st = SavedStep{};
  if (!gLocals || i < 0 || static_cast<size_t>(i) >= c.a->slots.size()) return false;
  int slot = c.a->slots[static_cast<size_t>(i)];
  const std::string& d = c.a->params[static_cast<size_t>(i)];
  Cost cost(kCostLocal);
  jvmtiError e;
  switch (d[0]) {
    case 'L': case '[':
      if (!c.own) return false;
      e = c.ti->GetLocalObject(c.th, 0, slot, &st.ref);
      break;
    case 'J': { jlong v = 0; e = c.ti->GetLocalLong(c.th, 0, slot, &v); st.prim = v; break; }
    case 'D': { jdouble v = 0; e = c.ti->GetLocalDouble(c.th, 0, slot, &v); std::memcpy(&st.prim, &v, sizeof v); break; }
    case 'F': { jfloat v = 0; e = c.ti->GetLocalFloat(c.th, 0, slot, &v); std::memcpy(&st.prim, &v, sizeof v); break; }
    default: { jint v = 0; e = c.ti->GetLocalInt(c.th, 0, slot, &v); st.prim = v; break; }
  }
  st.ok = e == JVMTI_ERROR_NONE;
  return st.ok;
}

bool paramInt(Ctx& c, int i, jint& out) {
  SavedStep st;
  if (!readParam(c, i, st) || isRef(c.a->params[static_cast<size_t>(i)].c_str())) return false;
  out = static_cast<jint>(st.prim);
  return true;
}

bool thisObject(Ctx& c, jobject& out) {
  out = nullptr;
  if (!gLocals || !c.own || c.a->isStatic) return false;
  Cost cost(kCostLocal);
  return c.ti->GetLocalInstance(c.th, 0, &out) == JVMTI_ERROR_NONE && out;
}

uint64_t identity(Ctx& c, jobject o) {
  jint h = 0;
  if (!o || c.ti->GetObjectHashCode(o, &h) != JVMTI_ERROR_NONE) return 0;
  return static_cast<uint32_t>(h);
}

// Un objeto ya leido, escrito segun su descriptor declarado: byte[] -> BYTES completo; el resto como en la traza.
void writeObjectAs(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, const char* desc, jobject o) {
  if (std::strcmp(desc, "[B") == 0) {
    writeByteSlice(c, w, f, o, 0, isByteArray(c, o) ? c.jni->GetArrayLength(static_cast<jarray>(o)) : 0);
  } else {
    writeObject(c.ti, c.jni, o, w, c.maxStr);
  }
}

// Valor guardado (o recien leido) segun el descriptor.
void writeValue(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, const std::string& desc, const SavedStep& st) {
  if (!st.ok) { w.valueUnreadable(); return; }
  switch (desc[0]) {
    case 'L': case '[': writeObjectAs(c, w, f, desc.c_str(), st.ref); return;
    case 'J': w.valueLong(st.prim); return;
    case 'D': { jdouble v; std::memcpy(&v, &st.prim, sizeof v); w.valueDouble(v); return; }
    case 'F': { jfloat v; std::memcpy(&v, &st.prim, sizeof v); w.valueFloat(v); return; }
    case 'Z': w.valueBool(st.prim != 0); return;
    case 'C': w.valueChar(static_cast<uint16_t>(st.prim)); return;
    default: w.valueInt(static_cast<jint>(st.prim)); return;
  }
}

// Valor del registro de un return* segun el tipo de retorno (el unico registro que se lee en el retorno).
void writeReturnRegister(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, const ReturnSite& site) {
  if (site.kind == 'V') { w.valueVoid(); return; }
  if (!gLocals) { w.valueUnreadable(); return; }
  const std::string& d = c.a->ret;
  if (isRef(d.c_str())) {
    jobject o = nullptr;
    if (!c.own || c.ti->GetLocalObject(c.th, 0, site.reg, &o) != JVMTI_ERROR_NONE) { w.valueUnreadable(); return; }
    writeObjectAs(c, w, f, d.c_str(), o);
    return;
  }
  writeArg(c.ti, c.jni, c.th, site.reg, static_cast<JType>(d[0]), w, c.maxStr);
}

struct FieldInfo {
  bool found = false;
  jfieldID fid = nullptr;
  std::string sig;
};
// UNA sola cache de campos para todo el motor (eventos y net.conn): (clase EXACTA, nombre) -> campo, tambien negativos; la
// clase es una weak global ref validada con IsSameObject, asi que dos clases homonimas de loaders distintos no comparten
// jfieldID, una clase descargada deja de acertar y no se fija el class loader de un plugin. Lectura sin locks.
constexpr size_t kFieldCacheMax = 512;
// Nunca se liberan: un destructor estatico al salir (System.exit) correria mientras otros hilos siguen en callbacks.
FieldCache<jweak, FieldInfo, kFieldCacheMax>& gFieldCache = *new FieldCache<jweak, FieldInfo, kFieldCacheMax>;
std::mutex gFieldInsertMu;

// Busca `name` en k y sus superclases. Devuelve true si la respuesta es DEFINITIVA (encontrado, o recorrida toda la
// jerarquia sin errores y no esta): solo esa se cachea. Un error de JVMTI o el limite de 12 niveles no dejan una
// negativa permanente.
bool scanField(Ctx& c, jclass k, const char* name, FieldInfo& out) {
  jclass cur = k;
  bool owned = false;  // cur es una ref local propia (superclase) que hay que soltar
  bool definitive = false;
  for (int depth = 0; cur; depth++) {
    if (depth >= 12) break;  // limite: no definitivo
    jint n = 0;
    jfieldID* fs = nullptr;
    if (c.ti->GetClassFields(cur, &n, &fs) != JVMTI_ERROR_NONE) break;
    bool found = false, err = false;
    for (jint i = 0; i < n && !found; i++) {
      char *nm = nullptr, *sg = nullptr;
      if (c.ti->GetFieldName(cur, fs[i], &nm, &sg, nullptr) != JVMTI_ERROR_NONE || !nm || !sg) {
        err = true;
      } else if (std::strcmp(nm, name) == 0) {
        jint mods = 0;
        if (c.ti->GetFieldModifiers(cur, fs[i], &mods) != JVMTI_ERROR_NONE) {
          err = true;
        } else if (!(mods & 0x0008)) {  // no estatico
          out.found = true;
          out.fid = fs[i];
          out.sig = sg;
          found = true;
        }
      }
      dealloc(c.ti, nm);
      dealloc(c.ti, sg);
    }
    dealloc(c.ti, fs);
    if (found) { if (owned) c.jni->DeleteLocalRef(cur); return true; }
    if (err) break;
    jclass sup = c.jni->GetSuperclass(cur);
    if (owned) c.jni->DeleteLocalRef(cur);
    cur = sup;
    owned = true;
    if (!cur) definitive = true;  // llego a la raiz sin encontrarlo
  }
  if (owned && cur) c.jni->DeleteLocalRef(cur);
  return definitive;
}

// Campo de instancia `name` de la clase de `o` (o de sus superclases) por JVMTI: no usa GetFieldID (que construiria un
// NoSuchFieldError si falta el campo: codigo Java dentro del callback). sig = su descriptor; nullptr y "" si no existe.
jfieldID fieldByName(Ctx& c, jobject o, const char* name, std::string& sig) {
  sig.clear();
  jclass k = c.jni->GetObjectClass(o);
  if (!k) return nullptr;
  const FieldInfo* hit = gFieldCache.find(name, [&](jweak w) { return c.jni->IsSameObject(w, k) == JNI_TRUE; });
  if (hit) {
    c.jni->DeleteLocalRef(k);
    if (!hit->found) return nullptr;
    sig = hit->sig;
    return hit->fid;
  }
  FieldInfo info;
  // Se cachea solo una respuesta definitiva, con lugar en la cache y si otro hilo no la inserto mientras tanto (se
  // vuelve a buscar bajo el mutex: sin duplicados).
  if (scanField(c, k, name, info) && gFieldCache.size() < kFieldCacheMax) {
    if (jweak weak = c.jni->NewWeakGlobalRef(k)) {
      std::lock_guard<std::mutex> g(gFieldInsertMu);
      bool dup = gFieldCache.find(name, [&](jweak w) { return c.jni->IsSameObject(w, k) == JNI_TRUE; }) != nullptr;
      if (dup || !gFieldCache.insert(name, weak, info)) c.jni->DeleteWeakGlobalRef(weak);
    }
  }
  c.jni->DeleteLocalRef(k);
  if (!info.found) return nullptr;
  sig = info.sig;
  return info.fid;
}

bool findField(Ctx& c, jobject o, const char* name, jfieldID& fid, std::string& sig) {
  fid = fieldByName(c, o, name, sig);
  return fid != nullptr;
}

// Campo de objeto `name` de `o` (null si es null o no existe).
jobject objectFieldDyn(Ctx& c, jobject o, const char* name) {
  jfieldID fid = nullptr;
  std::string sig;
  if (!o || !findField(c, o, name, fid, sig) || (sig[0] != 'L' && sig[0] != '[')) return nullptr;
  return c.jni->GetObjectField(o, fid);
}

// INTENT_EXTRAS: "k=v, k=v" de intent.mExtras.mMap.mArray (pares clave/valor) leyendo solo campos. Un Bundle aun
// parcelado (mMap null) se anuncia como "(parcelado)": desparcelarlo ejecutaria codigo del framework.
void writeIntentExtras(Ctx& c, WireWriter& w, int argIdx) {
  SavedStep st;
  if (!readParam(c, argIdx, st)) { w.valueUnreadable(); return; }
  jobject in = st.ref;
  if (!in) { w.valueNull(); return; }
  jobject bundle = objectFieldDyn(c, in, "mExtras");
  std::string text;
  if (bundle) {
    jobject map = objectFieldDyn(c, bundle, "mMap");
    if (!map) {
      if (objectFieldDyn(c, bundle, "mParcelledData")) text = "(parcelado)";
    } else {
      jobject arr = objectFieldDyn(c, map, "mArray");
      jfieldID sizeF = nullptr;
      std::string sg;
      jint size = 0;
      if (arr && findField(c, map, "mSize", sizeF, sg) && sg == "I") size = c.jni->GetIntField(map, sizeF);
      jint len = arr ? c.jni->GetArrayLength(static_cast<jarray>(arr)) : 0;
      for (jint i = 0; i < size && i < 16 && 2 * i + 1 < len && text.size() < c.maxStr; i++) {
        jobject k = c.jni->GetObjectArrayElement(static_cast<jobjectArray>(arr), 2 * i);
        jobject v = c.jni->GetObjectArrayElement(static_cast<jobjectArray>(arr), 2 * i + 1);
        if (!text.empty()) text += ", ";
        std::string vt = objectText(c.ti, c.jni, v, 128);
        if (vt.size() >= 9 && vt.compare(vt.size() - 9, 9, "LazyValue") == 0) vt = "(parcelado)";  // Parcel$LazyValue
        text += objectText(c.ti, c.jni, k, 64) + "=" + vt;
        c.jni->DeleteLocalRef(k);
        c.jni->DeleteLocalRef(v);
      }
    }
  }
  w.valueString(text, c.maxStr);
}

// Object[] -> "[a, b]" (hasta 16 elementos), cada uno como objectText.
void writeObjectArrayText(Ctx& c, WireWriter& w, jobject arr) {
  if (!arr) { w.valueNull(); return; }
  jint len = c.jni->GetArrayLength(static_cast<jarray>(arr));
  std::string text = "[";
  for (jint i = 0; i < len && i < 16 && text.size() < c.maxStr; i++) {
    jobject e = c.jni->GetObjectArrayElement(static_cast<jobjectArray>(arr), i);
    if (i) text += ", ";
    text += objectText(c.ti, c.jni, e, 128);
    c.jni->DeleteLocalRef(e);
  }
  if (len > 16) text += ", ...";
  text += "]";
  w.valueString(text, c.maxStr);
}

// BUFFER_BYTES: bytes restantes (limit - position) de un ByteBuffer o de un ByteBuffer[] (hasta 64); emite el tamano
// total y, por cada buffer que parezca un dex, retiene una copia persistente de sus bytes (retainDex) para rescatar
// dex de InMemoryDexClassLoader cuyo buffer se libera al volver <init>.
void writeBufferBytes(Ctx& c, WireWriter& w, int argIdx) {
  SavedStep st;
  if (!readParam(c, argIdx, st)) { w.valueUnreadable(); return; }
  jobject o = st.ref;
  if (!o) { w.valueNull(); return; }
  int64_t total = 0;
  auto one = [&](jobject bb) {
    jfieldID fl = nullptr, fp = nullptr;
    std::string sl, sp;
    if (!bb || !findField(c, bb, "limit", fl, sl) || !findField(c, bb, "position", fp, sp) || sl != "I" || sp != "I") return;
    jint pos = c.jni->GetIntField(bb, fp), lim = c.jni->GetIntField(bb, fl);
    jint rem = std::max<jint>(0, lim - pos);
    total += rem;
    // Capturar los bytes reales del dex EN LA ENTRADA de <init>: InMemoryDexClassLoader libera/GC el buffer al retornar,
    // asi que se retiene una copia persistente (la halla luego inspector_dex_dump). Solo si parece un dex.
    if (rem < 8) return;
    if (void* base = c.jni->GetDirectBufferAddress(bb)) {  // buffer directo: region nativa viva durante la llamada
      retainDex(reinterpret_cast<const uint8_t*>(base) + pos, static_cast<size_t>(rem));
      return;
    }
    jfieldID fhb = nullptr, foff = nullptr;  // buffer de heap: campo hb (byte[]) + offset, slice [offset+position, +rem)
    std::string shb, soff;
    if (!findField(c, bb, "hb", fhb, shb) || shb != "[B" || !findField(c, bb, "offset", foff, soff) || soff != "I") return;
    jbyteArray hb = static_cast<jbyteArray>(c.jni->GetObjectField(bb, fhb));
    if (!hb) return;
    std::vector<jbyte> tmp(static_cast<size_t>(rem));
    c.jni->GetByteArrayRegion(hb, c.jni->GetIntField(bb, foff) + pos, rem, tmp.data());
    if (c.jni->ExceptionCheck()) c.jni->ExceptionClear();
    else retainDex(reinterpret_cast<const uint8_t*>(tmp.data()), static_cast<size_t>(rem));
    c.jni->DeleteLocalRef(hb);
  };
  if (c.a->params[static_cast<size_t>(argIdx)][0] == '[') {
    jint n = c.jni->GetArrayLength(static_cast<jarray>(o));
    for (jint i = 0; i < n && i < 64; i++) {
      jobject e = c.jni->GetObjectArrayElement(static_cast<jobjectArray>(o), i);
      one(e);
      c.jni->DeleteLocalRef(e);
    }
  } else {
    one(o);
  }
  w.valueLong(total);
}

// Un campo (con saltos opcionales) por JVMTI: "key" o "this$0.mFile.path". Intermedios null -> null. Nunca GetFieldID.
void writeDottedField(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, jobject o, const char* path) {
  if (!o) { w.valueNull(); return; }
  std::string p(path);
  size_t start = 0;
  for (;;) {
    size_t dot = p.find('.', start);
    std::string name = p.substr(start, dot == std::string::npos ? std::string::npos : dot - start);
    jfieldID fid = nullptr;
    std::string sig;
    if (!findField(c, o, name.c_str(), fid, sig)) { w.valueUnreadable(); return; }
    if (dot == std::string::npos) {
      switch (sig[0]) {
        case 'Z': w.valueBool(c.jni->GetBooleanField(o, fid) != 0); break;
        case 'B': w.valueInt(c.jni->GetByteField(o, fid)); break;
        case 'C': w.valueChar(c.jni->GetCharField(o, fid)); break;
        case 'S': w.valueInt(c.jni->GetShortField(o, fid)); break;
        case 'I': w.valueInt(c.jni->GetIntField(o, fid)); break;
        case 'J': w.valueLong(c.jni->GetLongField(o, fid)); break;
        case 'F': w.valueFloat(c.jni->GetFloatField(o, fid)); break;
        case 'D': w.valueDouble(c.jni->GetDoubleField(o, fid)); break;
        default: writeObjectAs(c, w, f, sig.c_str(), c.jni->GetObjectField(o, fid)); break;
      }
      return;
    }
    if (sig[0] != 'L' && sig[0] != '[') { w.valueUnreadable(); return; }
    o = c.jni->GetObjectField(o, fid);
    if (!o) { w.valueNull(); return; }
    start = dot + 1;
  }
}

// Dueño de un FIELD en la entrada: this (-1) o el parametro.
bool fieldOwner(Ctx& c, const Step& s, jobject& o) {
  if (s.a == -1) return thisObject(c, o);
  SavedStep st;
  if (!readParam(c, s.a, st)) return false;
  o = st.ref;
  return true;
}

// BYTES de un ByteBuffer en [from, to) de sus posiciones: heap (o directo de Android con arreglo respaldo) por
// hb/offset; directo sin arreglo por GetDirectBufferAddress. Acotado a la capacidad, cortado en maxBytes con marca.
void writeBufSlice(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, jobject buf, jint from, jint to) {
  if (!buf) { w.valueNull(); return; }
  if (!c.own || !gNet.buf) { w.valueUnreadable(); return; }
  jlong n = std::max<jlong>(0, static_cast<jlong>(to) - from);
  jobject hb = c.jni->GetObjectField(buf, gNet.hb);
  if (hb) {
    jint off = c.jni->GetIntField(buf, gNet.offset);
    writeByteSlice(c, w, f, hb, static_cast<jlong>(off) + from, n);
    return;
  }
  auto* addr = static_cast<const uint8_t*>(c.jni->GetDirectBufferAddress(buf));
  jlong cap = c.jni->GetDirectBufferCapacity(buf);
  if (!addr || cap < 0) { w.valueUnreadable(); return; }
  jlong start = std::max<jlong>(0, std::min<jlong>(from, cap));
  n = std::min(n, cap - start);
  c.bytesTotal = n;
  c.bytesAt = f.size();
  w.valueBytes(addr + start, static_cast<size_t>(n), c.maxBytes);
}

// BYTES de un DatagramPacket: buf[offset..offset+length].
void writePacket(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, jobject p) {
  if (!p) { w.valueNull(); return; }
  if (!c.own || !gNet.packet) { w.valueUnreadable(); return; }
  jobject arr = c.jni->GetObjectField(p, gNet.pBuf);
  jint off = c.jni->GetIntField(p, gNet.pOffset);
  jint len = c.jni->GetIntField(p, gNet.pLength);
  writeByteSlice(c, w, f, arr, off, len);
}

// Entrada: lee en vivo (location 0, registros intactos).
void writeEntryStep(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, int idx, const Step& s) {
  switch (s.op) {
    case StepOp::Arg: {
      SavedStep st;
      readParam(c, s.a, st);
      writeValue(c, w, f, c.a->params[static_cast<size_t>(s.a)], st);
      return;
    }
    case StepOp::ArgBytes: {
      SavedStep arr;
      jint off = 0, len = 0;
      if (!readParam(c, s.a, arr) || !paramInt(c, s.b, off) || !paramInt(c, s.c, len)) { w.valueUnreadable(); return; }
      writeByteSlice(c, w, f, arr.ref, off, len);
      return;
    }
    case StepOp::Field: {
      jobject o = nullptr;
      if (!fieldOwner(c, s, o)) { w.valueUnreadable(); return; }
      writeDottedField(c, w, f, o, s.field);
      return;
    }
    case StepOp::This: {  // clase real del objeto (como ARG de un objeto); metodo estatico -> sin this
      if (c.a->isStatic) { w.valueString("<estático>", 16); return; }  // estatico no tiene this: marcador claro, no <ilegible>
      jobject o = nullptr;
      if (!thisObject(c, o)) { w.valueUnreadable(); return; }
      writeObjectAs(c, w, f, "Ljava/lang/Object;", o);
      return;
    }
    case StepOp::ConstInt: w.valueInt(s.n); return;
    case StepOp::ConstNull: w.valueNull(); return;
    case StepOp::IntentExtras: writeIntentExtras(c, w, s.a); return;
    case StepOp::BufferBytes: writeBufferBytes(c, w, s.a); return;
    case StepOp::Packet: {
      SavedStep st;
      if (!readParam(c, s.a, st)) { w.valueUnreadable(); return; }
      writePacket(c, w, f, st.ref);
      return;
    }
    default: w.valueUnreadable(); return;  // RET* / BUF_FROM_ENTRY no van en la entrada (validateHook)
  }
}

// Retorno: solo el registro de retorno en vivo; todo lo demas sale de lo guardado en la entrada.
void writeReturnStep(Ctx& c, WireWriter& w, std::vector<uint8_t>& f, int idx, const Step& s, const ReturnSite& site,
                     const Saved* saved) {
  const SavedStep* st = saved ? &saved->st[idx] : nullptr;
  switch (s.op) {
    case StepOp::Ret: writeReturnRegister(c, w, f, site); return;
    case StepOp::RetBytesFromEntry: {
      jint n = 0;
      if (!st || !st->ok || site.kind != 'I' || !gLocals || c.ti->GetLocalInt(c.th, 0, site.reg, &n) != JVMTI_ERROR_NONE) {
        w.valueUnreadable();
        return;
      }
      writeByteSlice(c, w, f, st->ref, st->i1, std::max<jint>(n, 0));
      return;
    }
    case StepOp::Arg:
      if (!st) { w.valueUnreadable(); return; }
      writeValue(c, w, f, c.a->params[static_cast<size_t>(s.a)], *st);
      return;
    case StepOp::ArgBytes:
      if (!st || !st->ok) { w.valueUnreadable(); return; }
      writeByteSlice(c, w, f, st->ref, st->i1, st->i2);
      return;
    case StepOp::Field:
      if (!st || !st->ok) { w.valueUnreadable(); return; }
      writeDottedField(c, w, f, st->ref, s.field);
      return;
    case StepOp::ConstInt: w.valueInt(s.n); return;
    case StepOp::ConstNull: w.valueNull(); return;
    case StepOp::ElapsedUs:  // microsegundos medidos, emitidos como ms con decimales
      if (c.unwound || !saved || !saved->t0) { w.valueUnreadable(); return; }  // unwound: se descubrio despues, sin duracion
      w.valueDouble(static_cast<double>((monoNs() - saved->t0) / 1000ull) / 1000.0);
      return;
    case StepOp::Outcome: w.valueString(c.unwound ? "threw" : "ok", 16); return;
    case StepOp::EntryArgText:
      if (!st || !st->ok) { w.valueUnreadable(); return; }
      writeObjectArrayText(c, w, st->ref);
      return;
    case StepOp::BufFromEntry: {  // [position de la entrada, position ahora)
      if (!st || !st->ok || !st->ref || !c.own || !gNet.buf) { w.valueUnreadable(); return; }
      jint now = c.jni->GetIntField(st->ref, gNet.position);
      writeBufSlice(c, w, f, st->ref, st->i1, now);
      return;
    }
    case StepOp::Packet:  // el paquete guardado en la entrada: su length ya es el recibido
      if (!st || !st->ok) { w.valueUnreadable(); return; }
      writePacket(c, w, f, st->ref);
      return;
    default: w.valueUnreadable(); return;
  }
}

// Guarda en la entrada lo que necesita el paso `s` de onReturn (refs como global refs).
void saveStep(Ctx& c, const Step& s, SavedStep& out) {
  out = SavedStep{};
  SavedStep tmp;
  jobject local = nullptr;
  switch (s.op) {
    case StepOp::Arg:
    case StepOp::EntryArgText:
      if (!readParam(c, s.a, tmp)) return;
      out = tmp;
      local = tmp.ref;
      break;
    case StepOp::ArgBytes:
    case StepOp::RetBytesFromEntry: {
      jint off = 0, len = 0;
      if (!readParam(c, s.a, tmp) || (s.b >= 0 && !paramInt(c, s.b, off))) return;  // b < 0: offset 0
      if (s.op == StepOp::ArgBytes && !paramInt(c, s.c, len)) return;
      local = tmp.ref;
      out.i1 = off;
      out.i2 = len;
      out.ok = true;
      break;
    }
    case StepOp::Field:
      if (!fieldOwner(c, s, local)) return;
      out.ok = true;
      break;
    case StepOp::BufFromEntry:
      if (!gNet.buf || !c.own || !readParam(c, s.a, tmp) || !tmp.ref) return;
      local = tmp.ref;
      out.i1 = c.jni->GetIntField(local, gNet.position);
      out.ok = true;
      break;
    case StepOp::Packet:
      if (!readParam(c, s.a, tmp)) return;
      local = tmp.ref;
      out.ok = true;
      break;
    default: return;
  }
  if (local) {
    out.ref = c.jni->NewGlobalRef(local);
    if (!out.ref) out.ok = false;
  } else {
    out.ref = nullptr;
  }
}

bool isIdStep(StepOp op) { return op == StepOp::ThisId || op == StepOp::IdField; }

constexpr size_t kShrinkMargin = 256;   // holgura bajo el lugar libre del ring al recortar
constexpr size_t kShrinkFloor = 4096;   // no se recorta un BYTES por debajo de esto (se descarta, contado)
std::atomic<uint64_t> gNetShrunk{0}, gNetDropped{0};

// Diagnostico de red: la ultima trama recortada/descartada con cuanto ocupaba el ring de su hilo, hace cuanto no daba
// vuelta el emisor y cuanto tenia pendiente de enviar (separa "emisor sin CPU" de "emisor esperando al socket"). El
// callback solo guarda numeros (atomicos, sin bloquear); el log lo escribe el hilo emisor (hooksLogStats).
struct NetPressure {
  std::atomic<uint64_t> seq{0};
  std::atomic<const char*> name{nullptr};
  std::atomic<size_t> frame{0}, used{0}, pend{0}, indirect{0};
  std::atomic<uint64_t> lagMs{0};
  std::atomic<bool> ok{false};
} gNetPressure;

void noteNetPressure(const char* name, size_t frame, bool ok) {
  size_t freeB = hookRingFree();
  gNetPressure.name.store(name, std::memory_order_relaxed);
  gNetPressure.frame.store(frame, std::memory_order_relaxed);
  gNetPressure.used.store(kHookRingBytes - std::min(freeB, kHookRingBytes), std::memory_order_relaxed);
  gNetPressure.pend.store(emitterPendBytes(), std::memory_order_relaxed);
  gNetPressure.indirect.store(indirectBytes(), std::memory_order_relaxed);
  gNetPressure.lagMs.store(emitterLagNs() / 1000000, std::memory_order_relaxed);
  gNetPressure.ok.store(ok, std::memory_order_relaxed);
  gNetPressure.seq.fetch_add(1, std::memory_order_release);
}

void emitHook(Ctx& c, uint8_t phase, const Extract& ex, uint64_t objId, const ReturnSite* site, const Saved* saved) {
  // Con nativetls en el libssl de la Conscrypt de plataforma, su tls.*/engine.* repite tls.native.* (y en telefonos su
  // lectura suele salir ilegible: conexion fantasma solo con la peticion). No se emite; el gancho sigue disparando (calla
  // TCP/engine de debajo). Con reglas de red si: la respuesta servida (net.iv.read) se empareja con este tls.write.
  if (c.a->dupNative && !ivnetActive() && sslHookCoversConscrypt()) return;
  Cost cost(kCostEmit);
  int nv = 0;
  for (uint8_t i = 0; i < ex.n; i++) if (!isIdStep(ex.steps[i].op)) nv++;
  if (c.a->state || c.a->stateRet) {  // como los campos: el agrupador guarda una copia por objeto
    c.maxStr = std::min<size_t>(c.maxStr, kStateMaxStr);
    c.maxBytes = std::min<size_t>(c.maxBytes, kStateMaxStr);
  }
  c.maxStr = hookValueCap(c.maxStr, c.a->nVar[phase], kHookRingBytes);
  c.maxBytes = hookValueCap(c.maxBytes, c.a->nVar[phase], kHookRingBytes);
  size_t cap = std::max(c.maxStr, c.maxBytes);
  std::vector<uint8_t>& f = hookFrame();
  HookFrameBusy frameBusy;
  WireWriter w(f);
  w.begin(MSG_HOOK); w.u64(monoNs()); w.u32(static_cast<uint32_t>(gettid())); w.u16(hookWireId(c.a->hook, gCount)); w.u8(phase);
  w.u64(objId); w.u8(static_cast<uint8_t>(nv));
  for (uint8_t i = 0; i < ex.n; i++) {
    const Step& s = ex.steps[i];
    if (isIdStep(s.op)) continue;
    if (f.size() + cap + kValueOverhead > kHookRingBytes) { w.valueUnreadable(); continue; }  // red de seguridad
    LocalFrame lf(c.jni, 32);  // las refs locales de cada valor se sueltan enseguida
    if (!lf.ok) { w.valueUnreadable(); continue; }
    if (phase == 0) writeEntryStep(c, w, f, i, s);
    else writeReturnStep(c, w, f, i, s, *site, saved);
  }
  w.end();
  // Contenedor (entrada) o retorno vigilado (stateret): sale como cambio, con el llamador real, y solo por el agrupador.
  if ((c.a->state && phase == 0) || (c.a->stateRet && phase == 1)) {
    {
      LocalFrame lf(c.jni, 32);  // las clases de los llamadores (stateWriterText) se sueltan enseguida
      stateContainerFrame(f, stateWriterText(c.ti, c.jni, c.th, c.a->m));
    }
    if (!stateCoalescer().offer(hookWireId(c.a->stateKey, gCount), objId, monoNs(), f, stateEmitHooks))
      countDropped(Channel::Hooks, DropWhy::HotCap);
    releaseHookFrameIfBig();
    return;
  }
  bool net = (gTable[c.a->hook].flags & kHookConn) != 0;
  // Red: una lectura/escritura sin bytes (EOF, handshake del SSLEngine, 0 consumidos) no es trafico: no se emite.
  if (net && c.bytesTotal == 0) { releaseHookFrameIfBig(); return; }
  if (c.a->iv == kIvNioWrite && ivnetActive()) {
    // Escritura NIO (no modificable): el sniffer mira los bytes ya armados en el BYTES (tag, recortado, total, n, datos).
    bool lost = c.bytesAt == SIZE_MAX || f[c.bytesAt + 1] != 0;
    uint32_t k = 0;
    if (!lost) for (int i = 0; i < 4; i++) k |= static_cast<uint32_t>(f[c.bytesAt + 6 + i]) << (8 * i);
    ivnetOnNioWrite(c.jni, objId, lost ? nullptr : f.data() + c.bytesAt + 10, k, (gTable[c.a->hook].flags & kHookTls) != 0, lost);
  }
  bool shrunk = false;
  if (net && c.bytesAt != SIZE_MAX) {
    // Degradar en vez de descartar: si la trama no entra en el lugar de este hilo (ring, o fuera del ring si es grande;
    // solo crece hasta que este hilo empuje), se recorta su BYTES final (truncated=1, totalLen original) en vez de
    // perder el evento entero.
    size_t freeB = hookRoom();
    if (f.size() > freeB) shrunk = shrinkLastBytes(f, c.bytesAt, freeB > kShrinkMargin ? freeB - kShrinkMargin : 0, kShrinkFloor);
  }
  bool ok = emit(f.data(), f.size(), Channel::Hooks);
  if (shrunk) gNetShrunk.fetch_add(1, std::memory_order_relaxed);
  if (!ok) gHookDrops[c.a->hook].fetch_add(1, std::memory_order_relaxed);
  if (!ok && net) gNetDropped.fetch_add(1, std::memory_order_relaxed);
  if ((shrunk || !ok) && net) noteNetPressure(gTable[c.a->hook].name, f.size(), ok);
  releaseHookFrameIfBig();
}

// Libera un estado descartado. Si es de un frame que salio por excepcion (e.depth >= liveFrom) y su gancho tiene OUTCOME
// (sql.exec), emite su HOOK de retorno con "threw": se descubre en el siguiente disparo del hilo.
void releaseDropped(Ctx& c, Saved& e, jint liveFrom) {
  SavedGuard guard{c.jni, &e};  // suelta las refs aunque emitHook lance
  if (e.depth >= liveFrom && !e.ambiguous && e.key) {
    const Armed* a = static_cast<const Armed*>(e.key);
    const HookSpec& hs = gTable[a->hook];
    if (hs.onReturn.has(StepOp::Outcome)) {
      Ctx u{c.ti, c.jni, c.th, a, c.own, currentMaxStr(), currentMaxBytes()};
      u.unwound = true;
      ReturnSite rs{};
      rs.kind = 'V';
      emitHook(u, 1, hs.onReturn, e.objId, &rs, &e);
    }
  }
}

// --- net.conn: host/puerto de la conexion leidos de campos (solo la primera vez por objId) ---

struct ConnInfo {
  std::string host;
  jint port = -1;
  bool done() const { return !host.empty() && port > 0; }
};

jobject objField(Ctx& c, jobject o, const char* name, std::string* sigOut = nullptr) {
  if (!o) return nullptr;
  std::string sig;
  jfieldID f = fieldByName(c, o, name, sig);
  if (!f || sig.empty() || (sig[0] != 'L' && sig[0] != '[')) return nullptr;
  if (sigOut) *sigOut = sig;
  return c.jni->GetObjectField(o, f);
}

bool intField(Ctx& c, jobject o, const char* name, jint& out) {
  if (!o) return false;
  std::string sig;
  jfieldID f = fieldByName(c, o, name, sig);
  if (!f || sig != "I") return false;
  out = c.jni->GetIntField(o, f);
  return true;
}

bool strField(Ctx& c, jobject o, const char* name, std::string& out) {
  std::string sig;
  jobject s = objField(c, o, name, &sig);
  if (!s || sig != "Ljava/lang/String;") return false;
  const char* u = c.jni->GetStringUTFChars(static_cast<jstring>(s), nullptr);
  if (!u) { c.jni->ExceptionClear(); return false; }
  out = u;
  c.jni->ReleaseStringUTFChars(static_cast<jstring>(s), u);
  return !out.empty();
}

// Texto de un InetAddress: el nombre si lo tiene (resuelto por DNS); si no, la IP (v4 o v6).
std::string inetHost(Ctx& c, jobject ia) {
  if (!ia) return {};
  jobject holder = objField(c, ia, "holder");
  std::string host;
  if (holder && strField(c, holder, "hostName", host)) return host;
  jobject h6 = objField(c, ia, "holder6");
  if (h6) {
    jobject ip = objField(c, h6, "ipaddress");
    if (isByteArray(c, ip) && c.jni->GetArrayLength(static_cast<jarray>(ip)) == 16) {
      uint8_t b[16];
      c.jni->GetByteArrayRegion(static_cast<jbyteArray>(ip), 0, 16, reinterpret_cast<jbyte*>(b));
      if (!c.jni->ExceptionCheck()) return formatIPv6(b);
      c.jni->ExceptionClear();
    }
  }
  jint addr = 0;
  if (holder && intField(c, holder, "address", addr)) return formatIPv4(addr);
  return {};
}

void setHost(ConnInfo& ci, std::string h) { if (ci.host.empty() && !h.empty()) ci.host = std::move(h); }
void setPort(ConnInfo& ci, jint p) { if (ci.port <= 0 && p > 0) ci.port = p; }

// Recorre las formas conocidas (por nombre de campo) hasta tener host y puerto:
//  - socket de Conscrypt (peerHostname/peerPort; si faltan, peerInfoProvider y el socket envuelto) y ConscryptEngine
//    (peerHostname + peerInfoProvider: val$host/val$port o this$0 = el socket);
//  - canales NIO (remoteAddress), Socket/DatagramSocket (impl), SocketImpl y DatagramPacket (address/port),
//    DatagramSocket conectado (connectedAddress/connectedPort), InetSocketAddress (holder: hostname/addr/port).
void resolveConn(Ctx& c, jobject o, ConnInfo& ci, int depth) {
  if (!o || depth > 4 || ci.done()) return;
  LocalFrame lf(c.jni, 32);
  if (!lf.ok) return;
  std::string s, sig;
  jint p = 0;
  if (fieldByName(c, o, "peerHostname", sig) && sig == "Ljava/lang/String;") {  // socket o engine de Conscrypt
    if (strField(c, o, "peerHostname", s)) setHost(ci, s);
    if (intField(c, o, "peerPort", p)) setPort(ci, p);
    if (!ci.done()) {
      jobject pip = objField(c, o, "peerInfoProvider");
      std::string h;
      if (pip && strField(c, pip, "val$host", h)) setHost(ci, h);
      if (pip && intField(c, pip, "val$port", p)) setPort(ci, p);
      if (pip) resolveConn(c, objField(c, pip, "this$0"), ci, depth + 1);
    }
    resolveConn(c, objField(c, o, "socket"), ci, depth + 1);
    return;
  }
  jobject holder = objField(c, o, "holder", &sig);
  if (holder && sig == "Ljava/net/InetSocketAddress$InetSocketAddressHolder;") {
    std::string h;
    if (strField(c, holder, "hostname", h)) setHost(ci, h);
    setHost(ci, inetHost(c, objField(c, holder, "addr")));
    if (intField(c, holder, "port", p)) setPort(ci, p);
    return;
  }
  resolveConn(c, objField(c, o, "remoteAddress"), ci, depth + 1);
  jobject ia = objField(c, o, "address", &sig);
  if (ia && sig == "Ljava/net/InetAddress;") {
    setHost(ci, inetHost(c, ia));
    if (intField(c, o, "port", p)) setPort(ci, p);
  }
  jobject ca = objField(c, o, "connectedAddress", &sig);
  if (ca && sig == "Ljava/net/InetAddress;") {
    setHost(ci, inetHost(c, ca));
    if (intField(c, o, "connectedPort", p)) setPort(ci, p);
  }
  resolveConn(c, objField(c, o, "impl"), ci, depth + 1);
}

// Emite net.conn si objId aun no se anuncio. Con host, en cuanto se lee; sin host, solo si `final` (ya no hay otra
// oportunidad: p. ej. el remitente de un recv UDP se conoce al volver): entonces sale una vez con host "" y port -1
// (cache negativa: un SSLEngine sin host o un SocketImpl desconocido no se re-resuelven en cada evento). El objId entra
// en gSeen solo si el HOOK se encolo (si se descarto, se reintenta en el proximo evento).
void maybeConn(Ctx& c, const HookSpec& h, uint8_t phase, uint64_t objId, jobject a, jobject b, bool final) {
  if (gConnHook < 0 || !(h.flags & kHookConn) || !objId || !c.own || gSeen.contains(objId)) return;
  ConnInfo ci;
  resolveConn(c, a, ci, 0);
  resolveConn(c, b, ci, 0);
  if (c.jni->ExceptionCheck()) c.jni->ExceptionClear();
  if (ci.host.empty() && !final) return;
  std::vector<uint8_t>& f = hookFrame();
  HookFrameBusy frameBusy;
  WireWriter w(f);
  w.begin(MSG_HOOK); w.u64(monoNs()); w.u32(static_cast<uint32_t>(gettid())); w.u16(static_cast<uint16_t>(gConnHook));
  w.u8(phase); w.u64(objId); w.u8(3);
  w.valueString(ci.host, c.maxStr);
  w.valueInt(ci.port);
  w.valueBool((h.flags & kHookTls) != 0);
  w.end();
  if (emit(f.data(), f.size(), Channel::Hooks)) gSeen.insert(objId);
  else gHookDrops[gConnHook].fetch_add(1, std::memory_order_relaxed);
}

// Un gancho kHookInner (SSLEngine, TCP) llamado debajo de un kHookOuter (stream de ConscryptEngineSocket): esos bytes
// ya salieron en claro como tls.*; no se duplican (ni su cifrado).
// Ultimo kHookOuter que entro en este hilo (profundidad de su frame y su metodo). Trivial: sin destructor.
struct OuterMark {
  jint depth;
  jmethodID m;
};
thread_local OuterMark tOuter;

void markOuter(Ctx& c, jint depth) { tOuter = OuterMark{depth, c.a->m}; }

// Se valida con UN GetFrameLocation: el frame a esa profundidad sigue siendo ese metodo (si el outer ya salio, normal o
// por excepcion, ahi hay otra cosa). Casos borde (ver la nota): solo se recuerda el outer mas reciente (TLS dentro de
// TLS: al volver del interno, el externo deja de callar a los de abajo: se emite de mas, nunca de menos); y TODO lo
// que corra debajo de un tls.* en el mismo hilo (p. ej. I/O de un TrustManager/OCSP durante el handshake) se calla.
// cur = profundidad del frame actual (ya calculada por onEntry: un solo GetFrameCount por disparo).
bool underOuter(Ctx& c, jint cur) {
  if (!tOuter.m || cur <= tOuter.depth) return false;
  jmethodID m = nullptr;
  jlocation loc = 0;
  if (c.ti->GetFrameLocation(c.th, cur - tOuter.depth, &m, &loc) != JVMTI_ERROR_NONE) return false;
  return m == tOuter.m;
}

// Objeto que identifica la conexion: this.<ID_FIELD> (o this si falta o es null).
jobject idObject(Ctx& c) {
  jobject self = nullptr;
  if (!thisObject(c, self)) return nullptr;
  if (c.a->idField) {
    jobject o = c.jni->GetObjectField(self, c.a->idField);
    if (o) return o;
  }
  return self;
}

// Reglas de red (fase 7, ivnet.h) en la entrada de un gancho de red con objId. Escrituras byte[]: los bytes al sniffer en
// trozos (sin depender de LIMITS). Lecturas: true = respuesta falsa servida (ya hizo ForceEarlyReturn).
bool ivEntry(Ctx& c, const HookSpec& h, uint64_t objId, jobject conn) {
  if (!c.own) return false;
  SavedStep arr;
  if (c.a->iv == kIvRead) {
    const Step* s = findStep(h.onReturn, StepOp::RetBytesFromEntry);
    jint off = 0, len = 0;
    if (!s || !readParam(c, s->a, arr) || !isByteArray(c, arr.ref) || !paramInt(c, s->b, off) || !paramInt(c, s->b + 1, len))
      return false;
    return ivnetOnReadEntry(c.ti, c.jni, c.th, objId, static_cast<jbyteArray>(arr.ref), off, len, conn);
  }
  if (c.a->iv != kIvWrite) return false;
  jint off = 0, len = -1;
  const Step* s = findStep(h.onEntry, StepOp::ArgBytes);
  bool ok = s ? readParam(c, s->a, arr) && paramInt(c, s->b, off) && paramInt(c, s->c, len)
              : (s = findStep(h.onEntry, StepOp::Arg)) != nullptr && readParam(c, s->a, arr);
  if (ok && !arr.ref) return false;   // write(null): la escritura real lanza sin escribir nada
  if (!ok || !isByteArray(c, arr.ref)) { ivnetOnWriteLost(objId); return false; }
  auto ba = static_cast<jbyteArray>(arr.ref);
  jsize alen = c.jni->GetArrayLength(ba);
  if (len < 0) len = alen;   // write(byte[])
  if (off < 0 || off > alen - len) return false;   // idem: IndexOutOfBounds antes de escribir
  uint8_t tmp[4096];
  bool tls = (h.flags & kHookTls) != 0;
  for (jint at = 0; at < len;) {
    jint k = std::min<jint>(len - at, static_cast<jint>(sizeof tmp));
    c.jni->GetByteArrayRegion(ba, off + at, k, reinterpret_cast<jbyte*>(tmp));
    if (c.jni->ExceptionCheck()) { c.jni->ExceptionClear(); ivnetOnWriteLost(objId); return false; }
    ivnetOnWrite(c.jni, objId, tmp, static_cast<size_t>(k), tls, conn);
    at += k;
  }
  return false;
}

bool frameCount(Ctx& c, jint& depth) {
  Cost cost(kCostFrameCount);
  return c.ti->GetFrameCount(c.th, &depth) == JVMTI_ERROR_NONE;
}

void onEntry(Ctx& c, const HookSpec& h) {
  // Un solo GetFrameCount por disparo: lo usan la pila de estados (track) y la marca TLS (outer/inner).
  jint depth = 0;
  bool needDepth = c.a->track || (h.flags & (kHookOuter | kHookInner));
  bool haveDepth = needDepth && frameCount(c, depth);
  bool tracked = c.a->track && haveDepth;
  if (c.a->track && !tracked && c.a->cap) countDropped(Channel::Hooks, DropWhy::NoDepth);  // sin profundidad no se apila: su retorno no saldra
  // Location 0 como cabeza de un bucle y ya hay una entrada de este metodo a esta profundidad: puede ser otra vuelta
  // del mismo frame o una llamada NUEVA tras otra que salio por excepcion; no se distingue. No se emite la entrada
  // (descarte contado) y el frame queda ambiguo: su retorno sale con UNREADABLE en lo capturado, nunca con datos de
  // otra llamada.
  if (tracked && c.a->zeroIsTarget && tSaved.topIs(depth, c.a)) {
    tSaved.markTopAmbiguous([&](Saved& e) { releaseSaved(c.jni, e); });
    countDropped(Channel::Hooks, DropWhy::Ambiguous);
    if (c.a->iv == kIvWrite && ivnetActive()) ivnetOnWriteLost(0);
    return;
  }
  if ((h.flags & kHookOuter) && haveDepth) markOuter(c, depth);
  bool skip = (h.flags & kHookInner) && haveDepth && underOuter(c, depth);
  uint64_t objId = 0;
  bool served = false;
  if (c.a->wantId && !skip) {
    LocalFrame lf(c.jni, 32);
    if (lf.ok) {
      jobject id = idObject(c);
      objId = identity(c, id);
      SavedStep peer{};
      if (h.peerArg >= 0) readParam(c, h.peerArg, peer);
      // Sin host en la entrada, el retorno puede tenerlo todavia (paquete recibido o SocketAddress devuelto).
      bool laterChance = h.onReturn.has(StepOp::Packet) || (h.onReturn.n > 0 && isRef(c.a->ret.c_str()));
      maybeConn(c, h, 0, objId, id, peer.ref, !laterChance);
      // Antes de guardar la entrada: una lectura servida vuelve por ForceEarlyReturn (sin return*, sin Saved que limpiar).
      if (c.a->iv && objId && ivnetActive()) served = ivEntry(c, h, objId, id);
    } else if (c.a->iv == kIvWrite && ivnetActive()) {
      ivnetOnWriteLost(0);
    }
  }
  if (served) { c.forced = true; return; }
  if ((c.a->state || c.a->stateRet) && !skip) {  // la misma identidad (etiqueta JVMTI) que las vigilancias de campos; 0 si es estatico
    LocalFrame lf(c.jni, 32);
    jobject self = nullptr;
    if (lf.ok && thisObject(c, self)) objId = static_cast<uint64_t>(stateTag(c.ti, self));
  }
  if (tracked) {
    Saved s{};
    s.depth = depth;
    s.key = c.a;
    s.objId = objId;
    s.t0 = monoNs();
    s.skip = skip;
    if (c.a->saveEntry && !skip) {
      LocalFrame lf(c.jni, 32);
      for (uint8_t i = 0; i < h.onReturn.n && lf.ok; i++) saveStep(c, h.onReturn.steps[i], s.st[i]);
    }
    SavedGuard own{c.jni, &s};  // las refs del Saved nuevo se sueltan si push lanza antes de apilarlo
    if (tSaved.push(s, [&](Saved& e) { releaseDropped(c, e, depth); })) countDropped(Channel::Hooks, DropWhy::Evicted);
    own.s = nullptr;  // apilado: ahora es de tSaved
  }
  if (c.a->entryEvent && !skip) emitHook(c, 0, h.onEntry, objId, nullptr, nullptr);
}

void onReturn(Ctx& c, const HookSpec& h, const ReturnSite& site) {
  Saved saved{};
  bool have = false;
  jint depth = 0;
  if (c.a->track && frameCount(c, depth))
    have = tSaved.popMatch(depth, c.a, saved, [&](Saved& e) { releaseDropped(c, e, depth + 1); });
  SavedGuard guard{c.jni, have ? &saved : nullptr};  // se suelta aunque emitHook lance
  if (!have && c.a->cap && c.a->saveEntry) return;  // su entrada se descarto por el tope (ya contado)
  // async: un retorno sin su entrada (categoria encendida a mitad de la llamada) desalinearia la pila de AsyncPairer.
  if (!have && c.a->saveEntry && std::strcmp(h.category, "async") == 0) return;
  if ((have && saved.skip) || (!have && (h.flags & kHookInner))) return;  // callado (o sin su entrada: no se sabe)
  bool usable = have && !saved.ambiguous;
  for (uint8_t i = 0; i < h.onReturn.n; i++)
    if (h.onReturn.steps[i].op == StepOp::Outcome && h.onReturn.steps[i].a == 1) return;  // OUTCOME_THREW_ONLY: retorno normal, nada
  // stateret de instancia sin la etiqueta de `this` de su entrada (desalojada, armada a mitad de la llamada, frame ambiguo
  // o sin etiqueta): no se sabe de que objeto es; con obj 0 se agruparia con otras instancias. Se descarta contado.
  if (c.a->stateRet && !c.a->isStatic && (!usable || saved.objId == 0)) {
    countDropped(Channel::Hooks, have ? DropWhy::Ambiguous : DropWhy::Other);
    return;
  }
  uint64_t objId = usable ? saved.objId : 0;  // stateret: la etiqueta de `this` guardada en la entrada (0 si es estático)
  if (objId && (h.flags & kHookConn) && !gSeen.contains(objId) && h.onReturn.n > 0) {
    // Recepcion UDP sin conectar: el remitente recien se conoce al volver (paquete guardado o SocketAddress devuelto).
    LocalFrame lf(c.jni, 32);
    jobject ret = nullptr;
    if (lf.ok && site.kind == 'L' && gLocals && c.own) c.ti->GetLocalObject(c.th, 0, site.reg, &ret);
    jobject pkt = nullptr;
    for (uint8_t i = 0; i < h.onReturn.n; i++)
      if (h.onReturn.steps[i].op == StepOp::Packet && saved.st[i].ok) pkt = saved.st[i].ref;
    if (lf.ok) maybeConn(c, h, 1, objId, pkt, ret, true);
  }
  if (h.onReturn.n > 0) emitHook(c, 1, h.onReturn, objId, &site, usable ? &saved : nullptr);
}

// --- Capturas (fase 5): copia profunda acotada de this/args/ret en el instante del disparo ---

constexpr size_t kMaxCopies = 16;  // copias por disparo (args se expande a un paso por argumento, hasta 8)

// Valores INT omitidas/recortadas de un HOOK capture: tag 2 + i32 en `at`.
void patchInt(std::vector<uint8_t>& f, size_t at, uint32_t v) {
  for (int i = 0; i < 4; i++) f[at + 1 + i] = static_cast<uint8_t>(v >> (8 * i));
}

// Una copia como BYTES. isRef: `ref` es la raiz objeto (se suelta); si no, `root` escribe el valor de la raiz (primitivo,
// void o ilegible) y la copia no tiene nodos. Devuelve las banderas; bytesAt = offset del BYTES (SIZE_MAX si UNREADABLE).
template <class RootFn>
uint8_t writeCopy(Ctx& c, std::vector<uint8_t>& f, WireWriter& w, const char* step, uint8_t depth, const CaptureOpts& o,
                  uint64_t deadline, bool isRefRoot, jobject ref, RootFn&& root, size_t& bytesAt) {
  size_t at = f.size();
  w.u8(13); w.u8(0); w.u32(0); w.u32(0);
  size_t base = f.size();
  uint8_t flags = 0;
  if (isRefRoot) {
    Cost cost(kCostCopy);
    flags = copyObjectJni(c.ti, c.jni, ref, step, depth, o, c.maxStr, c.maxBytes, f, o.bytes, deadline);
  } else {
    CopyWriter cw(f, o.bytes);
    if (WireWriter* rw = cw.root(step, 0xFFFF)) root(*rw);
    cw.finish(0, 0);
    if (cw.cut()) flags |= kCopyCut;
  }
  auto len = static_cast<uint32_t>(f.size() - base);
  if (!len) {  // ni la cabecera entro en `bytes`
    f.resize(at);
    w.valueUnreadable();
    bytesAt = SIZE_MAX;
    return flags | kCopyCut;
  }
  for (int i = 0; i < 4; i++) {
    f[at + 2 + i] = static_cast<uint8_t>(len >> (8 * i));
    f[at + 6 + i] = static_cast<uint8_t>(len >> (8 * i));
  }
  bytesAt = at;
  return flags;
}

FrameCache gFrameCache(kFrameCacheCap);

// Texto de la pila Java (16 marcos desde el 1, un marco por linea). Cualquier error JVMTI -> menos marcos o "" (nunca falla).
// Solo marcos enteros dentro de `budget` bytes; si el plazo del disparo (`deadline`) ya paso, no consulta mas marcos. `truncated`
// sale true si falto algun marco (por bytes, por tiempo o por no poder leer la pila).
std::string captureStackText(Ctx& c, uint64_t deadline, size_t budget, bool& truncated) {
  jvmtiFrameInfo fr[kStackFrames];
  jint n = 0;
  truncated = false;
  truncated = true;  // sale true salvo que se lean todos los marcos; sin marcos devuelve solo el marcador "..."
  if (monoNs() >= deadline) return fitFrames({}, budget, truncated);
  if (c.ti->GetStackTrace(c.th, 1, kStackFrames, fr, &n) != JVMTI_ERROR_NONE || n <= 0) return fitFrames({}, budget, truncated);
  truncated = false;
  std::vector<std::string> lines;
  for (jint i = 0; i < n; i++) {
    if (monoNs() >= deadline) { truncated = true; break; }  // antes de resolver cada marco, incluido el 0
    jmethodID m = fr[i].method;
    std::string head = gFrameCache.get(reinterpret_cast<uintptr_t>(m), [&] {
      std::string cls, name, sig;
      jclass dc = nullptr;
      char *cs = nullptr, *nm = nullptr, *ms = nullptr;
      if (c.ti->GetMethodDeclaringClass(m, &dc) == JVMTI_ERROR_NONE && dc &&
          c.ti->GetClassSignature(dc, &cs, nullptr) == JVMTI_ERROR_NONE && cs)
        cls = cs;
      if (c.ti->GetMethodName(m, &nm, &ms, nullptr) == JVMTI_ERROR_NONE) {
        if (nm) name = nm;
        if (ms) sig = ms;
      }
      if (cs) c.ti->Deallocate(reinterpret_cast<unsigned char*>(cs));
      if (nm) c.ti->Deallocate(reinterpret_cast<unsigned char*>(nm));
      if (ms) c.ti->Deallocate(reinterpret_cast<unsigned char*>(ms));
      if (dc) c.jni->DeleteLocalRef(dc);
      std::string t = frameText(cls, name, sig, 0);
      return t.substr(0, t.rfind('|'));  // sin la linea: depende de la posicion, no del metodo
    });
    lines.push_back(head + "|" + std::to_string(lineOfLocation(c.ti, m, fr[i].location)));
  }
  return fitFrames(lines, budget, truncated);
}

// Disparo de un gancho capture (entrada o un return*, con pasos; sp = la especificacion vigente): presupuesto de bytes ->
// ficha -> lugar -> copia (un solo tiempo `ms` para todo el disparo) -> HOOK por el ring de ganchos con
// [INT omitidas, INT recortadas, STRING firma, BYTES copia...]. Lo que no se copia suma omitidas (nunca en silencio).
void captureFire(Ctx& c, const CaptureSpec* sp, bool entry, const ReturnSite* site) {
  Cost cost(kCostCapture);
  size_t d = c.a->hook - gCount;
  const Extract& ex = entry ? sp->onEntry : sp->onReturn;
  const CaptureOpts& o = *sp->opts;
  CaptureCounters& cnt = gCapCount[d];
  uint64_t now = monoNs(), tsc = copyTsc();  // el TSC junto a `now`: la ventana de reutilizacion del reloj empieza aqui
  // sin presupuesto no se gasta ficha; el presupuesto se cobra despues, con el tamano real
  if (!gCapBudget[d].admit(now) || !gCapBucket[d].take(now)) {
    uint32_t om = cnt.omitted.fetch_add(1, std::memory_order_relaxed) + 1;
    // metodo caliente: la captura de predicado se apaga sola; el resumen por segundo ya lleva las omitidas al cliente
    if (capAutoOff(gTable[c.a->hook].name, om, cnt))
      HLOG("captura %s: apagada sola, su metodo es caliente (%u llamadas omitidas); se re-arma al relanzar la app", gTable[c.a->hook].name, om);
    return;
  }
  size_t copies = 0;
  for (uint8_t i = 0; i < ex.n; i++)
    copies += static_cast<CopyFrom>(ex.steps[i].a) == CopyFrom::Args ? std::min<size_t>(c.a->params.size(), 8) : 1;
  copies = std::min(copies, kMaxCopies);
  size_t stackBytes = o.noStack ? 0 : stackBudget(o.bytes) + kStackHeaderMargin;  // el mismo presupuesto que se serializa
  size_t need = copies * o.bytes + 1024 + stackBytes;
  // Una trama >= kIndirectMin va siempre fuera del ring (emit): esa solo con el tope de 2 MiB fuera del ring; una chica
  // tambien entra si deja la reserva de 32 KiB en el ring del hilo. El tope fuera del ring se lee y despues se usa: con
  // hilos concurrentes se puede pasar hasta una `need` por hilo.
  bool inRing = need < kIndirectMin && hookRingFree() >= need + kCaptureRingReserve;
  if (!inRing && (indirectBytes() + need > kCaptureIndirectMax || hookRoom() < need)) {
    cnt.omitted.fetch_add(1, std::memory_order_relaxed);
    return;
  }
  copyFireStart(now, tsc);
  uint64_t deadline = now + static_cast<uint64_t>(o.ms) * 1000000ull;  // por disparo, no por copia
  c.maxStr = std::min<size_t>(c.maxStr, o.bytes);
  c.maxBytes = std::min<size_t>(c.maxBytes, o.bytes);
  std::vector<uint8_t>& f = hookFrame();
  HookFrameBusy frameBusy;
  // Una reserva por disparo (el bufer del hilo se reutiliza): las copias llenas + el mayor value que se escribe antes de
  // deshacerse (a lo sumo uno a la vez). Asi WireWriter no realoca en medio del recorrido.
  f.reserve(1024 + c.a->sig.size() + copies * (o.bytes + 1024) + std::max(c.maxStr, c.maxBytes) + stackBytes);
  WireWriter w(f);
  // `now` sirve de marca de tiempo y de cobro: en el emulador (HPET) cada lectura del reloj cuesta ~10-30 us.
  w.begin(MSG_HOOK); w.u64(now); w.u32(static_cast<uint32_t>(gettid())); w.u16(hookWireId(c.a->hook, gCount));
  w.u8(entry ? 0 : 1); w.u64(apiObserveId());
  size_t nAt = f.size();
  w.u8(0);
  size_t omittedAt = f.size();
  w.valueInt(0);
  size_t truncatedAt = f.size();
  w.valueInt(0);
  w.valueString(c.a->sig, 4096);
  uint8_t nv = 3, flags = 0;
  size_t lastBytes = SIZE_MAX;
  char step[8];
  auto unreadable = [](WireWriter& rw) { rw.valueUnreadable(); };
  auto one = [&](const char* name, uint8_t depth, bool isRefRoot, jobject ref, auto&& root) {
    if (nv >= 3 + copyLimit(kMaxCopies, o.noStack)) {  // hueco libre para "stack"
      if (ref) c.jni->DeleteLocalRef(ref);
      if (!o.noStack) flags |= kCopyCut;  // la pila desplazo una copia: recortado, no en silencio
      return;
    }
    flags |= writeCopy(c, f, w, name, depth, o, deadline, isRefRoot, ref, root, lastBytes);
    nv++;
  };
  auto arg = [&](int i, uint8_t depth) {
    std::snprintf(step, sizeof step, "arg%d", i);
    SavedStep st;
    if (i < 0 || static_cast<size_t>(i) >= c.a->params.size() || !readParam(c, i, st)) {  // la sobrecarga no lo tiene
      one(step, depth, false, nullptr, unreadable);
      return;
    }
    const std::string& desc = c.a->params[static_cast<size_t>(i)];
    if (isRef(desc.c_str())) one(step, depth, true, st.ref, unreadable);
    else one(step, depth, false, nullptr, [&](WireWriter& rw) { writeValue(c, rw, f, desc, st); });
  };
  for (uint8_t i = 0; i < ex.n; i++) {
    const Step& s = ex.steps[i];
    auto depth = static_cast<uint8_t>(s.b);
    switch (static_cast<CopyFrom>(s.a)) {
      case CopyFrom::This: {
        jobject self = nullptr;
        if (thisObject(c, self)) one("this", depth, true, self, unreadable);
        else if (c.a->isStatic) one("this", depth, false, nullptr, [](WireWriter& rw) { rw.valueString("<estático>", 16); });  // sin this: marcador claro
        else one("this", depth, false, nullptr, unreadable);  // this ilegible (sin locals / no own)
        break;
      }
      case CopyFrom::Arg: arg(s.c, depth); break;
      case CopyFrom::Args:
        for (size_t k = 0; k < c.a->params.size() && k < 8; k++) arg(static_cast<int>(k), depth);
        break;
      case CopyFrom::Ret: {
        if (!site) break;
        jobject r = nullptr;
        bool ref = site->kind != 'V' && isRef(c.a->ret.c_str()), got = false;
        if (ref && gLocals) {
          Cost lc(kCostLocal);
          got = c.ti->GetLocalObject(c.th, 0, site->reg, &r) == JVMTI_ERROR_NONE;
        }
        if (got)
          one("ret", depth, true, r, unreadable);
        else if (ref)
          one("ret", depth, false, nullptr, unreadable);
        else
          one("ret", depth, false, nullptr, [&](WireWriter& rw) { writeReturnRegister(c, rw, f, *site); });
        break;
      }
    }
  }
  if (!o.noStack) {  // copia "stack" al final (el hueco ya estaba reservado)
    bool cut = false;
    std::string st = captureStackText(c, deadline, std::min(stackBudget(o.bytes), c.maxStr), cut);  // maxStr al encajar marcos enteros
    flags |= writeCopy(c, f, w, "stack", 0, o, deadline, false, nullptr,
                       [&](WireWriter& rw) { rw.valueString(st, st.size() + 1); }, lastBytes) | (cut ? kCopyCut : 0);
    nv++;
  }
  f[nAt] = nv;
  uint32_t truncated = flags ? cnt.truncated.fetch_add(1, std::memory_order_relaxed) + 1
                             : cnt.truncated.load(std::memory_order_relaxed);
  uint32_t omitted = cnt.omitted.load(std::memory_order_relaxed);
  patchInt(f, omittedAt, omitted);
  patchInt(f, truncatedAt, truncated);
  w.end();
  // Si igual no cabe, se corta la ultima copia (cualquier prefijo de una copia se decodifica).
  size_t room = hookRoom();
  if (f.size() > room && lastBytes != SIZE_MAX &&
      shrinkLastBytes(f, lastBytes, room > kShrinkMargin ? room - kShrinkMargin : 0, 64) && !flags) {
    truncated = cnt.truncated.fetch_add(1, std::memory_order_relaxed) + 1;
    patchInt(f, truncatedAt, truncated);
  }
  Cost ec(kCostCapEmit);
  gCapBudget[d].charge(now, f.size());  // la CPU de la copia ya se gasto, salga o no
  if (emit(f.data(), f.size(), Channel::Hooks)) {
    cnt.reportedOmitted.store(omitted, std::memory_order_relaxed);
    cnt.reportedTruncated.store(truncated, std::memory_order_relaxed);
  } else {
    cnt.omitted.fetch_add(1, std::memory_order_relaxed);  // la captura se perdio: cuenta como omitida
    gHookDrops[c.a->hook].fetch_add(1, std::memory_order_relaxed);
  }
  releaseHookFrameIfBig();
}

// Resumen por segundo (hilo emisor): un HOOK [INT omitidas, INT recortadas] por gancho capture cuyos contadores
// cambiaron desde lo ultimo que salio. Va directo a la tanda del emisor (no por un ring).
void captureSummaries(std::vector<uint8_t>& out) {
  static uint64_t lastNs;
  uint64_t now = monoNs();
  if (!gAnyCapture.load(std::memory_order_acquire) || now - lastNs < 1000000000ull) return;
  lastNs = now;
  size_t dyn = slotCount() - gCount;
  for (size_t d = 0; d < dyn; d++) {
    if (!gCapSpec[d].load(std::memory_order_acquire)) continue;
    CaptureCounters& cnt = gCapCount[d];
    uint32_t om = cnt.omitted.load(std::memory_order_relaxed), tr = cnt.truncated.load(std::memory_order_relaxed);
    if (om == cnt.reportedOmitted.load(std::memory_order_relaxed) && tr == cnt.reportedTruncated.load(std::memory_order_relaxed))
      continue;
    WireWriter w(out);
    w.begin(MSG_HOOK); w.u64(now); w.u32(static_cast<uint32_t>(gettid()));
    w.u16(hookWireId(static_cast<uint16_t>(gCount + d), gCount));
    w.u8(0); w.u64(0); w.u8(2);
    w.valueInt(static_cast<int32_t>(om));
    w.valueInt(static_cast<int32_t>(tr));
    w.end();
    cnt.reportedOmitted.store(om, std::memory_order_relaxed);
    cnt.reportedTruncated.store(tr, std::memory_order_relaxed);
  }
}

// jfieldID de Buffer/ByteBuffer/DatagramPacket (clases de arranque). Si falta alguno, esos pasos dan UNREADABLE.
void initNetFields(JNIEnv* jni) {
  auto field = [&](jclass k, const char* name, const char* sig) -> jfieldID {
    jfieldID f = k ? jni->GetFieldID(k, name, sig) : nullptr;
    if (!f) jni->ExceptionClear();
    return f;
  };
  auto cls = [&](const char* name) -> jclass {
    jclass k = jni->FindClass(name);
    if (!k) jni->ExceptionClear();
    return k;
  };
  jclass buf = cls("java/nio/Buffer"), bb = cls("java/nio/ByteBuffer"), dp = cls("java/net/DatagramPacket");
  gNet.position = field(buf, "position", "I");
  gNet.hb = field(bb, "hb", "[B");
  gNet.offset = field(bb, "offset", "I");
  gNet.buf = gNet.position && gNet.hb && gNet.offset;
  gNet.pBuf = field(dp, "buf", "[B");
  gNet.pOffset = field(dp, "offset", "I");
  gNet.pLength = field(dp, "length", "I");
  gNet.packet = gNet.pBuf && gNet.pOffset && gNet.pLength;
  for (jclass k : {buf, bb, dp})
    if (k) jni->DeleteLocalRef(k);
  if (!gNet.buf || !gNet.packet) HLOG("ganchos de red: campos de ByteBuffer=%d DatagramPacket=%d", gNet.buf, gNet.packet);
}

}  // namespace

// Recorre las clases YA cargadas y arma las que estan en `want` (clave = nombre interno, con L...; si fullSig). Para
// attach: ClassPrepare ya paso para ellas. arm() deduplica si luego llega ClassPrepare. Devuelve las coincidencias.
static int armLoadedClasses(jvmtiEnv* ti, JNIEnv* jni,
                            const std::unordered_map<std::string_view, std::vector<uint16_t>>& want, bool fullSig) {
  int hit = 0;
  jint n = 0;
  jclass* ks = nullptr;
  if (ti->GetLoadedClasses(&n, &ks) != JVMTI_ERROR_NONE || !ks) return 0;
  for (jint i = 0; i < n; i++) {
    jint st = 0;
    char* sig = nullptr;
    if (ti->GetClassStatus(ks[i], &st) == JVMTI_ERROR_NONE && (st & JVMTI_CLASS_STATUS_PREPARED) &&
        ti->GetClassSignature(ks[i], &sig, nullptr) == JVMTI_ERROR_NONE && sig) {
      if (const std::vector<uint16_t>* ids = hookIdsForLoadedSig(want, sig, fullSig)) {
        hit++;
        resolveClass(ti, jni, ks[i], *ids);
      }
    }
    dealloc(ti, sig);
    jni->DeleteLocalRef(ks[i]);  // hilo servidor / VMInit: las refs locales no se sueltan solas
  }
  dealloc(ti, ks);
  return hit;
}

// Los pendientes que no son del boot classpath (los unicos que dependen de ClassPrepare).
template <class Map>
static std::unordered_map<std::string_view, std::vector<uint16_t>> pendingNonBoot(const Map& m) {
  std::unordered_map<std::string_view, std::vector<uint16_t>> out;
  for (const auto& e : m) {
    uint16_t id = e.second.front();
    if (gStatus[id].load(std::memory_order_acquire) == kHookPending && !isBootClass(gTable[id].cls)) out.emplace(e.first, e.second);
  }
  return out;
}

static bool gAttached = false;  // el agente se cargo con la app viva: sus clases ya estan cargadas (no habra ClassPrepare)
void hooksSetAttached(bool on) { gAttached = on; }

void hooksInit(jvmtiEnv* ti, JNIEnv* jni, bool testHooks) {
  uint64_t t0 = monoNs();
  struct Done {  // en toda salida: el hilo servidor espera esto antes de atender un HOOKS_ADD
    ~Done() { if (gInitState.load() == 0) gInitState.store(1, std::memory_order_release); }
  } done;
  gTestHooks = testHooks;
  size_t n = 0;
  const HookSpec* fixed = hookTable(&n);
  if (n > kDynamicHookBase) n = kDynamicHookBase;  // los ids de cable de los dinamicos empiezan en 0x4000
  const size_t total = n + kMaxDynamic;
  // Nunca se liberan (como el resto del estado global: ningun destructor estatico corre bajo un callback al salir).
  auto* table = new HookSpec[total]();
  std::copy(fixed, fixed + n, table);
  gCount = n;
  gStatus = new std::atomic<uint8_t>[total];
  for (size_t i = 0; i < total; i++) gStatus[i].store(kHookPending);
  gHits = new std::atomic<uint64_t>[total]();
  gHitNs = new std::atomic<uint64_t>[total]();
  gHookDrops = new std::atomic<uint64_t>[total]();
  gTable = table;
  emitterSetCaptureSummaries(captureSummaries);
  auto* byClass = new std::unordered_map<std::string_view, std::vector<uint16_t>>;
  gClassNames = new std::vector<std::string>;
  gClassNames->reserve(gCount);  // sin realocar: las claves de byClass apuntan aqui

  jclass ba = jni->FindClass("[B");
  if (ba) { gByteArray = static_cast<jclass>(jni->NewGlobalRef(ba)); jni->DeleteLocalRef(ba); }
  else jni->ExceptionClear();

  jvmtiCapabilities caps{};
  ti->GetCapabilities(&caps);
  gLocals = caps.can_access_local_variables;
  bool can = caps.can_generate_breakpoint_events && caps.can_get_bytecodes && gByteArray;
  for (size_t i = 0; i < gCount; i++) {
    std::string why;
    auto id = static_cast<uint16_t>(i);
    // Ganchos de prueba (e2e): solo en la fixture. En cualquier otra app ni se anuncian ni se arman (ByteArrayInputStream.read
    // disparaba miles de veces en el arranque de Kino).
    if (!testHooks && std::strcmp(gTable[i].category, kTestCategory) == 0) continue;
    if (!gIntervene && std::strcmp(gTable[i].category, kIvCategory) == 0) continue;   // ALPN: solo con `allow intervene`
    if (!validateHook(gTable, i, why)) { setStatus(id, kHookUnavailable, ("gancho invalido: " + why).c_str()); continue; }
    // Virtuales antes de mirar los breakpoints: los de excepciones (events.cpp) no los necesitan. net.conn sin
    // breakpoints queda "activo" pero nunca dispara (lo emiten los ganchos de red).
    if (gTable[i].flags & kHookVirtual) {  // sin metodo: su HOOK_DEF sale ya; lo emite el motor o events.cpp
      if (setStatus(id, kHookAvailable, nullptr) && std::strcmp(gTable[i].name, kNetConnName) == 0) gConnHook = id;
      continue;
    }
    if (!can) { setStatus(id, kHookUnavailable, "sin breakpoints"); continue; }
    std::string name = std::string("L") + gTable[i].cls + ";";
    auto it = byClass->find(name);
    if (it == byClass->end()) {
      gClassNames->push_back(std::move(name));
      it = byClass->emplace(std::string_view(gClassNames->back()), std::vector<uint16_t>()).first;
    }
    it->second.push_back(id);
  }
  if (can) initNetFields(jni);
  if (!can || byClass->empty()) { HLOG("ganchos: %zu en la tabla, ninguno armable", gCount); return; }
  // El evento Breakpoint (en ART instala un listener global) solo si queda al menos un gancho armable.
  if (ti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_BREAKPOINT, nullptr) != JVMTI_ERROR_NONE) {
    HLOG("ganchos: no se pudo habilitar el evento Breakpoint");
    for (const auto& e : *byClass)
      for (uint16_t j : e.second) setStatus(j, kHookUnavailable, "sin evento Breakpoint");
    return;
  }
  gByClass = byClass;  // solo lectura desde aqui

  // El fin de hilo suelta las global refs guardadas en la entrada (tSaved).
  if (ti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_THREAD_END, nullptr) != JVMTI_ERROR_NONE)
    HLOG("ganchos: no se pudo habilitar ThreadEnd (los estados de hilos muertos no se liberan)");
  // ClassPrepare antes de pedir las del sistema: una clase preparada entre medio se resuelve dos veces (idempotente).
  bool prepare = ti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_CLASS_PREPARE, nullptr) == JVMTI_ERROR_NONE;
  if (!prepare) HLOG("ganchos: no se pudo habilitar ClassPrepare (solo clases ya cargadas o del sistema)");
  gPrepareOk = prepare;

  // Sin recorrer GetLoadedClasses (27k clases en Kino: GetClassStatus + GetClassSignature por clase, en el hilo
  // principal antes de que corra la app): el agente solo se carga al arrancar (wrap), y en VMInit no hay cargada ninguna
  // clase fuera del boot classpath (el codigo de la app aun no corrio). Las del boot classpath se piden por nombre
  // (FindClass: la busca si ya esta cargada o la carga sin inicializar); las demas llegan por ClassPrepare.
  uint64_t t1 = monoNs();
  int found = 0;
  for (const auto& e : *gByClass) {
    uint16_t id = e.second.front();
    if (gStatus[id].load(std::memory_order_acquire) != kHookPending) continue;
    if (!isBootClass(gTable[id].cls)) {
      if (!prepare) for (uint16_t j : e.second) setStatus(j, kHookUnavailable, "sin ClassPrepare");
      continue;
    }
    jclass k = jni->FindClass(gTable[id].cls);
    if (!k) {
      jni->ExceptionClear();
      for (uint16_t j : e.second) setStatus(j, kHookUnavailable, "la clase no existe en esta version");
      continue;
    }
    found++;
    resolveClass(ti, jni, k, e.second);
    jni->DeleteLocalRef(k);
  }
  // Attach: lo que no es del boot classpath ya esta cargado y ClassPrepare no volvera a pasar por ello.
  if (gAttached && prepare) armLoadedClasses(ti, jni, pendingNonBoot(*gByClass), true);
  uint64_t t2 = monoNs();
  gInitState.store(2, std::memory_order_release);
  HLOG("ganchos: %zu en la tabla, %d metodos armados; hooksInit %llu ms (tabla %llu, FindClass+armado %d clases %llu)",
       gCount, gArmedN.load(), static_cast<unsigned long long>((t2 - t0) / 1000000),
       static_cast<unsigned long long>((t1 - t0) / 1000000), found, static_cast<unsigned long long>((t2 - t1) / 1000000));
}

// --- Ganchos dinamicos (cfg= y HOOKS_ADD) ---

// HOOK_DEF de una ranura dinamica recien ocupada (aun pendiente; el armado o "(no disponible)" mandan otro). Si el
// registro lo rechaza, la ranura queda no disponible (como en setStatus: ningun HOOK sin su definicion).
static bool announceDynamic(uint16_t slot) {
  const HookSpec& h = gTable[slot];
  std::vector<uint8_t> f;
  WireWriter w(f);
  w.begin(MSG_HOOK_DEF); w.u16(hookWireId(slot, gCount)); w.str(stateWireCategory(h.category)); w.str(h.name); w.end();
  if (!emitterRegisterHookDef(f.data(), f.size())) {
    gStatus[slot].store(kHookUnavailable, std::memory_order_release);
    HLOG("gancho dinamico %u %s: no disponible - HOOK_DEF rechazado por el registro", hookWireId(slot, gCount), h.name);
    return false;
  }
  return true;
}

// Especificacion de captura de la ranura dinamica `slot` (h ya internado): reutiliza una igual o agrega una nueva
// (tope kMaxCaptureSpecs), la publica y ajusta la cubeta (sin perder ni inventar fichas). Con gDynMu tomado.
static bool publishCapture(uint16_t slot, const HookSpec& h) {
  auto same = [](const Extract& a, const Extract& b) {
    if (a.n != b.n) return false;
    for (uint8_t i = 0; i < a.n; i++)
      if (a.steps[i].op != b.steps[i].op || a.steps[i].a != b.steps[i].a || a.steps[i].b != b.steps[i].b ||
          a.steps[i].c != b.steps[i].c)
        return false;
    return true;
  };
  const CaptureSpec* sp = nullptr;
  for (const CaptureSpec& e : gCapSpecs)
    if (e.opts == h.capture && same(e.onEntry, h.onEntry) && same(e.onReturn, h.onReturn)) { sp = &e; break; }
  if (!sp) {
    if (gCapSpecs.size() >= kMaxCaptureSpecs) return false;
    try { gCapSpecs.push_back(CaptureSpec{h.onEntry, h.onReturn, h.capture}); } catch (...) { return false; }
    sp = &gCapSpecs.back();
  }
  size_t d = slot - gCount;
  gCapBucket[d].configure(h.capture->perSec, h.capture->burst, monoNs());
  if (gCapCount[d].autoOff.load(std::memory_order_acquire)) {  // re-armada: primero el contador, luego el flag (un hilo con cuenta vieja no la vuelve a apagar)
    gCapCount[d].omitted.store(0, std::memory_order_relaxed);
    gCapCount[d].autoOff.store(false, std::memory_order_release);
  }
  gCapSpec[d].store(sp, std::memory_order_release);
  gAnyCapture.store(true, std::memory_order_release);
  return true;
}

// Ranura de una linea: la existente si (clase, metodo, firma) ya esta (fija o dinamica: idempotente) o una nueva.
// Excepcion (fase 5): una linea capture con (clase, metodo, firma, nombre) ya instalada actualiza sus pasos y opciones.
// Con gDynMu tomado. Devuelve la ranura (o -1) y en `forced` el estado si no hay ranura (invalida, cupo, almacen).
// El cupo y la idempotencia se miran ANTES de internar: una linea que no se instala no gasta almacen.
static int slotForLine(const std::string& line, bool& added, AddState& forced) {
  HookSpec h{};
  HookTemp tmp;
  std::string err;
  added = false;
  if (!parseHookLineTemp(line, h, tmp, err)) {
    forced = AddState::Invalid;
    HLOG("gancho dinamico invalido: %s [%.200s]", err.c_str(), line.c_str());
    return -1;
  }
  const size_t slots = slotCount();
  if (int same = findSameHook(gTable, slots, gCount, gTestHooks, h); same >= 0) {
    if (static_cast<size_t>(same) >= gCount && h.capture && !gDefRejected[same - gCount]) {
      if (!internHook(h, err) || !publishCapture(static_cast<uint16_t>(same), h)) {
        forced = AddState::Unavailable;
        HLOG("captura %s: no se actualizo - %s", h.name, err.empty() ? "tope de 1024 especificaciones" : err.c_str());
        return -1;
      }
      return same;
    }
    if (static_cast<size_t>(same) < gCount || !gDefRejected[same - gCount]) return same;
    forced = AddState::Unavailable;  // sin HOOK_DEF: no se entrega su id
    return -1;
  }
  if (slots - gCount >= kMaxDynamic) {
    forced = AddState::Unavailable;
    HLOG("gancho dinamico %s: no disponible - tope de %zu ganchos dinamicos", h.name, kMaxDynamic);
    return -1;
  }
  if (!internHook(h, err)) {
    forced = AddState::Unavailable;
    HLOG("gancho dinamico %s: no disponible - %s", h.name, err.c_str());
    return -1;
  }
  auto slot = static_cast<uint16_t>(slots);
  if (h.capture && !publishCapture(slot, h)) {  // antes de ocupar la ranura: ningun armado sin especificacion
    forced = AddState::Unavailable;
    HLOG("captura %s: no disponible - tope de %zu especificaciones", h.name, kMaxCaptureSpecs);
    return -1;
  }
  gTable[slot] = h;
  gDynN.store(slots - gCount + 1, std::memory_order_release);
  if (!announceDynamic(slot)) {
    gDefRejected[slot - gCount] = true;
    forced = AddState::Unavailable;
    return -1;
  }
  added = true;
  return slot;
}

// Ocupa las ranuras de `lines` y publica el mapa de clases con las nuevas (copy-on-write). Con gDynMu tomado.
// `fresh` = clase -> ranuras nuevas (para resolver las ya cargadas).
static void addLines(const std::vector<std::string>& lines, std::vector<int>& slots, std::vector<AddState>& forced,
                     std::unordered_map<std::string_view, std::vector<uint16_t>>& fresh) {
  slots.assign(lines.size(), -1);
  forced.assign(lines.size(), AddState::Pending);
  for (size_t i = 0; i < lines.size(); i++) {
    bool added = false;
    slots[i] = slotForLine(lines[i], added, forced[i]);
    if (added) fresh[gTable[slots[i]].cls].push_back(static_cast<uint16_t>(slots[i]));
  }
  if (fresh.empty()) return;
  const DynByClass* old = gDynByClass.load(std::memory_order_acquire);
  auto* next = old ? new DynByClass(*old) : new DynByClass;
  for (const auto& e : fresh) {
    std::vector<uint16_t>& v = next->m[e.first];
    v.insert(v.end(), e.second.begin(), e.second.end());
  }
  gDynByClass.store(next, std::memory_order_release);  // el viejo no se libera (un ClassPrepare puede estar leyendolo)
}

int hooksDynamicState() { return gInitState.load(std::memory_order_acquire); }

void hooksAddDynamic(jvmtiEnv* ti, JNIEnv* jni, const std::vector<std::string>& lines, std::vector<HookAddResult>& out) {
  std::lock_guard<std::mutex> g(gDynMu);
  std::vector<int> slots;
  std::vector<AddState> forced;
  std::unordered_map<std::string_view, std::vector<uint16_t>> fresh;
  addLines(lines, slots, forced, fresh);
  // Las clases ya cargadas solo si hubo lineas nuevas (reenviar el mismo HOOKS_ADD en cada conexion no recorre). El
  // mapa ya esta publicado: una clase preparada durante el recorrido la arma ClassPrepare (arm deduplica).
  if (!fresh.empty()) {
    uint64_t t0 = monoNs();
    int hit = armLoadedClasses(ti, jni, fresh, false);
    HLOG("ganchos dinamicos: %zu nuevos, GetLoadedClasses (%d con ganchos) en %llu ms", fresh.size(), hit,
         static_cast<unsigned long long>((monoNs() - t0) / 1000000));
    if (!gPrepareOk)  // lo que no estaba cargado nunca llegaria por ClassPrepare
      for (const auto& e : fresh)
        for (uint16_t j : e.second)
          if (gStatus[j].load(std::memory_order_acquire) == kHookPending) setStatus(j, kHookUnavailable, "sin ClassPrepare");
  }
  out.clear();
  for (size_t i = 0; i < lines.size(); i++) {
    if (slots[i] < 0) {
      out.push_back({0xFFFF, static_cast<uint8_t>(forced[i])});
      continue;
    }
    auto slot = static_cast<uint16_t>(slots[i]);
    uint8_t st = gStatus[slot].load(std::memory_order_acquire);
    AddState a = st == kHookAvailable ? AddState::Installed : st == kHookPending ? AddState::Pending : AddState::Unavailable;
    out.push_back({hookWireId(slot, gCount), static_cast<uint8_t>(a)});
  }
}

void hooksInitDynamic(jvmtiEnv* ti, JNIEnv* jni, const std::vector<std::string>& lines) {
  if (lines.empty()) return;
  if (hooksDynamicState() != 2) { HLOG("cfg: %zu ganchos ignorados (sin ganchos dinamicos)", lines.size()); return; }
  std::lock_guard<std::mutex> g(gDynMu);
  std::vector<int> slots;
  std::vector<AddState> forced;
  std::unordered_map<std::string_view, std::vector<uint16_t>> fresh;
  addLines(lines, slots, forced, fresh);
  // Como hooksInit: las de arranque por nombre; las demas (androidx, la app) llegan por ClassPrepare. Sin
  // GetLoadedClasses: en VMInit no hay cargada ninguna clase fuera del boot classpath.
  int boot = 0;
  for (const auto& e : fresh) {
    const char* cls = gTable[e.second.front()].cls;
    if (!isBootClass(cls)) {
      if (!gPrepareOk) for (uint16_t j : e.second) setStatus(j, kHookUnavailable, "sin ClassPrepare");
      continue;
    }
    boot++;
    jclass k = jni->FindClass(cls);
    if (!k) {
      jni->ExceptionClear();
      for (uint16_t j : e.second) setStatus(j, kHookUnavailable, "la clase no existe en esta version");
      continue;
    }
    resolveClass(ti, jni, k, e.second);
    jni->DeleteLocalRef(k);
  }
  if (gAttached && gPrepareOk) armLoadedClasses(ti, jni, pendingNonBoot(fresh), false);  // attach: ya cargadas
  int bad = 0;
  for (size_t i = 0; i < lines.size(); i++) bad += slots[i] < 0;
  HLOG("cfg: %zu lineas, %zu clases nuevas (%d de arranque), %d rechazadas", lines.size(), fresh.size(), boot, bad);
}

void hooksOnClassPrepare(jvmtiEnv* ti, JNIEnv* jni, jclass k) {
  if (!gByClass) return;
  uint64_t t0 = gStats ? monoNs() : 0;
  drainDeferred(ti, jni);
  resolveIfHooked(ti, jni, k);
  if (gStats) {
    gPrepareN.fetch_add(1, std::memory_order_relaxed);
    gPrepareNs.fetch_add(monoNs() - t0, std::memory_order_relaxed);
  }
}

void hooksDeferClass(jvmtiEnv* ti, JNIEnv* jni, jclass k) {
  if (!gByClass) return;
  if (!hookedIds(ti, k)) return;
  auto g = static_cast<jclass>(jni->NewGlobalRef(k));
  if (!g) return;
  {
    std::lock_guard<std::mutex> lock(gDeferMu);
    gDeferred.push_back(g);
    gHasDeferred.store(true, std::memory_order_release);
  }
  HLOG("ganchos: ClassPrepare de una clase enganchada con el hilo ocupado: se arma en el siguiente callback");
}

// Un disparo de un armado (gancho comun o captura).
// true = ivnet sirvio una respuesta falsa (ForceEarlyReturn): no corren mas oyentes de este disparo.
static bool fireArmed(jvmtiEnv* ti, JNIEnv* jni, jthread th, const Armed* a, jlocation loc) {
  struct HitStat {  // stats=1: disparos y tiempo dentro del callback, por gancho
    uint16_t id;
    uint64_t t0;
    ~HitStat() {
      if (!t0) return;
      gHits[id].fetch_add(1, std::memory_order_relaxed);
      gHitNs[id].fetch_add(monoNs() - t0, std::memory_order_relaxed);
    }
  } stat{a->hook, gStats ? monoNs() : 0};
  if (!a->bpOn.load(std::memory_order_acquire)) return false;  // categoria apagada (breakpoint ajeno compartido o en vuelo)
  const HookSpec& h = gTable[a->hook];
  if (loc == 0 && a->entryBp && h.onFire) h.onFire();  // antes de cualquier retorno temprano
  if (a->capture) {  // sin estado entre la entrada y el retorno: cada disparo copia lo suyo
    // La especificacion vigente antes de cualquier JNI: con off o sin pasos en esta fase, el disparo no cuesta nada.
    const CaptureSpec* sp = gCapSpec[a->hook - gCount].load(std::memory_order_acquire);
    if (!sp || sp->opts->off || gCapCount[a->hook - gCount].autoOff.load(std::memory_order_relaxed)) return false;
    const ReturnSite* site = nullptr;
    for (const ReturnSite& s : a->sites)
      if (s.location == loc) { site = &s; break; }
    bool entry = loc == 0 && sp->onEntry.n > 0, ret = site && sp->onReturn.n > 0;
    if (!entry && !ret) return false;
    if (jni->ExceptionCheck()) {  // excepcion ajena: nada de JNI (ni la ficha); se cuenta como omitida
      gCapCount[a->hook - gCount].omitted.fetch_add(entry + ret, std::memory_order_relaxed);
      return false;
    }
    if (jni->IsSameObject(a->cls, nullptr)) return false;  // clase descargada: el jmethodID ya no es este metodo
    ClearOwnException clear{jni, true};
    LocalFrame lf(jni, 32);
    if (!lf.ok) { countDropped(Channel::Hooks, DropWhy::NoFrame); return false; }
    if (entry) {
      Ctx c{ti, jni, th, a, true, currentMaxStr(), currentMaxBytes()};
      captureFire(c, sp, true, nullptr);
    }
    if (ret) {
      Ctx c{ti, jni, th, a, true, currentMaxStr(), currentMaxBytes()};
      captureFire(c, sp, false, site);
    }
    return false;
  }
  ClearOwnException clear{jni, !jni->ExceptionCheck()};  // nunca tocar una excepcion que no sea nuestra
  LocalFrame lf(jni, 32);
  if (!lf.ok) {
    countDropped(Channel::Hooks, DropWhy::NoFrame);
    if (a->iv == kIvWrite && ivnetActive()) ivnetOnWriteLost(0);   // HOOK de escritura perdido: conexion insegura
    return false;
  }
  if (a->iv == kIvAlpn) {   // ALPN (solo con `allow intervene`): no emite HOOK
    jobject self = nullptr;
    if (loc == 0 && clear.own && gLocals && ivnetActive() && ti->GetLocalInstance(th, 0, &self) == JVMTI_ERROR_NONE && self)
      ivnetOnAlpnEntry(ti, jni, th, self, a->alpn);
    return false;
  }
  if (loc == 0 && a->entryBp) {
    if (a->cap && !a->rate.take(monoNs())) {  // gancho caliente: el exceso se cuenta y no se procesa
      countDropped(Channel::Hooks, DropWhy::HotCap);
      if (a->iv == kIvWrite && ivnetActive()) ivnetOnWriteLost(0);
      if (a->track) {
        // Su retorno no tiene que emparejarse con el Saved viejo de una llamada que lanzo (misma profundidad): se sacan los
        // frames que ya no existen (emitiendo sus "threw") para que popMatch no encuentre nada.
        Ctx c{ti, jni, th, a, clear.own, currentMaxStr(), currentMaxBytes()};
        jint depth = 0;
        if (ti->GetFrameCount(th, &depth) == JVMTI_ERROR_NONE) {
          if (a->zeroIsTarget && tSaved.topIs(depth, a))  // location 0 cabeza de un bucle: no se sabe si es otra vuelta
            tSaved.markTopAmbiguous([&](Saved& e) { releaseSaved(jni, e); });
          else
            tSaved.popFrom(depth, [&](Saved& e) { releaseDropped(c, e, depth); });
        }
      }
    } else {
      Ctx c{ti, jni, th, a, clear.own, currentMaxStr(), currentMaxBytes()};
      onEntry(c, h);
      if (c.forced) return true;
    }
  }
  for (const ReturnSite& s : a->sites) {
    if (s.location != loc) continue;
    if (h.onRetFire) { try { h.onRetFire(); } catch (...) { countDropped(Channel::Hooks, DropWhy::CppException); } }
    Ctx c{ti, jni, th, a, clear.own, currentMaxStr(), currentMaxBytes()};
    onReturn(c, h, s);
    break;
  }
  return false;
}

bool hooksOnBreakpoint(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation loc, bool capturesOnly) {
  if (!gTable) return false;
  if (gByClass) drainDeferred(ti, jni);
  if (!gAnyCapture.load(std::memory_order_acquire)) {
    if (capturesOnly) return false;
    if (const Armed* a = findArmed(m)) return fireArmed(ti, jni, th, a, loc);
    return false;
  }
  // Con capturas, un metodo puede tener ademas de su gancho comun (el armado mas nuevo gana, como siempre) una o varias
  // capturas: cada una dispara por su cuenta, despues del comun.
  constexpr int kMaxHits = 16;
  const Armed* hits[kMaxHits];
  int nh = 0;
  bool common = false;
  for (int i = std::min(gArmedN.load(std::memory_order_acquire), kMaxArmed) - 1; i >= 0; i--) {
    const Armed* a = gArmed[i].load(std::memory_order_acquire);
    if (!a || a->m != m || (capturesOnly && !a->capture)) continue;
    bool dup = a->capture ? false : common;
    for (int j = 0; j < nh && !dup; j++) dup = a->capture && hits[j]->hook == a->hook;
    if (dup) continue;
    if (nh == kMaxHits) {  // mas armados que lugares en el mismo metodo: no dispara, pero se cuenta
      countDropped(Channel::Hooks, DropWhy::Other);
      if (a->capture) gCapCount[a->hook - gCount].omitted.fetch_add(1, std::memory_order_relaxed);
      continue;
    }
    if (!a->capture) {
      common = true;
      std::copy_backward(hits, hits + nh, hits + nh + 1);  // el comun primero
      hits[0] = a;
    } else {
      hits[nh] = a;
    }
    nh++;
  }
  for (int j = 0; j < nh; j++)
    if (fireArmed(ti, jni, th, hits[j], loc)) return true;   // respuesta falsa servida: el metodo ya volvio
  return false;
}

bool hooksOnStateBreakpoint(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation loc) {
  if (!gTable) return false;
  const Armed* a = findArmed(m);
  if (!a || !a->state) return false;
  fireArmed(ti, jni, th, a, loc);  // la categoria state solo admite pasos de entrada: nunca devuelve antes
  return true;
}

uint64_t hookNowNanos() { return monoNs(); }

void hooksSetIntervene(bool on) { gIntervene = on; }

void hooksSetStats(bool on) { gStats = on; }

void hooksNoteDrop(uint16_t id) {
  if (gHookDrops && id < gCount) gHookDrops[id].fetch_add(1, std::memory_order_relaxed);
}

void hooksNoteHit(uint16_t id, uint64_t ns) {
  if (!gStats || !gHits || id >= gCount) return;
  gHits[id].fetch_add(1, std::memory_order_relaxed);
  gHitNs[id].fetch_add(ns, std::memory_order_relaxed);
}

bool hooksUnavailable(uint16_t id) {
  return gStatus && id < gCount && gStatus[id].load(std::memory_order_acquire) == kHookUnavailable;
}

// Hilo emisor, a lo sumo una vez por segundo y solo si algo cambio: descartes por motivo y por gancho, la ultima
// presion de red y (stats=1) disparos y tiempo por gancho. Nunca desde un callback.
void hooksLogStats() {
  static uint64_t lastNs, lastSig, lastNetSeq;
  uint64_t now = monoNs();
  if (now - lastNs < 1000000000ull) return;
  lastNs = now;
  uint64_t netSeq = gNetPressure.seq.load(std::memory_order_acquire);
  if (netSeq != lastNetSeq) {
    lastNetSeq = netSeq;
    const char* nm = gNetPressure.name.load(std::memory_order_relaxed);
    HLOG("red: %s %s trama=%zu ring usado=%zu/%zu fuera del ring=%zu emisor sin vuelta=%llu ms pendiente=%zu "
         "(recortados=%llu descartados=%llu)",
         nm ? nm : "?", gNetPressure.ok.load() ? "recortado" : "descartado", gNetPressure.frame.load(),
         gNetPressure.used.load(), kHookRingBytes, gNetPressure.indirect.load(),
         static_cast<unsigned long long>(gNetPressure.lagMs.load()), gNetPressure.pend.load(), static_cast<unsigned long long>(gNetShrunk.load()),
         static_cast<unsigned long long>(gNetDropped.load()));
  }
  const bool per = gHits && gHitNs && gHookDrops;  // con hooks=0 no hay contadores por gancho
  // Firma barata de "algo cambio": suma de todos los contadores.
  uint64_t sig = gPrepareN.load() + ringFullDropped(Channel::Hooks) + ringFullDropped(Channel::Trace) + indirectFrames();
  for (int w = 0; w < static_cast<int>(DropWhy::Count); w++) sig += droppedFor(static_cast<DropWhy>(w));
  const size_t slots = slotCount();
  for (size_t i = 0; per && i < slots; i++) sig += gHits[i].load() + gHookDrops[i].load();
  if (sig == lastSig) return;
  lastSig = sig;
  char buf[1024];
  size_t at = 0;
  auto add = [&](const char* fmt, auto... args) {
    if (at >= sizeof buf) return;
    int k = std::snprintf(buf + at, sizeof buf - at, fmt, args...);
    if (k > 0) at += static_cast<size_t>(k);
  };
  add("descartes: ring-lleno ganchos=%llu traza=%llu (fuera del ring: %llu tramas, %llu no cabian en el ring)",
      static_cast<unsigned long long>(ringFullDropped(Channel::Hooks)),
      static_cast<unsigned long long>(ringFullDropped(Channel::Trace)), static_cast<unsigned long long>(indirectFrames()),
      static_cast<unsigned long long>(indirectRescued()));
  for (int w = 0; w < static_cast<int>(DropWhy::Count); w++)
    if (uint64_t n = droppedFor(static_cast<DropWhy>(w)))
      add(" %s=%llu", dropWhyName(static_cast<DropWhy>(w)), static_cast<unsigned long long>(n));
  for (size_t i = 0; per && i < slots; i++)
    if (uint64_t n = gHookDrops[i].load()) add(" [%zu %s]=%llu", i, gTable[i].name, static_cast<unsigned long long>(n));
  HLOG("%s", buf);
  if (!gStats || !per) return;
  // Los 10 ganchos con mas disparos.
  at = 0;
  uint64_t total = 0, totalNs = 0;
  std::vector<size_t> ids;
  for (size_t i = 0; i < slots; i++) {
    total += gHits[i].load();
    totalNs += gHitNs[i].load();
    if (gHits[i].load()) ids.push_back(i);
  }
  std::sort(ids.begin(), ids.end(), [](size_t x, size_t y) { return gHits[x].load() > gHits[y].load(); });
  add("stats: disparos=%llu cb=%llu ms prepare=%llu (%llu ms) local=%llu (%llu ms) framecount=%llu (%llu ms) emit=%llu (%llu ms)",
      static_cast<unsigned long long>(total), static_cast<unsigned long long>(totalNs / 1000000),
      static_cast<unsigned long long>(gPrepareN.load()), static_cast<unsigned long long>(gPrepareNs.load() / 1000000),
      static_cast<unsigned long long>(gCostN[kCostLocal].load()), static_cast<unsigned long long>(gCostNs[kCostLocal].load() / 1000000),
      static_cast<unsigned long long>(gCostN[kCostFrameCount].load()),
      static_cast<unsigned long long>(gCostNs[kCostFrameCount].load() / 1000000),
      static_cast<unsigned long long>(gCostN[kCostEmit].load()), static_cast<unsigned long long>(gCostNs[kCostEmit].load() / 1000000));
  if (uint64_t n = gCostN[kCostCapture].load()) {  // otra linea: la de arriba se llena con los 10 ganchos
    auto us = [](int k) { return static_cast<unsigned long long>(gCostNs[k].load() / 1000); };
    HLOG("stats captura: disparos=%llu (%llu us) local=%llu (%llu us) copia=%llu (%llu us) emit=%llu (%llu us)",
         static_cast<unsigned long long>(n), us(kCostCapture), static_cast<unsigned long long>(gCostN[kCostLocal].load()),
         us(kCostLocal), static_cast<unsigned long long>(gCostN[kCostCopy].load()), us(kCostCopy),
         static_cast<unsigned long long>(gCostN[kCostCapEmit].load()), us(kCostCapEmit));
  }
  for (size_t k = 0; k < ids.size() && k < 10; k++) {
    size_t i = ids[k];
    const char* cls = gTable[i].cls ? std::strrchr(gTable[i].cls, '/') : nullptr;
    add(" | %zu %s %s.%s n=%llu %llu us", i, gTable[i].name, cls ? cls + 1 : "", gTable[i].method ? gTable[i].method : "",
        static_cast<unsigned long long>(gHits[i].load()), static_cast<unsigned long long>(gHitNs[i].load() / 1000));
  }
  HLOG("%s", buf);
}

void hooksMarkUnavailable(uint16_t id, const char* why) {
  if (gStatus && id < gCount) setStatus(id, kHookUnavailable, why, true);
}

void hooksMarkDisabled(uint16_t id, const char* why) {
  if (gStatus && id < gCount) setStatus(id, kHookUnavailable, why, true, true);
}

std::vector<uint8_t>& hookFrameBuf() { return hookFrame(); }
void hookFrameDone() { releaseHookFrameIfBig(); }
bool hookFrameBusy() { return tFrameBusy; }
HookFrameBusy::HookFrameBusy() : prev(tFrameBusy) { tFrameBusy = true; }
HookFrameBusy::~HookFrameBusy() { tFrameBusy = prev; }

void hooksForgetFrame(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID) {
  jint depth = 0;
  if (ti->GetFrameCount(th, &depth) != JVMTI_ERROR_NONE) return;
  // El marco actual (y lo de mas arriba, ya inexistente) no pasara por su return*: su retorno no sale (descarte contado).
  tSaved.popFrom(depth, [&](Saved& e) {
    releaseSaved(jni, e);
    countDropped(Channel::Hooks, DropWhy::Other);
  });
}

void hooksOnThreadEnd(JNIEnv* jni) {
  tSaved.clear([&](Saved& e) { releaseSaved(jni, e); });
  copyThreadEnd();
}

// --- Categorias activables (fase 6) ---

namespace {
struct Toggle {
  const char* name;
  std::atomic<bool> on;
};
Toggle gToggles[] = {{"async", {false}}, {"state", {false}}};  // las demas categorias no se apagan

Toggle* toggleFor(const char* category) {
  for (Toggle& t : gToggles)
    if (category && std::strcmp(t.name, category) == 0) return &t;
  return nullptr;
}

// Lugares con breakpoint de un armado: la entrada (location 0) y los return* (como arm()).
std::vector<jlocation> bpLocations(const Armed& a) {
  std::vector<jlocation> v;
  if (a.entryBp) v.push_back(0);
  for (const ReturnSite& s : a.sites)
    if (!(s.location == 0 && a.entryBp)) v.push_back(s.location);
  return v;
}

}  // namespace

bool hooksCategoryEnabled(const char* category) {
  const Toggle* t = toggleFor(category);
  return !t || t->on.load(std::memory_order_acquire);
}

void hooksSetCategoryEnabled(jvmtiEnv* ti, const char* category, bool on) {
  Toggle* t = toggleFor(category);
  if (!t) return;
  std::lock_guard<std::mutex> g(gArmMu);  // contra arm(): o ve la categoria nueva o su Armed ya esta en gArmed
  t->on.store(on, std::memory_order_release);
  if (!gTable) return;
  int set = 0, cleared = 0, failed = 0;
  for (int i = 0; i < std::min(gArmedN.load(std::memory_order_acquire), kMaxArmed); i++) {
    Armed* a = gArmed[i].load(std::memory_order_acquire);
    if (!a || std::strcmp(gTable[a->hook].category, t->name) != 0) continue;
    switch (bpActionFor(true, a->bpOn.load(std::memory_order_acquire), on)) {
      case BpAction::None: break;
      case BpAction::Set: {
        a->bpOn.store(true, std::memory_order_release);  // antes del primero, como arm()
        std::vector<jlocation> done;
        bool ok = true;
        for (jlocation loc : bpLocations(*a)) {
          // Por bpmux: cada dueño pone/quita SU oyente; el breakpoint real solo se va con el ultimo.
          if (bpmux().add(a->m, loc, BpListener{BpKind::Hook, a->hook})) done.push_back(loc);
          else { ok = false; break; }
        }
        if (ok) { set++; break; }
        // Fallo parcial: nada a medias; el armado sigue publicado y apagado (se reintenta al volver a encender).
        a->bpOn.store(false, std::memory_order_release);
        for (jlocation loc : done) bpmux().remove(a->m, loc, BpListener{BpKind::Hook, a->hook});
        failed++;
        HLOG("gancho %u: SetBreakpoint fallo al encender la categoria %s", hookWireId(a->hook, gCount), t->name);
        break;
      }
      case BpAction::Clear:
        a->bpOn.store(false, std::memory_order_release);  // un disparo en vuelo ya no emite
        for (jlocation loc : bpLocations(*a)) bpmux().remove(a->m, loc, BpListener{BpKind::Hook, a->hook});
        cleared++;
        break;
    }
  }
  HLOG("categoria %s %s: %d metodos con breakpoints, %d sin, %d fallidos", t->name, on ? "encendida" : "apagada", set,
       cleared, failed);
}

}  // namespace insp
