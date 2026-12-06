#pragma once
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <initializer_list>
#include <string>
#include <vector>

namespace insp {

// ===== Guia para tablas de ganchos =====
// - Una entrada = (clase en formato interno, metodo, descriptor JNI, categoria, nombre, onEntry, onReturn). hookId =
//   indice en hookTable() (secciones en este orden: kHooks, eventhooks.inc, screenhooks.inc, kIvHooks; lo nuevo va al FINAL para
//   no mover los hookId existentes). (clase, metodo, firma) no se repite en toda la tabla: validateHook(table, i) lo rechaza y
//   hooktable_test lo exige sobre la tabla completa.
// - Pasos en onEntry: ARG, ARG_BYTES, FIELD, THIS_ID, THIS (se leen en vivo en la location 0).
// - THIS() (this como valor OBJECT con su clase real) va SOLO en onEntry: validateHook lo rechaza en onReturn, asi que
//   arm (saveEntry), saveStep y writeReturnStep no lo conocen. Lo mismo la gramatica de texto (hookspec.h): this,
//   argN y sus campos solo en la entrada; en el retorno solo ret e id.
// - Pasos en onReturn: RET y RET_BYTES_FROM_ENTRY, y tambien ARG, ARG_BYTES, FIELD, THIS_ID. En el retorno solo se lee
//   EN VIVO el registro del return* (RET y el largo de RET_BYTES_FROM_ENTRY): los registros de argumentos pueden estar
//   reutilizados. Todo lo demas se CAPTURA EN LA ENTRADA: primitivos por valor; objetos/arreglos como referencia que se
//   lee en el retorno (contenido del arreglo o valor del campo DESPUES de la llamada). Por eso un onReturn con esos
//   pasos pone breakpoint de entrada aunque onEntry este vacio.
// - Un StepOp NUEVO que se pueda usar en el retorno tiene que agregarse en hooks.cpp al calculo de saveEntry (arm), a
//   saveStep (captura en la entrada) y a writeReturnStep (escritura en el retorno); y a validateHook.
// - exc= (events.cpp): con exc=2 el evento ExceptionCatch fuerza a ART a entregar las excepciones por el camino lento;
//   cuando un frame no se puede deoptimizar (metodo nativo) el exception.catch correspondiente PUEDE FALTAR. Por defecto
//   exc=1 (solo throw): ver docs/notes/2026-12-01-eventos-excepciones.md.
// - Categoria "prueba" (kTestCategory): ganchos de los e2e; solo se arman en la fixture (testHooksFor).
// - Estado por hilo: a lo sumo 16 llamadas enganchadas anidadas con estado guardado (kMaxSaved en hooks.cpp); la mas
//   vieja se desaloja (descarte contado) y su retorno sale sin lo capturado (UNREADABLE).
// - Frame ambiguo (location 0 cabeza de un bucle con una entrada previa a la misma profundidad): no se emite esa
//   entrada (descarte contado) y su retorno sale con UNREADABLE en lo capturado; nunca datos de otra llamada.
// - byte[] -> BYTES (tope LIMITS y presupuesto por trama, hookValueCap). Toda operacion de arreglo se hace solo sobre
//   instancias reales de [B (si no, UNREADABLE).
// - Categoria "capture" (fase 5; gramatica en hookspec.h): solo pasos COPY. this/argN/args en onEntry y ret en onReturn,
//   profundidad 1..8 (1 = solo el objeto). Sin estado entre entrada y retorno: arm pone breakpoint de entrada y en todos
//   los return* y el callback (captureFire, hooks.cpp) usa la especificacion VIGENTE: repetir una linea con el mismo
//   (clase, metodo, firma, nombre) publica pasos y opciones nuevos por puntero atomico (tope 1024 distintas) y conserva
//   el hookId. Firma "*": todas las sobrecargas del nombre (salvo nativas/abstractas) con el mismo hookId; el HOOK lleva
//   la firma de la que corrio. Por disparo: presupuesto de bytes del gancho (32 KiB/s, 1 MiB de rafaga; constantes) ->
//   ficha de la cubeta (porSeg/rafaga, por defecto 1000/1000: solo freno) -> lugar (32 KiB de reserva en el ring o
//   <= 2 MiB fuera del ring) -> copias acotadas (nodos, campos, elems, bytes por copia; `ms` por disparo; objcopy.h) ->
//   HOOK [INT omitidas, INT recortadas, STRING firma, BYTES copia...] (pasos "this", "argN", "ret"). Sin presupuesto,
//   sin ficha, sin lugar, excepcion ajena pendiente o trama descartada -> omitidas++; copia con banderas ->
//   recortadas++. Cada segundo el emisor manda un HOOK de resumen [omitidas, recortadas] si cambiaron sin captura.
//   Una captura convive con el gancho comun del mismo metodo (los dos disparan).

// Pasos de extraccion de un gancho. Solo lectura con JNI/JVMTI: nunca se ejecuta codigo Java de la app.
// Indices de argumento: 0-based sobre los parametros de la firma (sin this); -1 = this (solo en FIELD).
enum class StepOp : uint8_t {
  End = 0,
  Arg,                // ARG(i): valor del parametro i (byte[] -> BYTES)
  ArgBytes,           // ARG_BYTES(iArr, iOff, iLen): BYTES arr[off..off+len)
  Ret,                // RET(): valor de retorno (solo en onReturn; byte[] -> BYTES)
  RetBytesFromEntry,  // RET_BYTES_FROM_ENTRY(iArr, iOff): en la entrada se guardan arr y off; en el retorno se emite
                      // BYTES arr[off..off+ret) con el int devuelto como largo (solo en onReturn, metodo que devuelve int)
  Field,              // FIELD(argIdx, "campo", "sig"): campo de instancia del argumento (o de this con -1); "a.b.c" encadena campos (por JVMTI)
  ThisId,             // THIS_ID(): objId del HOOK = hash de identidad de this (no agrega valor)
  // --- Eventos ligeros (Task 5). Lo capturado en la entrada se declara con ARG/ARG_BYTES/FIELD en onReturn. ---
  ConstInt,           // CONST_INT(n): valor int constante (p. ej. la prioridad de Log.i)
  EntryArgText,       // ENTRY_ARG_TEXT(i): solo onReturn, capturado en la entrada: un Object[] como texto "[a, b]" (String/boxed/clase)
  ElapsedUs,          // ELAPSED_US(): tiempo entrada -> retorno, emitido como DOUBLE en milisegundos (con decimales)
  IntentExtras,       // INTENT_EXTRAS(i): SOLO onEntry. Extras del Intent i como texto "k=v, k=v" (mExtras.mMap.mArray, solo campos)
  BufferBytes,        // BUFFER_BYTES(i): SOLO onEntry. Bytes restantes (limit - position) de un ByteBuffer o de un ByteBuffer[] (LONG)
  Outcome,            // OUTCOME(): "ok" al retornar; "threw" si el frame salio por excepcion (se emite al descubrirlo, con
                      // ELAPSED_US ilegible: la duracion real se ignora). OUTCOME_THREW_ONLY(): solo emite si salio por excepcion
  ConstNull,          // CONST_NULL(): valor null fijo (mantiene la forma de los valores entre ganchos hermanos)
  IdField,            // ID_FIELD("campo", "sig"): objId = hash de identidad de this.campo (campo declarado en la clase
                      // del metodo; si falta o es null, el de this). No agrega valor.
  BufFromEntry,       // BUF_FROM_ENTRY(i): ByteBuffer i; en la entrada se guarda el buffer y su position; en el retorno
                      // se emite BYTES [position de la entrada, position actual) (solo en onReturn). Heap: hb/offset por
                      // campos; directo sin hb: GetDirectBufferAddress.
  Packet,             // PACKET(i): DatagramPacket i -> BYTES buf[offset..offset+length] (campos). En onReturn usa el
                      // paquete guardado en la entrada (el largo ya es el recibido).
  This,               // THIS(): SOLO onEntry. this como valor (OBJECT con la clase real del objeto, como ARG de un objeto)
  Copy,               // COPY(origen, prof, arg): SOLO categoria "capture". Copia profunda (prof 1..8) de this/argN/args en
                      // onEntry o de ret en onReturn; no guarda estado entre la entrada y el retorno. a = CopyFrom, b = prof, c = N de argN
};

// Origen de un paso Copy: This y Args/Arg solo en onEntry, Ret solo en onReturn.
enum class CopyFrom : int8_t { This = 0, Arg = 1, Args = 2, Ret = 3 };

struct Step {
  StepOp op = StepOp::End;
  int8_t a = 0, b = 0, c = 0;
  const char* field = nullptr;
  const char* fieldSig = nullptr;
  int32_t n = 0;  // CONST_INT
};

constexpr Step ARG(int i) { return Step{StepOp::Arg, static_cast<int8_t>(i), 0, 0, nullptr, nullptr}; }
constexpr Step ARG_BYTES(int iArr, int iOff, int iLen) {
  return Step{StepOp::ArgBytes, static_cast<int8_t>(iArr), static_cast<int8_t>(iOff), static_cast<int8_t>(iLen), nullptr, nullptr};
}
constexpr Step RET() { return Step{StepOp::Ret, 0, 0, 0, nullptr, nullptr}; }
constexpr Step RET_BYTES_FROM_ENTRY(int iArr = 0, int iOff = 1) {
  return Step{StepOp::RetBytesFromEntry, static_cast<int8_t>(iArr), static_cast<int8_t>(iOff), 0, nullptr, nullptr};
}
constexpr Step FIELD(int argIdx, const char* name, const char* sig) {
  return Step{StepOp::Field, static_cast<int8_t>(argIdx), 0, 0, name, sig};
}
constexpr Step THIS() { return Step{StepOp::This, 0, 0, 0, nullptr, nullptr}; }
constexpr Step COPY(CopyFrom from, int depth, int arg = 0) {
  return Step{StepOp::Copy, static_cast<int8_t>(from), static_cast<int8_t>(depth), static_cast<int8_t>(arg), nullptr, nullptr};
}
constexpr Step THIS_ID() { return Step{StepOp::ThisId, 0, 0, 0, nullptr, nullptr}; }
constexpr Step ID_FIELD(const char* name, const char* sig) { return Step{StepOp::IdField, -1, 0, 0, name, sig}; }
constexpr Step BUF_FROM_ENTRY(int i) { return Step{StepOp::BufFromEntry, static_cast<int8_t>(i), 0, 0, nullptr, nullptr}; }
constexpr Step PACKET(int i) { return Step{StepOp::Packet, static_cast<int8_t>(i), 0, 0, nullptr, nullptr}; }

constexpr Step CONST_INT(int n) { return Step{StepOp::ConstInt, 0, 0, 0, nullptr, nullptr, n}; }
constexpr Step ENTRY_ARG_TEXT(int i) { return Step{StepOp::EntryArgText, static_cast<int8_t>(i), 0, 0, nullptr, nullptr}; }
constexpr Step ELAPSED_US() { return Step{StepOp::ElapsedUs, 0, 0, 0, nullptr, nullptr}; }
constexpr Step BUFFER_BYTES(int i) { return Step{StepOp::BufferBytes, static_cast<int8_t>(i), 0, 0, nullptr, nullptr}; }
constexpr Step OUTCOME() { return Step{StepOp::Outcome, 0, 0, 0, nullptr, nullptr}; }
constexpr Step OUTCOME_THREW_ONLY() { return Step{StepOp::Outcome, 1, 0, 0, nullptr, nullptr}; }
constexpr Step CONST_NULL() { return Step{StepOp::ConstNull, 0, 0, 0, nullptr, nullptr}; }
constexpr Step INTENT_EXTRAS(int i) { return Step{StepOp::IntentExtras, static_cast<int8_t>(i), 0, 0, nullptr, nullptr}; }

constexpr int kMaxSteps = 8;

// Lista corta de pasos (a lo sumo kMaxSteps; validateHook rechaza listas mas largas).
struct Extract {
  Step steps[kMaxSteps] = {};
  uint8_t n = 0;
  bool overflow = false;
  constexpr Extract() = default;
  constexpr Extract(std::initializer_list<Step> l) {
    for (const Step& s : l) {
      if (n < kMaxSteps) steps[n++] = s;
      else overflow = true;
    }
  }
  constexpr bool has(StepOp op) const {
    for (uint8_t i = 0; i < n; i++) if (steps[i].op == op) return true;
    return false;
  }
};

// Banderas de una entrada de la tabla.
enum : uint8_t {
  kHookConn = 1,     // red: en el primer disparo por objId se emite ademas un HOOK "net.conn" (host, port, tls)
  kHookTls = 2,      // red: el valor `tls` de su net.conn es true (bytes en claro de la capa TLS)
  kHookOuter = 4,    // red: capa TLS de un socket; un gancho kHookInner llamado debajo de este no emite
  kHookInner = 8,    // red: SSLEngine y TCP; se calla si un metodo kHookOuter esta en la pila (ConscryptEngineSocket
                     // ya emitio esos bytes en claro como tls.*): ni duplicado ni el cifrado de debajo
  kHookVirtual = 16, // sin metodo: solo nombre/categoria (su HOOK_DEF sale al iniciar); lo emite el motor (net.conn) o
                     // events.cpp (exception.throw/catch). No depende de la capacidad de breakpoints.
};

// Opciones de una linea de categoria "capture" (8.a columna; maximos en validateHook). Valores por defecto = los de la spec.
struct CaptureOpts {
  uint16_t nodes = 128, fields = 64, elems = 32;
  uint32_t bytes = 16384;
  uint16_t ms = 2, perSec = 1000, burst = 1000;  // porSeg/rafaga: solo freno de un metodo caliente; el limite real es ByteBudget (ratelimit.h)
  bool off = false;
  bool noStack = false;  // nostack: sin la copia "stack" (16 marcos de llamadores)
  bool operator==(const CaptureOpts& o) const {
    return nodes == o.nodes && fields == o.fields && elems == o.elems && bytes == o.bytes && ms == o.ms &&
           perSec == o.perSec && burst == o.burst && off == o.off && noStack == o.noStack;
  }
};
// Categoria de las capturas y firma "todas las sobrecargas" (solo en esa categoria).
constexpr const char* kCaptureCategory = "capture";
// Contenedores estandar (estado en vivo): solo pasos de entrada; el HOOK sale como cambio (fase 1) con el escritor (el primer llamador de otra clase)
// y por el agrupador de estado. Categoria activable, apagada por defecto (STATE_FRAMEWORKS).
constexpr const char* kStateCategory = "state";
// Vigilancia del valor que DEVUELVE un metodo (watch Clase.metodo@return): admite el paso de retorno `ret` y sale como un
// cambio de estado (fase 1, objId = etiqueta de this o 0, escritor = primer marco de otra clase, agrupado). Siempre
// encendida (no esta en gToggles). Su HOOK_DEF viaja al Inspector como "state": current/history/search lo tratan igual.
constexpr const char* kStateretCategory = "stateret";
// En el cable el HOOK_DEF de un stateret se anuncia como "state": el Inspector lo trata igual que cualquier vigilancia.
inline const char* stateWireCategory(const char* cat) {
  return cat && std::strcmp(cat, kStateretCategory) == 0 ? kStateCategory : cat;
}
constexpr const char* kAnySig = "*";

// Una entrada de la tabla. cls en formato interno JNI ("java/net/Socket"); sig = descriptor JNI del metodo.
// peerArg: indice del argumento con el destino (DatagramPacket o SocketAddress) para net.conn; -1 = ninguno.
struct HookSpec {
  const char* cls;
  const char* method;
  const char* sig;
  const char* category;
  const char* name;
  Extract onEntry;
  Extract onReturn;
  uint8_t flags = 0;
  int8_t peerArg = -1;
  void (*onFire)() = nullptr;  // al disparar la entrada (hilo de la app): solo un store atomico, nada mas
  const CaptureOpts* capture = nullptr;  // solo categoria "capture" (nunca nullptr ahi); vive para siempre (hookspec.cpp)
  void (*onRetFire)() = nullptr;  // al llegar a un retorno (hilo de la app, dentro del callback): trabajo corto, sin JNI
};

// Marca "hay que reescanear librerias nativas" (la lee el hilo inspector-scan de agent.cpp). Solo un store atomico.
extern std::atomic<bool> gNativeDirty;
inline void markNativeDirty() { gNativeDirty.store(true, std::memory_order_relaxed); }
// Al volver loadLibrary0/load0 (la lib ya cargada, antes de que la app la use): lo que el agente registro (los native-hook
// pre-armados, Ronda 5). nullptr = nada. Se fija en VMInit.
extern std::atomic<void (*)()> gOnLibLoaded;
void libLoadedReturn();

// Nombre del gancho virtual de conexiones (categoria "net").
constexpr const char* kNetConnName = "net.conn";
// Gancho virtual de los trozos de una respuesta falsa servida (fase 7; categoria "net": lectura entrante).
constexpr const char* kNetIvReadName = "net.iv.read";
// TLS nativo (BoringSSL, sslhook.cpp): virtuales; el claro de SSL_write / SSL_read, objId = SSL*. Los emite nettls.cpp.
constexpr const char* kNetTlsNativeWriteName = "tls.native.write";
constexpr const char* kNetTlsNativeReadName = "tls.native.read";
// Categoria de los ganchos de intervencion (ALPN): solo se arman con `allow intervene` (hooksSetIntervene).
constexpr const char* kIvCategory = "iv";

// "Degradar en vez de descartar": f es una trama HOOK completa (u32 largo | tipo | ...) cuyo ULTIMO valor es un BYTES
// (tag 13) que empieza en bytesAt. Si la trama no cabe en maxFrame, recorta los datos de ese BYTES para que quepa,
// marca truncated=1, conserva totalLen y corrige n y el largo de la trama. No baja de `floor` bytes de datos. true si
// recorto; false si no hacia falta, no alcanza o la trama no tiene esa forma.
bool shrinkLastBytes(std::vector<uint8_t>& f, size_t bytesAt, size_t maxFrame, size_t floor);

// Direccion IP como texto, igual que InetAddress.getHostAddress: IPv4 desde el int de InetAddressHolder.address
// (big endian: 0x7f000001 -> "127.0.0.1"); IPv6 desde los 16 bytes (forma completa "0:0:0:0:0:0:0:1").
std::string formatIPv4(int32_t addr);
std::string formatIPv6(const uint8_t* b16);

// Conjunto de objIds ya anunciados con net.conn (sin bloqueo; un falso "nuevo" solo duplica un net.conn). Al llegar
// a kConnSeenMax se vacia: en una app de larga vida se re-anuncian las conexiones vivas, nunca se pierden.
class ConnSeenSet {
 public:
  static constexpr size_t kSlots = 8192;
  static constexpr size_t kConnSeenMax = 6144;
  // true si objId (!= 0) no estaba y quedo marcado.
  bool insert(uint64_t objId);
  bool contains(uint64_t objId) const;
  void clear();
  size_t size() const { return n_.load(std::memory_order_relaxed); }

 private:
  std::atomic<uint64_t> slots_[kSlots] = {};
  std::atomic<size_t> n_{0};
};

// La tabla de ganchos (una sola, en hooktable.cpp). hookId = indice en la tabla.
const HookSpec* hookTable(size_t* count);

// Gancho de texto en claro (kHookTls) de la Conscrypt de PLATAFORMA (com/android/org/conscrypt): usa el libssl del
// sistema/apex, el mismo que engancha nativetls. Los de GMS y los empaquetados en la app traen BoringSSL estatico: no.
bool platformConscryptTls(const HookSpec& h);

// Descriptores de cada parametro de una firma ("(I[BLjava/lang/String;)V" -> {"I", "[B", "Ljava/lang/String;"}) y
// del retorno. false si la firma esta mal formada.
bool splitSignature(const char* sig, std::vector<std::string>& params, std::string& ret);

// Presupuesto por trama HOOK (tiene que caber en el ring de ganchos de ringBytes): los nVar valores de tamano variable
// (STRING, BYTES) de un evento se reparten ringBytes - kHookHeadroom en partes iguales; cada uno queda acotado ademas
// por su LIMITS (limit). Asi un HOOK con dos BYTES llenos (p. ej. entrada y salida de Cipher.doFinal) se recorta, con
// marca y largo original, en vez de descartarse siempre.
constexpr size_t kHookHeadroom = 16 * 1024;
constexpr size_t hookValueCap(size_t limit, int nVar, size_t ringBytes) {
  size_t share = (ringBytes - kHookHeadroom) / static_cast<size_t>(nVar > 1 ? nVar : 1);
  return limit < share ? limit : share;
}

// Ganchos de prueba (categoria "prueba", para los e2e): solo se arman en la fixture. En cualquier otra app no se anuncian
// ni se arman (uno es ByteArrayInputStream.read: miles de disparos en el arranque de una app real).
constexpr const char* kTestCategory = "prueba";
constexpr const char* kFixtureProcess = "com.lordmacu.fixture";
inline bool testHooksFor(const std::string& process) { return process == kFixtureProcess; }

// Clases del boot classpath: hooksInit las pide por nombre en VMInit (FindClass; si no esta, el gancho queda "(no
// disponible)"). Las demas solo llegan por ClassPrepare: una clase del boot image con otro prefijo ya esta cargada y
// nunca lo recibiria (quedaria pendiente para siempre). hooktable_test exige que toda clase de la tabla sea de una u
// otra lista (kAppClassPrefixes).
inline bool isBootClass(const char* cls) {
  static const char* const kPrefixes[] = {"java/", "javax/", "android/", "com/android/", "dalvik/", "libcore/",
                                          "sun/", "jdk/", "org/apache/harmony/", "org/json/", "org/xml/", "org/w3c/",
                                          "org/xmlpull/"};
  for (const char* p : kPrefixes)
    if (std::strncmp(cls, p, std::strlen(p)) == 0) return true;
  return false;
}
// Clases que carga la app (o GMS) despues de VMInit: se arman por ClassPrepare.
constexpr const char* kAppClassPrefixes[] = {"org/conscrypt/", "com/google/android/gms/", "com/lordmacu/fixture/"};

// Prefijo del nombre de un gancho cuyo metodo no existe en esta version de Android.
constexpr const char* kUnavailablePrefix = "(no disponible) ";
// Prefijo de un gancho apagado por una opcion del agente (p. ej. exception.catch con exc=1): no cambia en la sesion.
constexpr const char* kDisabledPrefix = "(desactivado) ";

// Comprueba una entrada: firma bien formada (parseSignature), clase en formato interno, indices de los pasos dentro de
// los parametros y con el tipo que piden, RET/RET_BYTES_FROM_ENTRY solo en onReturn, etc. Si falla, `why` explica.
bool validateHook(const HookSpec& h, std::string& why);
// validateHook(table[i]) + que (clase, metodo, firma) no aparezca antes en la tabla ("duplicado del gancho N").
bool validateHook(const HookSpec* table, size_t i, std::string& why);
// Ganchos dinamicos (idempotencia): indice de la entrada de table[0, n) con el mismo (clase, metodo, firma) que h, o -1.
// Una linea capture solo coincide con otra capture del mismo (clase, metodo, firma, nombre) (hooks.cpp le actualiza
// pasos y opciones); un gancho comun nunca coincide con una captura.
// Las fijas de categoria "prueba" de [0, fixedCount) solo cuentan si testHooks (fuera de la fixture no se arman: una
// linea igual tiene que ocupar su propia ranura, no devolver un gancho que nunca se arma).
int findSameHook(const HookSpec* table, size_t n, size_t fixedCount, bool testHooks, const HookSpec& h);
// Clave del agrupador de un gancho state: la primera entrada state con su mismo nombre. Asi setValue y compareAndSet de
// un StateFlow (ambos "state.flow") comparten tope y "ultima escritura" por objeto.
inline size_t stateKeySlot(const HookSpec* table, size_t n, size_t slot) {
  for (size_t i = 0; i < n; i++)
    if (std::strcmp(table[i].category, kStateCategory) == 0 && std::strcmp(table[i].name, table[slot].name) == 0) return i;
  return slot;
}

}  // namespace insp
