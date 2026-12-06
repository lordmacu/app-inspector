#pragma once
#include <jni.h>

#include <cstdint>
#include <string>
#include <string_view>
#include <unordered_map>
#include <vector>

#include "jvmti.h"
#include "wire.h"

namespace insp {

// Motor de ganchos (spec 8a): breakpoints JVMTI en la entrada y en cada return* de los metodos de la tabla
// (hooktable.cpp), resueltos al preparar la clase. Emite HOOK_DEF (una vez por gancho y por cambio de estado,
// tambien "(no disponible) ...") y HOOK por disparo, por el canal de ganchos. Siempre activos: no dependen de START.
//
// Requiere las capacidades can_generate_breakpoint_events y can_get_bytecodes (y can_access_local_variables para
// leer valores). Los callbacks los envuelve agent.cpp (guardia de reentrada, proceso activo, sin excepciones C++).

// En VMInit: valida la tabla, habilita Breakpoint y ClassPrepare y resuelve las clases ya cargadas.
// testHooks: arma tambien los ganchos de prueba (categoria "prueba"; solo en la fixture, ver testHooksFor).
void hooksInit(jvmtiEnv* ti, JNIEnv* jni, bool testHooks);
// Antes de hooksInit: con `allow intervene` se arman tambien los ganchos de categoria "iv" (ALPN, fase 7). Sin el ni se
// anuncian ni se arman.
void hooksSetIntervene(bool on);
// --- Ganchos dinamicos (spec 8e.3): lineas de la gramatica (hookspec.h) por el archivo de arranque (cfg=) o HOOKS_ADD.
// Hasta 256 por proceso (viven lo que vive el proceso), ids de cable desde 0x4000 (hookWireId). Idempotentes: una linea
// cuyo (clase, metodo, firma) ya existe, fija o dinamica, devuelve el id existente. Las clases pendientes se publican
// copy-on-write (ClassPrepare las lee sin locks).
enum class AddState : uint8_t { Installed = 0, Pending = 1, Unavailable = 2, Invalid = 3 };
// Estado del motor para altas dinamicas: 0 = hooksInit aun no termino, 1 = no admite (sin breakpoints/eventos), 2 = listo.
int hooksDynamicState();
// Hilo servidor (HOOKS_ADD; agent.cpp ya miro hooks=0, el estado 2 y las 64 lineas). Una HookAddResult por linea en el
// orden pedido (wire.h; state = AddState): ocupa ranuras y registra su HOOK_DEF, publica el mapa de pendientes,
// recorre GetLoadedClasses solo si hubo alguna linea nueva y arma. Una linea mal escrita sale Invalid (0xFFFF) sola;
// sin ranura (tope o almacen lleno) sale Unavailable con 0xFFFF.
void hooksAddDynamic(jvmtiEnv* ti, JNIEnv* jni, const std::vector<std::string>& lines, std::vector<HookAddResult>& out);
// Logica pura: ids de gancho de una clase cargada (sig JNI "Lpkg/C;"). fullSig: las claves del mapa son "Lpkg/C;"; si no,
// "pkg/C". nullptr si la clase no esta en la tabla.
inline const std::vector<uint16_t>* hookIdsForLoadedSig(
    const std::unordered_map<std::string_view, std::vector<uint16_t>>& m, std::string_view sig, bool fullSig) {
  if (sig.size() < 3) return nullptr;
  auto it = m.find(fullSig ? sig : sig.substr(1, sig.size() - 2));
  return it == m.end() ? nullptr : &it->second;
}
// Antes de hooksInit en un attach (VM viva): hooksInit/hooksInitDynamic tambien arman las clases ya cargadas.
void hooksSetAttached(bool on);
// VMInit, tras hooksInit: las lineas del cfg. Las clases de arranque por FindClass; las demas quedan pendientes hasta
// ClassPrepare (sin GetLoadedClasses: lo de androidx todavia no esta cargado).
void hooksInitDynamic(jvmtiEnv* ti, JNIEnv* jni, const std::vector<std::string>& lines);
// ClassPrepare: si la clase es de la tabla, arma sus ganchos (o los anuncia como no disponibles).
void hooksOnClassPrepare(jvmtiEnv* ti, JNIEnv* jni, jclass k);
// ClassPrepare que no se pudo atender (hilo ocupado en un callback o terminando): si la clase es de la tabla, se
// guarda y se arma en el siguiente callback de ganchos (ClassPrepare o Breakpoint) de cualquier hilo.
void hooksDeferClass(jvmtiEnv* ti, JNIEnv* jni, jclass k);
// capturesOnly (API_OBSERVE): solo disparan los armados de captura.
// Breakpoint: entrada (location 0) y/o retorno (location de un return*) de un metodo armado.
// true si un gancho sirvio una respuesta falsa (ForceEarlyReturn): el metodo ya volvio y no deben correr mas oyentes iv.
bool hooksOnBreakpoint(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation loc, bool capturesOnly = false);
// reqId del CALL observado que corre en este hilo (0 = ninguno); las capturas lo llevan en el objId del HOOK.
uint32_t apiObserveId();
// Breakpoint en el hilo de CALL mientras corre el metodo pedido: solo dispara un gancho de categoria `state`
// (contenedores; nunca capturas, intervencion ni otros). false = no habia ninguno (el disparo se cuenta como perdido).
bool hooksOnStateBreakpoint(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation loc);
// Tras un ForceEarlyReturn en la entrada de m (reglas de intervencion, fase 7): suelta la entrada guardada de ese marco
// (su return* no va a disparar); se cuenta como descarte. Desde el mismo Breakpoint.
void hooksForgetFrame(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m);
// ThreadEnd: suelta los estados guardados en la entrada por este hilo (global refs de arreglos/objetos).
void hooksOnThreadEnd(JNIEnv* jni);

// Bufer de trama del hilo para HOOK (mismo invariante de thread_local que el motor) y su liberacion si quedo grande.
// Los usa events.cpp (ganchos virtuales de excepciones).
std::vector<uint8_t>& hookFrameBuf();
void hookFrameDone();
// Mientras vive, el hilo esta armando su trama en hookFrameBuf(): un gancho nativo inline que dispare dentro (memcpy/malloc
// de libc que llama el WireWriter) ve hookFrameBusy() y no emite (descarte contado) en vez de reescribir el bufer. Anidable.
// Todo emisor que use hookFrameBuf() lo declara antes de pedir el bufer.
struct HookFrameBusy {
  bool prev;
  HookFrameBusy();
  ~HookFrameBusy();
  HookFrameBusy(const HookFrameBusy&) = delete;
  HookFrameBusy& operator=(const HookFrameBusy&) = delete;
};

// Reloj monotonico del motor (ns) y marca de un gancho (p. ej. virtual) como "(no disponible)" con nuevo HOOK_DEF.
uint64_t hookNowNanos();
void hooksMarkUnavailable(uint16_t id, const char* why);
// Igual, pero apagado por una opcion del agente (exc=): HOOK_DEF "(desactivado) ...". Para el agente es no disponible.
void hooksMarkDisabled(uint16_t id, const char* why);

// Diagnostico. hooksSetStats(true) (antes de hooksInit, opcion stats=1): disparos y tiempo por gancho. hooksNoteDrop y
// hooksNoteHit: descartes y disparos de ganchos que no son breakpoints (events.cpp, agent.cpp). hooksLogStats: SOLO
// desde el hilo emisor (escribe al log; a lo sumo una vez por segundo y solo si algo cambio).
void hooksSetStats(bool on);
void hooksNoteDrop(uint16_t id);
void hooksNoteHit(uint16_t id, uint64_t ns);
void hooksLogStats();
// true si el gancho ya quedo "(no disponible)" (p. ej. entrada invalida): events.cpp no habilita su evento.
bool hooksUnavailable(uint16_t id);

// --- Categorias activables (fase 6): "async" y "state" (STATE_FRAMEWORKS) arrancan apagadas; las demas siempre encendidas ---
// Una entrada de una categoria apagada se arma igual (HOOK_DEF, Armed publicado) pero sin breakpoints.
// Solo hilo servidor / VMInit, nunca un callback: bajo el lock de armado pone o quita los breakpoints de los armados de
// la categoria (bpActionFor). Una categoria que no es activable se ignora.
void hooksSetCategoryEnabled(jvmtiEnv* ti, const char* category, bool on);
// Atomico por categoria; lo consulta el armado (ClassPrepare, HOOKS_ADD, cfg=). true para las no activables.
bool hooksCategoryEnabled(const char* category);
// Logica pura: que hacer con los breakpoints de un gancho segun si esta instalado, si ya los tiene y su categoria.
enum class BpAction : uint8_t { None, Set, Clear };
inline BpAction bpActionFor(bool installed, bool hasBreakpoint, bool categoryOn) {
  if (!installed || hasBreakpoint == categoryOn) return BpAction::None;
  return categoryOn ? BpAction::Set : BpAction::Clear;
}

// Topes vigentes de STRING y BYTES (CMD_LIMITS); los provee agent.cpp.
uint32_t currentMaxStr();
uint32_t currentMaxBytes();
// Captura encendida, proceso activo y el hilo no esta terminando (lo provee agent.cpp). Para productores que no son callbacks.
bool captureActive();
// Captura TLS nativa (nativetls=1), proceso activo, hilo no terminando; NO depende de la traza de metodos ni del cliente.
bool nativeTlsActive();
// Ganchos nativos: hay al menos uno instalado, proceso activo y el hilo no esta terminando. Para los fakes de nativehook.
bool nativeHookActive();
// El hilo esta armando su trama HOOK de ganchos Java (tHookFrame): los ganchos nativos no deben tocar ese bufer.
bool hookFrameBusy();

}  // namespace insp
