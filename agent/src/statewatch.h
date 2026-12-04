#pragma once
#include <cstddef>
#include <cstdint>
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

// ---- JVMTI (solo en la lib `inspector`) ----
void stateInit(jvmtiEnv* ti, bool canFieldMod);  // VMInit: registra el flush en el emisor; habilita ClassPrepare
bool stateReady();                               // stateInit ya corrio (el servidor espera, acotado)
bool stateFieldsAvailable();
StateReply stateWatch(jvmtiEnv* ti, JNIEnv* jni, const StateCmd& c);  // hilo servidor o VMInit
StateReply stateUnwatch(jvmtiEnv* ti, JNIEnv* jni, uint16_t watchId);
void stateWatchCfg(jvmtiEnv* ti, JNIEnv* jni, const std::vector<std::string>& lines);
void stateOnClassPrepare(jvmtiEnv* ti, JNIEnv* jni, jclass k);
std::string stateMethodText(jvmtiEnv* ti, jmethodID m);  // "a.b.C.m" (escritor)

}  // namespace insp
