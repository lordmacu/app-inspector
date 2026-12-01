#pragma once
#include <jni.h>

#include "jvmti.h"

namespace insp {

// Eventos JVMTI Exception / ExceptionCatch -> HOOK de categoria `exception` (ganchos virtuales "exception.throw" y
// "exception.catch" de la tabla, con su HOOK_DEF registrado por hooksInit). Valores: (clase, mensaje, metodo, linea).
// Sin ejecutar codigo Java de la app: la clase sale de GetClassSignature, el mensaje del campo Throwable.detailMessage,
// el metodo de GetMethodName y la linea de GetLineNumberTable. Con tope de frecuencia (los excedentes se cuentan).

// Despues de hooksInit y de VMInit: ubica los ids, cachea el campo y habilita los dos eventos (si hay capacidades).
void eventsInit(jvmtiEnv* ti, JNIEnv* jni);
void eventsOnException(jvmtiEnv* ti, JNIEnv* jni, jmethodID method, jlocation location, jobject exception);
void eventsOnExceptionCatch(jvmtiEnv* ti, JNIEnv* jni, jmethodID method, jlocation location, jobject exception);

// Presupuesto de la ventana de un segundo: true si este evento cabe (tope kExceptionsPerSecond). Expuesto para tests.
constexpr int kExceptionsPerSecond = 100;
bool exceptionBudgetTake(uint64_t nowNanos);

}  // namespace insp
