#pragma once
#include <jni.h>
#include <string>
#include <string_view>
#include "jvmti.h"
#include "sig.h"
#include "wire.h"

namespace insp {

// Cachea String y las clases boxed (con su campo `value`) como referencias globales. Llamar en VMInit.
bool initValues(JNIEnv* jni);

// Escriben valores segun la tabla del protocolo leyendo SOLO con JNI/JVMTI: nunca ejecutan codigo Java de la app.
// Las referencias locales que crean las libera el PopLocalFrame del llamador.
void writeObject(jvmtiEnv* ti, JNIEnv* jni, jobject o, WireWriter& w, size_t maxStr);
// Lo mismo que writeObject para un String o un boxed cuya clase ya se conoce por su firma (sin GetObjectClass ni
// IsSameObject). false si `sig` no es ninguno de ellos (o su clase no se pudo cachear): no escribio nada.
bool writeLeafBySig(JNIEnv* jni, jobject o, std::string_view sig, WireWriter& w, size_t maxStr);
// Texto de un valor para los ganchos de eventos: String tal cual, boxed como numero, byte[] como "blob[n]", otro objeto
// como nombre simple de su clase, null como "null". String acotado a maxStr unidades.
std::string objectText(jvmtiEnv* ti, JNIEnv* jni, jobject o, size_t maxStr);
// Argumento en el registro `slot` del frame actual (profundidad 0); si no se puede leer, UNREADABLE.
void writeArg(jvmtiEnv* ti, JNIEnv* jni, jthread th, int slot, JType t, WireWriter& w, size_t maxStr);
// Valor de retorno de MethodExit segun el tipo de retorno de la firma.
void writeReturn(jvmtiEnv* ti, JNIEnv* jni, JType t, jvalue v, WireWriter& w, size_t maxStr);

}  // namespace insp
