#pragma once
#include <jni.h>

#include "jvmti.h"
#include "memwire.h"

namespace insp {

// Consultas del heap (fase 5, spec §8b.1 puntos 3 y 4). SOLO desde inspector-mem (nunca en un callback de la app ni en
// el hilo servidor). Cada una contesta por emitterReply(cmd.gen, ...) segun el contrato de MemReply (memthread.h).
// Los callbacks de IterateThroughHeap/FollowReferences solo leen/escriben tags y arreglos preasignados.
void heapHisto(jvmtiEnv*, JNIEnv*, const MemCmd&);     // HEAP_HISTO_RESULT
void heapFind(jvmtiEnv*, JNIEnv*, const MemCmd&);      // HEAP_OBJECT x n + REPLY_STATUS; FIND_CLASSES -> classViews
void objOpen(jvmtiEnv*, JNIEnv*, const MemCmd&);       // HEAP_OBJECT + REPLY_STATUS; handle de clase -> estaticos
void objReferrers(jvmtiEnv*, JNIEnv*, const MemCmd&);  // HEAP_REFS (REPLY_STATUS si falla antes de empezar)
// Una vista de estaticos por clase cargada con esa firma (una por classloader); GetClassStatus; GetStatic<Tipo>Field
// con los jfieldID de GetClassFields (nunca GetStaticFieldID) y solo si la clase esta INITIALIZED.
void classViews(jvmtiEnv*, JNIEnv*, const MemCmd&);

}  // namespace insp
