#pragma once
#include <jni.h>

#include <atomic>
#include <cstdint>
#include <string>
#include <vector>

#include "bpmux.h"
#include "ivcond.h"
#include "ivwire.h"
#include "jvmti.h"

namespace insp {

// Reglas de valores (fase 7, Task 3): "devolver X" (ForceEarlyReturn*) y "reemplazar el argumento N" (SetLocal*) en el
// breakpoint de entrada (location 0) del metodo, por bpmux. Altas/bajas solo desde el hilo servidor (y la resolucion de
// una pendiente desde ClassPrepare); el callback las lee sin locks: cada regla publicada es inmutable salvo sus atomicos,
// se "fija" con users y una baja espera a que nadie la use antes de soltar su objeto.
struct ValueRule {
  uint16_t id = 0;
  jmethodID m = nullptr;   // nullptr = pendiente (la clase todavia no se cargo)
  uint8_t action = 0;      // 0 devolver, 1 argumento
  uint8_t argIndex = 0;
  IValue value;
  Cond cond;
  bool once = false;
  std::atomic<uint32_t> hits{0};
  std::atomic<bool> on{true};
  // --- resuelto al dar de alta ---
  std::atomic<uint32_t> users{0};
  std::string classSig, method, sig;     // firma pedida (la pendiente se busca con esto)
  std::vector<std::string> params;       // descriptores de los argumentos
  std::string ret;                       // descriptor de retorno
  std::vector<int> slots;                // registro de cada argumento (vacio si no se pudo calcular)
  bool isStatic = false;
  jobject obj = nullptr;                 // global ref del valor (String, boxed, handle) o nullptr
  std::string detail;                    // "Lcom/x/Calculo;.doble(I)I → 99"
};

struct IvReply {
  uint8_t status = 0;
  uint32_t count = 0;
  std::string msg;
};

// Una vez, en VMInit con allow intervene: el JavaVM (para soltar refs) y si hay ForceEarlyReturn y acceso a locales.
void ivRulesInit(JavaVM* vm, bool canEarlyReturn, bool canLocals);
// Hilo servidor. IV_RULE_SET: count 1 instalada / 0 pendiente; 8 tipo incompatible; 2 sin can_force_early_return para
// "devolver"; 6 argumento invalido; 3 handle que ya no existe; 5 tope de reglas. Un id que ya existe se reemplaza.
IvReply ivRulesSet(jvmtiEnv* ti, JNIEnv* jni, const IvCmd& c);
IvReply ivRulesClear(jvmtiEnv* ti, JNIEnv* jni, uint16_t id);   // count = 1 si existia
size_t ivRulesCount();
void ivRulesClearAll(jvmtiEnv* ti, uint8_t reason);              // parte Rules de ivstate
// ClassPrepare (sin trabajo si no hay pendientes).
void ivRulesOnClassPrepare(jvmtiEnv* ti, JNIEnv* jni, jclass k);
// Breakpoint, despues de los ganchos: los oyentes Rule de este disparo (orden por id). Aplica argumentos y a lo sumo un
// "devolver" (la regla de id menor; las otras emiten IV_EVENT 8). true = hizo ForceEarlyReturn (el llamador suelta el
// estado del motor con hooksForgetFrame y no corre mas oyentes).
bool ivRulesOnEntry(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, const BpListener* ls, size_t n);

// IV_EVENT por el canal de ganchos desde cualquier hilo (descartes contados). Lo usan tambien las Tasks 4 y 5.
void ivEmitEvent(uint8_t kind, uint16_t ruleId, uint64_t objId, std::string_view detail);

// Fuerza el retorno del marco 0 de `th` con `v` tipado por `retDesc` (descriptor JNI de retorno del metodo); `obj` = global
// ref ya creada para retornos de objeto/arreglo (nullptr para void/null/primitivos). Lo comparten la regla "devolver" y el
// force-return en pausa (G2). Un tipo o marco incompatible vuelve como error JVMTI (sin crash).
jvmtiError forceReturnValue(jvmtiEnv* ti, jthread th, const char* retDesc, const IValue& v, jobject obj);
bool ivCanEarlyReturn();  // can_force_early_return del agente (gate de la regla y del force-return en pausa)

}  // namespace insp
