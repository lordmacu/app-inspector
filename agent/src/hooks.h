#pragma once
#include <jni.h>

#include <cstdint>
#include <vector>

#include "jvmti.h"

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
// ClassPrepare: si la clase es de la tabla, arma sus ganchos (o los anuncia como no disponibles).
void hooksOnClassPrepare(jvmtiEnv* ti, JNIEnv* jni, jclass k);
// ClassPrepare que no se pudo atender (hilo ocupado en un callback o terminando): si la clase es de la tabla, se
// guarda y se arma en el siguiente callback de ganchos (ClassPrepare o Breakpoint) de cualquier hilo.
void hooksDeferClass(jvmtiEnv* ti, JNIEnv* jni, jclass k);
// Breakpoint: entrada (location 0) y/o retorno (location de un return*) de un metodo armado.
void hooksOnBreakpoint(jvmtiEnv* ti, JNIEnv* jni, jthread th, jmethodID m, jlocation loc);
// ThreadEnd: suelta los estados guardados en la entrada por este hilo (global refs de arreglos/objetos).
void hooksOnThreadEnd(JNIEnv* jni);

// Bufer de trama del hilo para HOOK (mismo invariante de thread_local que el motor) y su liberacion si quedo grande.
// Los usa events.cpp (ganchos virtuales de excepciones).
std::vector<uint8_t>& hookFrameBuf();
void hookFrameDone();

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

// Topes vigentes de STRING y BYTES (CMD_LIMITS); los provee agent.cpp.
uint32_t currentMaxStr();
uint32_t currentMaxBytes();

}  // namespace insp
