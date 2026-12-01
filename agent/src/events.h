#pragma once
#include <jni.h>

#include "jvmti.h"

namespace insp {

// Eventos JVMTI Exception / ExceptionCatch -> HOOK de categoria `exception` (ganchos virtuales "exception.throw" y
// "exception.catch" de la tabla, con su HOOK_DEF registrado por hooksInit). Valores: (clase, mensaje, metodo, linea).
// Sin ejecutar codigo Java de la app: la clase sale de GetClassSignature, el mensaje del campo Throwable.detailMessage,
// el metodo de GetMethodName y la linea de GetLineNumberTable. Con tope de frecuencia (los excedentes se cuentan).

// Despues de hooksInit y de VMInit: ubica los ids, cachea el campo y habilita los dos eventos (si hay capacidades).
// mode (opcion exc=): 0 = ninguno, 1 = solo throw, 2 = throw + catch. Lo que no queda activo se anuncia "(no disponible)"; lo apagado por una opcion, "(desactivado)".
void eventsInit(jvmtiEnv* ti, JNIEnv* jni, int mode);
void eventsOnException(jvmtiEnv* ti, JNIEnv* jni, jmethodID method, jlocation location, jobject exception);
void eventsOnExceptionCatch(jvmtiEnv* ti, JNIEnv* jni, jmethodID method, jlocation location, jobject exception);

// Con exc=2 el exception.catch PUEDE FALTAR cuando ART no puede deoptimizar el frame (ver docs/notes/2026-12-01-eventos-excepciones.md).
// Tope total (throw + catch) de eventos de excepcion por segundo; lo cobran los callbacks de agent.cpp, una vez por evento
// (RateWindow, budget.h). Lo que excede se cuenta como descarte del canal de ganchos.
constexpr int kExceptionsPerSecond = 100;

}  // namespace insp
