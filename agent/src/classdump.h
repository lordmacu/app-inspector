#pragma once
#include <jni.h>

#include "jvmti.h"
#include "memwire.h"

namespace insp {

// CLASS_DUMP (0xA6): bytes de UNA clase viva por firma JNI. Retransforma la clase sin modificarla y captura lo que ART
// entrega al ClassFileLoadHook (representacion DEX de la clase, no un .class de JVM). Los bytes quedan en un byte[]
// fijado (pin): REPLY_STATUS 0 con count = total de bytes y message = handle decimal; se leen con HANDLE_READ.
// SOLO desde inspector-mem. Requiere can_retransform_classes + can_generate_all_class_hook_events (CAP_CLASS_DUMP).
void classDump(jvmtiEnv*, JNIEnv*, const MemCmd&);

// Callback de JVMTI (se registra en agent.cpp); inerte salvo durante classDump.
void JNICALL classDumpFileLoadHook(jvmtiEnv*, JNIEnv*, jclass, jobject, const char*, jobject, jint, const unsigned char*, jint*, unsigned char**);

}  // namespace insp
