#pragma once
#include <jni.h>

#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

#include "ivcond.h"
#include "ivwire.h"
#include "jvmti.h"
#include "textscan.h"  // utf8ToUtf16

namespace insp {

// Valores de entrada de la intervencion (fase 7, Task 3): IValue -> jvalue / objeto con JNI, y la lectura del origen de
// una condicion. Lo puro (UTF-8, tipos) no toca la VM y tiene tests.

// --- Puro ---
// UTF-8 estricto (sin sobrelargos, sin sustitutos, <= U+10FFFF). Todo texto que llega del Inspector y va a la VM pasa por
// aqui: nunca NewStringUTF con bytes sin validar (UTF-8 modificado: un NUL o un emoji abortan con CheckJNI).
bool validUtf8(std::string_view s);
void utf16ToUtf8(const jchar* p, size_t n, std::string& out);  // sustituto suelto -> U+FFFD
// El valor cabe en una variable/retorno con ese descriptor ("V", "I", "Ljava/lang/String;", ...). HANDLE se acepta en
// cualquier objeto o arreglo (la clase real se mira con ivAssignable al dar de alta). "V" solo con null.
bool ivFitsType(std::string_view desc, const IValue& v);
std::string ivValueText(const IValue& v);  // 99, true, null, "mundo", #5, Ljava/lang/Integer;(7)

// --- JNI/JVMTI (hilo servidor salvo donde se indica) ---
// FindClass + referencia global (nullptr y excepcion limpiada si no existe). Unica definicion; la usan values/ivnet/ivvalue.
jclass globalClass(JNIEnv* jni, const char* name);
// Clases de java.lang que usan las reglas (String y los boxed). En VMInit (o el primer comando), una vez.
bool ivValueInit(JNIEnv* jni);
// Objeto de un IValue STRING / BOXED / HANDLE como global ref en *out (nullptr para null y primitivos). 0 ok; 3 handle que ya no
// existe; 6 texto no UTF-8; 4 error de JNI/JVMTI. Nunca deja una excepcion pendiente.
uint8_t ivMakeObject(jvmtiEnv* ti, JNIEnv* jni, const IValue& v, jobject* out);
// El objeto o (no null) es asignable al descriptor `desc` (superclases e interfaces por firma, solo JVMTI).
bool ivAssignable(jvmtiEnv* ti, JNIEnv* jni, jobject o, std::string_view desc);
// Primitivo de un IValue para el descriptor (ya validado con ivFitsType).
jvalue ivPrimitive(char desc, const IValue& v);

// Callback (marco 0 del hilo actual): lee el origen de la condicion. Unreadable si algo no se puede leer.
// params/slots = descriptores y registros de los argumentos del metodo (sin this).
ReadValue ivReadOrigin(jvmtiEnv* ti, JNIEnv* jni, jthread th, const CondOrigin& o, bool isStatic,
                       const std::vector<std::string>& params, const std::vector<int>& slots);

}  // namespace insp
