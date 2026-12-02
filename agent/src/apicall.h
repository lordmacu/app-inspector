#pragma once
#include <jni.h>

#include "apiwire.h"
#include "jvmti.h"

namespace insp {

// CALL (fase 9, Task 4). Ejecuta un metodo de la app en un hilo DEDICADO (inspector-call), con tiempo maximo acotado
// (el vigia inspector-callwd), capturando excepciones y el valor devuelto; con API_ON_MAIN, en el hilo principal
// (mainrun). SOLO con `allow call` (el hook comprueba el permiso; sin el, status 9). Responde CALL_RESULT por
// emitterReply y ademas emite un IV_EVENT tipo 7 por cada llamada.

// Hilo servidor: deposita el pedido en el casillero de inspector-call. Si hay una llamada en curso, responde
// CALL_RESULT status 1 (ocupado) enseguida.
void apiCallPost(const ApiCmd&);

// Cuerpos de los dos hilos del agente (RunAgentThread en VMInit, solo con allow call).
void JNICALL apiCallThreadMain(jvmtiEnv*, JNIEnv*, void*);      // inspector-call: ejecuta
void JNICALL apiCallWatchdogMain(jvmtiEnv*, JNIEnv*, void*);    // inspector-callwd: vence y descarta el resultado tardio

// Desde onBreakpoint (agent.cpp): si es la ejecucion en el hilo principal, la corre. true si la atendio.
bool apiCallOnBreakpoint(jvmtiEnv*, JNIEnv*, jthread, jmethodID, jlocation);

}  // namespace insp
