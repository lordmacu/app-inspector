#pragma once
#include <jni.h>

#include <cstddef>
#include <cstdint>
#include <string_view>
#include <vector>

#include "hooktable.h"
#include "jvmti.h"

namespace insp {

// Copia profunda de `root` (referencia local; nullptr = NULL) con JNI/JVMTI de solo lectura (Get<Tipo>Field,
// Get<Prim>ArrayRegion, GetStringUTFRegion, jfieldID de GetClassFields; nunca GetFieldID ni codigo de la app), dentro
// del callback del gancho. Agrega la copia al final de `f` (a lo sumo `cap` bytes; f deberia tener reservado
// cap + maxStr + 1 KiB para no realocar) entre PushLocalFrame/PopLocalFrame. Devuelve las banderas de recorte (objcopy.h);
// si f no crecio, no hubo copia. `root` se suelta. deadlineNs = fin del tiempo del disparo (CLOCK_MONOTONIC); la raiz
// se escribe siempre.
uint8_t copyObjectJni(jvmtiEnv* ti, JNIEnv* jni, jobject root, std::string_view step, uint8_t depth, const CaptureOpts& o,
                      size_t maxStr, size_t maxBytes, std::vector<uint8_t>& f, size_t cap, uint64_t deadlineNs);
// Al empezar un disparo (nowNs = su lectura de CLOCK_MONOTONIC): el tiempo de preparar clases nuevas (registro + layout,
// una vez por clase) no cuenta para el tiempo del disparo; copyObjectJni lo descuenta de su reloj desde aqui.
void copyFireStart(uint64_t nowNs, uint64_t tsc) noexcept;
// TSC (x86_64; 0 en otras arquitecturas) para leer justo despues de la lectura del reloj del disparo y pasar a
// copyFireStart: asi la primera reutilizacion de esa lectura queda dentro de su ventana de 100k ciclos.
uint64_t copyTsc() noexcept;
// ThreadEnd: libera la memoria del recorrido de este hilo.
void copyThreadEnd() noexcept;

}  // namespace insp
