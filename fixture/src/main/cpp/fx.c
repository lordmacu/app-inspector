#include <jni.h>

// Libreria vacia: solo existe para que el agente vea un libcronet*.so cargado (escenario "native").
JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* reserved) { (void)vm; (void)reserved; return JNI_VERSION_1_6; }
