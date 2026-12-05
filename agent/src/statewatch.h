#pragma once
#include <cstddef>
#include <cstdint>
#include <functional>
#include <string>
#include <string_view>
#include <vector>

#include "jvmti.h"
#include "statewire.h"

namespace insp {

// UNICO sumidero de tramas HOOK de estado terminadas: lo usan el lado JVMTI, los contenedores y las vigilancias nativas
// (via StateCoalescer). Emite por el canal de ganchos (con backlog sin cliente). false = descartada.
bool stateEmitHooks(const uint8_t* frame, size_t n);

// Solo pruebas: reemplaza el destino de stateEmitHooks (nullptr = el emisor real).
void stateSetEmitHooksForTest(bool (*fn)(const uint8_t*, size_t));

struct StateReply { uint8_t status = 0; uint32_t count = 0; std::string msg; };

// ---- Puras (probadas en el host) ----
std::string stateHookName(const StateCmd& c);  // cls + "." + campo + (firma vacia ? "" : ":" + firma)
// "*" = todos; si la vigilancia trae firma, debe coincidir con la del campo.
bool stateFieldMatches(const StateCmd& c, std::string_view name, std::string_view sig);
// Tras contar la vigilancia: sigue pendiente (nada armado) = hay que volver a escanear las clases cargadas (carrera con ClassPrepare).
inline bool stateNeedsRescan(size_t armedCount) { return armedCount == 0; }
StateReply stateReplyOk(uint16_t wireId, bool pending);
StateReply stateReplyNoCap();
StateReply stateReplyUnknownKind();
StateReply stateReplyNoField(const StateCmd& c);
StateReply stateReplyNoWatch();
StateReply stateReplyJvmti(int err);
StateReply stateReplyFull();
void stateReplyFrame(std::vector<uint8_t>& out, uint32_t reqId, const StateReply& r);  // REPLY_STATUS completo
void stateHookDefFrame(std::vector<uint8_t>& out, uint16_t wireId, const std::string& name);  // HOOK_DEF categoria "state"
// "estado: vigilancia 0x7000 Lx/Y;.f <que> (n campos)"; que = "instalada" | "pendiente hasta ClassPrepare" | "quitada".
std::string stateWatchLogLine(uint16_t wireId, const std::string& name, const char* what, size_t nFields);
std::string stateMethodTextFromSig(std::string_view classSig, std::string_view method);  // "La/b/C;","m" -> "a.b.C.m"
// HOOK de estado SIN agrupados (el INT lo agrega StateCoalescer::offer): [nuevo, STRING campo, OBJECT dueño | NULL,
// STRING escritor]. Head abre la trama (n = 4; fase 1 = cambio, 0 = lectura inicial); el llamador escribe el valor nuevo
// (writeReturn) y Tail cierra. ownerSig nullptr = campo estatico (dueño NULL, objId 0).
void stateHookHead(WireWriter& w, uint64_t ts, uint32_t tid, uint16_t watchId, uint8_t phase, uint64_t objId);
void stateHookTail(WireWriter& w, std::string_view field, const char* ownerSig, uint32_t ownerHash, std::string_view writer);
void stateHookSetWatch(std::vector<uint8_t>& f, uint16_t watchId);  // copia por vigilancia: reescribe el hookId
inline bool stateWantsInitial(uint8_t flags, bool newWatch, size_t armedCount) {
  return (flags & STATE_FLAG_INITIAL) && newWatch && armedCount > 0;
}
// El registro de HOOK_DEF solo crece (1 MiB por proceso): una alta reactivada con el mismo nombre en el mismo id no lo repite.
inline bool stateDefNeeded(bool registered, std::string_view prevName, std::string_view name) {
  return !registered || prevName != name;
}
// Lineas `watch` del cfg: cada una valida va a watch (stateWatch). Devuelve las lineas de log: invalidas y rechazadas.
std::vector<std::string> stateApplyCfgWatches(const std::vector<std::string>& lines,
                                              const std::function<StateReply(const StateCmd&)>& watch);
// Lectura inicial: callback de IterateThroughHeap (sin JNI ni JVMTI) que etiqueta (persistente, como stateTag) hasta
// kStateInitialMax instancias de la clase sobre el arreglo preasignado; tras el ABORT no escribe mas aunque lo llamen.
constexpr jint kStateInitialMax = 256;
struct StateInitCtx { jlong tags[kStateInitialMax]; jint n = 0; };
jint JNICALL stateInitialCb(jlong classTag, jlong size, jlong* tagPtr, jint length, void* ud);
constexpr int kStateWriterFrames = 8;  // llamadores leidos para hallar el escritor de un contenedor
// Escritor de un gancho state: indice (0 = marco 1) del primer llamador cuya clase no es la del metodo enganchado; si
// todos lo son, el ultimo leido; -1 sin llamadores. same(i) se pregunta en orden y solo hasta decidir.
template <class Same> int stateWriterIndex(int n, Same same) {
  for (int i = 0; i < n; i++)
    if (!same(i)) return i;
  return n - 1;
}

// ---- JVMTI (solo en la lib `inspector`) ----
void stateInit(jvmtiEnv* ti, bool canFieldMod);  // VMInit: registra el flush en el emisor; habilita ClassPrepare
bool stateReady();                               // stateInit ya corrio (el servidor espera, acotado)
bool stateFieldsAvailable();
StateReply stateWatch(jvmtiEnv* ti, JNIEnv* jni, const StateCmd& c);  // hilo servidor o VMInit
StateReply stateUnwatch(jvmtiEnv* ti, JNIEnv* jni, uint16_t watchId);
void stateWatchCfg(jvmtiEnv* ti, JNIEnv* jni, const std::vector<std::string>& lines);
void stateOnClassPrepare(jvmtiEnv* ti, JNIEnv* jni, jclass k);
std::string stateMethodText(jvmtiEnv* ti, jmethodID m);  // "a.b.C.m" (escritor)
// Escritor de un contenedor: de los kStateWriterFrames llamadores de `hooked` (marco 0 de th), el que elige
// stateWriterIndex. Solo JVMTI (sin Java). "" si no hay. Deja referencias locales: el llamador abre un LocalFrame.
std::string stateWriterText(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID hooked);
// Etiqueta JVMTI del objeto; si no tenia, una nueva que NO se anota en handles (no se borra al irse el cliente). 0 si falla.
// Dos hilos que escriben a la vez un objeto sin etiqueta reciben la misma (statecore.cpp, probada en el host).
jlong stateTag(jvmtiEnv* ti, jobject o);
// Callback FieldModification (hilo de la app, ya con BusyGuard): un HOOK fase 1 por vigilancia que mira ese campo.
void stateOnFieldModification(jvmtiEnv* ti, JNIEnv* jni, jmethodID m, jlocation loc, jclass fieldClass,
                              jobject o, jfieldID f, char type, jvalue v);

}  // namespace insp
