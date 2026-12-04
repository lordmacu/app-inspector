#pragma once
#include <jni.h>

#include <cstdint>

#include "jvmti.h"

namespace insp {

// Ejecucion de un CALL en el hilo principal (fase 9, Task 4, flag API_ON_MAIN). Sin la infra de bpmux de la fase 7 (no
// esta fusionada en este arbol): mainrun pone su propio breakpoint JVMTI en android.os.Handler.dispatchMessage, lo
// habilita solo mientras hay una llamada al main pendiente y, en cuanto dispatchMessage corre en el hilo principal,
// ejecuta la llamada ahi (dentro de la guardia de reentrada de onBreakpoint: traza y ganchos apagados). Un Handler del
// Looper principal + sendEmptyMessage despiertan la cola para que el breakpoint dispare pronto.

// Una vez (lo llama inspector-call con su JNIEnv). Crea el Handler, guarda el hilo principal y resuelve dispatchMessage.
// false si algo falla (entonces CALL --on-main no esta disponible).
bool mainRunInit(jvmtiEnv*, JNIEnv*);
// Handler del hilo que ejecuta la llamada en el main; lo registra inspector-call.
void mainRunSetHandler(void (*fn)(jvmtiEnv*, JNIEnv*, uint32_t callId));
// Arma el breakpoint y encola un mensaje vacio (callId). El breakpoint corre la llamada en el proximo dispatchMessage del main.
bool mainRunPost(jvmtiEnv*, JNIEnv*, uint32_t callId);
// Desarma: removeMessages(callId) + quita el breakpoint y la marca de pendiente.
void mainRunCancel(jvmtiEnv*, JNIEnv*, uint32_t callId);
// One-shot en el hilo principal (B0b, webviewdbg): corre fn(jni) una vez en el proximo dispatchMessage del main, sin tocar el camino de CALL.
bool mainRunOnce(jvmtiEnv*, JNIEnv*, void (*fn)(JNIEnv*));
// Desde onBreakpoint. true si era nuestro dispatchMessage en el hilo principal con una llamada pendiente (ya la corrio).
bool mainRunOnBreakpoint(jvmtiEnv*, JNIEnv*, jthread, jmethodID, jlocation);

}  // namespace insp
