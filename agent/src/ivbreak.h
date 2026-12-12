#pragma once
#include <jni.h>

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#include "bpmux.h"
#include "ivrules.h"  // IvReply
#include "ivwire.h"
#include "jvmti.h"

namespace insp {

// Puntos de parada (fase 7, Task 4): un breakpoint JVMTI por bpmux que, al dispararse, PAUSA el propio hilo en un
// ParkSlot (en su pila) con tiempo maximo. El hilo en pausa atiende el mismo IV_INSPECT (lee un marco) e IV_SET_LOCAL
// (cambia un local) y, al salir, si venia un modo paso, enciende SINGLE_STEP para ese hilo. Nunca se pausa el hilo del
// agente; el principal con tope 20 s (max 60), otros 120 s (max 600); a lo sumo 4 hilos a la vez (park.h).
// Altas/bajas y resume/inspect/set-local solo desde el hilo servidor; ivBreakOnEntry/OnSingleStep desde el callback del
// propio hilo. Registra en ivstate las partes Breakpoints, Steps y Parked (esta ultima se limpia de ultima, reanudando).

// VMInit con allow intervene: JavaVM (para refs), el jvmtiEnv, si hay pasos, y el hilo principal (para el vigia).
void ivBreakInit(JavaVM* vm, jvmtiEnv* ti, bool canStep, jthread mainThread);

// Pre-armados del cfg (lineas `bp`, Ronda 5), tras ivBreakInit: arma los de clases ya preparadas y deja el resto esperando
// su ClassPrepare (ivBreakOnClassPrepare, desde el callback). Ids prearmBpId(i). Un clear de ese id o clear-all los suelta.
void ivBreakPrearm(jvmtiEnv* ti, JNIEnv* jni, const std::vector<std::string>& lines);
void ivBreakOnClassPrepare(jvmtiEnv* ti, JNIEnv* jni, jclass k);

// Hilo servidor (durante el comando).
IvReply ivBreakSet(jvmtiEnv* ti, JNIEnv* jni, const IvCmd& c);   // IV_BP_SET: count 1; 3 clase/metodo; 6 linea/metodo invalido; 4 bpmux
IvReply ivBreakClear(jvmtiEnv* ti, uint16_t id);                 // IV_BP_CLEAR: count 1 si existia
IvReply ivBreakResume(jvmtiEnv* ti, const IvCmd& c);            // IV_RESUME: count hilos reanudados; 7 ninguno; 2 paso sin capacidad
// IV_INSPECT / IV_SET_LOCAL: encolan la orden en el casillero del hilo en pausa, que contesta el mismo. true si se encolo
// (el hilo en pausa manda la respuesta); false si ese parkId no esta en pausa (el servidor contesta status 7).
bool ivBreakInspect(const IvCmd& c);
bool ivBreakSetLocal(const IvCmd& c);
// IV_FORCE_RETURN (G2): encola en el casillero del hilo en pausa, que fuerza el retorno del marco 0 y se reanuda. true si se
// encolo (el hilo en pausa manda la respuesta); false si ese parkId no esta en pausa (el servidor contesta status 7).
bool ivBreakForceReturn(const IvCmd& c);

// Callback del hilo que disparo el breakpoint (despues de los ganchos y las reglas; nunca si hubo ForceEarlyReturn).
// Devuelve true si una accion automatica (G3) force-return sirvio: el metodo ya no corre y el llamador olvida el marco falso.
bool ivBreakOnEntry(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation loc, const BpListener* ls, size_t n);
// Callback SINGLE_STEP del hilo que avanza paso a paso.
void ivBreakOnSingleStep(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation loc);
// ThreadEnd (en el propio hilo): suelta su estado de paso si murio avanzando.
void ivBreakOnThreadEnd(jvmtiEnv* ti);

// Partes de ivstate (tambien visibles para los tests).
size_t ivBreakCount();
size_t ivStepCount();
size_t ivParkedCount();

}  // namespace insp
