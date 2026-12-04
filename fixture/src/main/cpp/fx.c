#include <jni.h>
#include <stdint.h>

// Escenario "native": basta con que el agente vea un libcronet*.so cargado. "estado-nativo": fx_estado es la memoria
// nativa que vigila `state watch-native` (watchpoint o sondeo); el escritor es este .so.
JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* reserved) { (void)vm; (void)reserved; return JNI_VERSION_1_6; }

volatile uint32_t fx_estado;

JNIEXPORT void JNICALL Java_com_lordmacu_fixture_estado_EstadoNativo_escribir(JNIEnv* e, jclass k, jint n) {
  (void)e; (void)k;
  fx_estado = (uint32_t)n;
}

JNIEXPORT jlong JNICALL Java_com_lordmacu_fixture_estado_EstadoNativo_direccion(JNIEnv* e, jclass k) {
  (void)e; (void)k;
  return (jlong)(uintptr_t)&fx_estado;
}
