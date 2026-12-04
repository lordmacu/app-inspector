#pragma once
#include <cstddef>
#include <cstdint>

#include <jni.h>
#include "jvmti.h"

namespace insp {

// Handles de objeto (spec §8b.1 punto 2): tag de JVMTI = handle (contador desde 1, < 2^62). Un objeto ya etiquetado
// conserva su tag (handle o tag de clase, bit 62). Los emitidos se anotan con la generacion del cliente y se borran
// (SetTag 0) cuando ese cliente se fue; los tags de clase nunca se borran. Todo solo desde inspector-mem, salvo
// handleNext, que tambien llaman los callbacks de heap (atomico, sin locks ni memoria).
constexpr size_t kMaxHandles = 100000;  // por conexion

jlong handleNext() noexcept;
size_t handlesRoom();                     // lugares que quedan para anotar
void handlesNote(jlong handle, uint64_t gen);
constexpr const char* kHandlesFull =
    "tope de 100 000 handles en esta conexión: cierra y vuelve a abrir la sesión para liberarlos";

// Tag del objeto (lo etiqueta si no tenia): una clase recibe su tag de clase del registro; otro objeto, un handle nuevo
// anotado con gen. 0 si no hay lugar o JVMTI falla; *why (si no es nullptr) dice por que.
jlong handleFor(jvmtiEnv* ti, JNIEnv* jni, jobject o, uint64_t gen, const char** why = nullptr);
// Objeto vivo con ese tag (referencia local nueva) o nullptr (tag 0, ya no existe o JVMTI falla).
jobject objectForTag(jvmtiEnv* ti, JNIEnv* jni, jlong tag);
// Borra los tags de los handles anotados con una generacion distinta de curGen (clientes que ya se fueron).
void handlesClearOld(jvmtiEnv* ti, JNIEnv* jni, uint64_t curGen);

}  // namespace insp
