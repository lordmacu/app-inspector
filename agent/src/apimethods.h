#pragma once
#include <jni.h>

#include <vector>

#include "apiwire.h"
#include "classfind.h"
#include "jvmti.h"

namespace insp {

// Resuelve una clase por firma entre classloaders (Task 1 pickClass). Devuelve una ref local a la clase elegida (hay
// que borrarla con DeleteLocalRef) y kind = Found; o nullptr con NotFound/Ambiguous. SOLO desde hilos del agente que
// pueden hacer JNI (inspector-mem, inspector-call).
jclass pickLoadedClass(jvmtiEnv*, JNIEnv*, const std::string& classSig, PickKind& kind);

// Classloader con mas clases que no son del BootClassLoader: el "de la app". Ref local (o nullptr). SOLO desde hilos
// del agente que pueden hacer JNI (inspector-mem, inspector-call).
// skipWebView: descarta loaders con clases del proveedor de WebView (en apps empaquetadas con WebView activo suele ser el mas grande).
jobject appLoader(jvmtiEnv*, JNIEnv*, bool skipWebView = false);

// CLASS_METHODS (fase 9, Task 3): lectura pura, SOLO desde el hilo inspector-mem (llega 0x98 como MemCmd). Lista los
// metodos de una clase (resuelta por firma entre classloaders con pickClass de Task 1) y, con el flag API_INHERITED,
// tambien los de sus superclases sin repetir por nombre+firma. Responde METHODS (status 0; 3 la clase no existe; 10
// firma ambigua; 5 lista truncada la pone writeMethods).
void apiMethods(jvmtiEnv*, JNIEnv*, const ApiCmd&);

// Puro: une los declarados con los heredados quitando los que repiten nombre+firma (gana el declarado y, entre
// heredados, el primero = la superclase mas cercana) y ordena estable por clase, nombre y firma.
std::vector<MethodOut> mergeInherited(std::vector<MethodOut> declared, const std::vector<MethodOut>& inherited);

}  // namespace insp
