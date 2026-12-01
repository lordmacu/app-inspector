#pragma once
#include <cstddef>
#include <cstdint>
#include <initializer_list>
#include <string>
#include <vector>

namespace insp {

// ===== Guia para tablas de ganchos =====
// - Una entrada = (clase en formato interno, metodo, descriptor JNI, categoria, nombre, onEntry, onReturn). hookId =
//   indice en hookTable(). (clase, metodo, firma) no se repite en toda la tabla: validateHook(table, i) lo rechaza y
//   hooktable_test lo exige sobre la tabla completa.
// - Pasos en onEntry: ARG, ARG_BYTES, FIELD, THIS_ID (se leen en vivo en la location 0).
// - Pasos en onReturn: RET y RET_BYTES_FROM_ENTRY, y tambien ARG, ARG_BYTES, FIELD, THIS_ID. En el retorno solo se lee
//   EN VIVO el registro del return* (RET y el largo de RET_BYTES_FROM_ENTRY): los registros de argumentos pueden estar
//   reutilizados. Todo lo demas se CAPTURA EN LA ENTRADA: primitivos por valor; objetos/arreglos como referencia que se
//   lee en el retorno (contenido del arreglo o valor del campo DESPUES de la llamada). Por eso un onReturn con esos
//   pasos pone breakpoint de entrada aunque onEntry este vacio.
// - Un StepOp NUEVO que se pueda usar en el retorno tiene que agregarse en hooks.cpp al calculo de saveEntry (arm), a
//   saveStep (captura en la entrada) y a writeReturnStep (escritura en el retorno); y a validateHook.
// - exc= (events.cpp): con exc=2 el evento ExceptionCatch fuerza a ART a entregar las excepciones por el camino lento;
//   cuando un frame no se puede deoptimizar (metodo nativo) el exception.catch correspondiente PUEDE FALTAR. Por defecto
//   exc=1 (solo throw): ver docs/notes/2026-12-01-eventos-excepciones.md.
// - Estado por hilo: a lo sumo 16 llamadas enganchadas anidadas con estado guardado (kMaxSaved en hooks.cpp); la mas
//   vieja se desaloja (descarte contado) y su retorno sale sin lo capturado (UNREADABLE).
// - Frame ambiguo (location 0 cabeza de un bucle con una entrada previa a la misma profundidad): no se emite esa
//   entrada (descarte contado) y su retorno sale con UNREADABLE en lo capturado; nunca datos de otra llamada.
// - byte[] -> BYTES (tope LIMITS y presupuesto por trama, hookValueCap). Toda operacion de arreglo se hace solo sobre
//   instancias reales de [B (si no, UNREADABLE).

// Pasos de extraccion de un gancho. Solo lectura con JNI/JVMTI: nunca se ejecuta codigo Java de la app.
// Indices de argumento: 0-based sobre los parametros de la firma (sin this); -1 = this (solo en FIELD).
enum class StepOp : uint8_t {
  End = 0,
  Arg,                // ARG(i): valor del parametro i (byte[] -> BYTES)
  ArgBytes,           // ARG_BYTES(iArr, iOff, iLen): BYTES arr[off..off+len)
  Ret,                // RET(): valor de retorno (solo en onReturn; byte[] -> BYTES)
  RetBytesFromEntry,  // RET_BYTES_FROM_ENTRY(iArr, iOff): en la entrada se guardan arr y off; en el retorno se emite
                      // BYTES arr[off..off+ret) con el int devuelto como largo (solo en onReturn, metodo que devuelve int)
  Field,              // FIELD(argIdx, "campo", "sig"): campo de instancia del argumento (o de this con -1); "a.b.c" encadena campos (por JVMTI)
  ThisId,             // THIS_ID(): objId del HOOK = hash de identidad de this (no agrega valor)
  // --- Eventos ligeros (Task 5). Lo capturado en la entrada se declara con ARG/ARG_BYTES/FIELD en onReturn. ---
  ConstInt,           // CONST_INT(n): valor int constante (p. ej. la prioridad de Log.i)
  EntryArgText,       // ENTRY_ARG_TEXT(i): solo onReturn, capturado en la entrada: un Object[] como texto "[a, b]" (String/boxed/clase)
  ElapsedUs,          // ELAPSED_US(): tiempo entrada -> retorno, emitido como DOUBLE en milisegundos (con decimales)
  IntentExtras,       // INTENT_EXTRAS(i): SOLO onEntry. Extras del Intent i como texto "k=v, k=v" (mExtras.mMap.mArray, solo campos)
  BufferBytes,        // BUFFER_BYTES(i): SOLO onEntry. Bytes restantes (limit - position) de un ByteBuffer o de un ByteBuffer[] (LONG)
  Outcome,            // OUTCOME(): "ok" al retornar; "threw" si el frame salio por excepcion (se emite al descubrirlo, con
                      // ELAPSED_US ilegible: la duracion real se ignora). OUTCOME_THREW_ONLY(): solo emite si salio por excepcion
  ConstNull,          // CONST_NULL(): valor null fijo (mantiene la forma de los valores entre ganchos hermanos)
};

struct Step {
  StepOp op = StepOp::End;
  int8_t a = 0, b = 0, c = 0;
  const char* field = nullptr;
  const char* fieldSig = nullptr;
  int32_t n = 0;  // CONST_INT
};

constexpr Step ARG(int i) { return Step{StepOp::Arg, static_cast<int8_t>(i), 0, 0, nullptr, nullptr}; }
constexpr Step ARG_BYTES(int iArr, int iOff, int iLen) {
  return Step{StepOp::ArgBytes, static_cast<int8_t>(iArr), static_cast<int8_t>(iOff), static_cast<int8_t>(iLen), nullptr, nullptr};
}
constexpr Step RET() { return Step{StepOp::Ret, 0, 0, 0, nullptr, nullptr}; }
constexpr Step RET_BYTES_FROM_ENTRY(int iArr = 0, int iOff = 1) {
  return Step{StepOp::RetBytesFromEntry, static_cast<int8_t>(iArr), static_cast<int8_t>(iOff), 0, nullptr, nullptr};
}
constexpr Step FIELD(int argIdx, const char* name, const char* sig) {
  return Step{StepOp::Field, static_cast<int8_t>(argIdx), 0, 0, name, sig};
}
constexpr Step THIS_ID() { return Step{StepOp::ThisId, 0, 0, 0, nullptr, nullptr}; }

constexpr Step CONST_INT(int n) { return Step{StepOp::ConstInt, 0, 0, 0, nullptr, nullptr, n}; }
constexpr Step ENTRY_ARG_TEXT(int i) { return Step{StepOp::EntryArgText, static_cast<int8_t>(i), 0, 0, nullptr, nullptr}; }
constexpr Step ELAPSED_US() { return Step{StepOp::ElapsedUs, 0, 0, 0, nullptr, nullptr}; }
constexpr Step BUFFER_BYTES(int i) { return Step{StepOp::BufferBytes, static_cast<int8_t>(i), 0, 0, nullptr, nullptr}; }
constexpr Step OUTCOME() { return Step{StepOp::Outcome, 0, 0, 0, nullptr, nullptr}; }
constexpr Step OUTCOME_THREW_ONLY() { return Step{StepOp::Outcome, 1, 0, 0, nullptr, nullptr}; }
constexpr Step CONST_NULL() { return Step{StepOp::ConstNull, 0, 0, 0, nullptr, nullptr}; }
constexpr Step INTENT_EXTRAS(int i) { return Step{StepOp::IntentExtras, static_cast<int8_t>(i), 0, 0, nullptr, nullptr}; }

constexpr int kMaxSteps = 8;

// Lista corta de pasos (a lo sumo kMaxSteps; validateHook rechaza listas mas largas).
struct Extract {
  Step steps[kMaxSteps] = {};
  uint8_t n = 0;
  bool overflow = false;
  constexpr Extract() = default;
  constexpr Extract(std::initializer_list<Step> l) {
    for (const Step& s : l) {
      if (n < kMaxSteps) steps[n++] = s;
      else overflow = true;
    }
  }
  constexpr bool has(StepOp op) const {
    for (uint8_t i = 0; i < n; i++) if (steps[i].op == op) return true;
    return false;
  }
};

// Una entrada de la tabla. cls en formato interno JNI ("java/net/Socket"); sig = descriptor JNI del metodo.
struct HookSpec {
  const char* cls;
  const char* method;
  const char* sig;
  const char* category;
  const char* name;
  Extract onEntry;
  Extract onReturn;
  // Gancho "virtual" (sin metodo): solo anuncia su HOOK_DEF; lo emite otro codigo (eventos JVMTI de excepciones).
  bool virt = false;
};

// La tabla de ganchos (una sola, en hooktable.cpp). hookId = indice en la tabla.
const HookSpec* hookTable(size_t* count);

// Descriptores de cada parametro de una firma ("(I[BLjava/lang/String;)V" -> {"I", "[B", "Ljava/lang/String;"}) y
// del retorno. false si la firma esta mal formada.
bool splitSignature(const char* sig, std::vector<std::string>& params, std::string& ret);

// Presupuesto por trama HOOK (tiene que caber en el ring de ganchos de ringBytes): los nVar valores de tamano variable
// (STRING, BYTES) de un evento se reparten ringBytes - kHookHeadroom en partes iguales; cada uno queda acotado ademas
// por su LIMITS (limit). Asi un HOOK con dos BYTES llenos (p. ej. entrada y salida de Cipher.doFinal) se recorta, con
// marca y largo original, en vez de descartarse siempre.
constexpr size_t kHookHeadroom = 16 * 1024;
constexpr size_t hookValueCap(size_t limit, int nVar, size_t ringBytes) {
  size_t share = (ringBytes - kHookHeadroom) / static_cast<size_t>(nVar > 1 ? nVar : 1);
  return limit < share ? limit : share;
}

// Prefijo del nombre de un gancho cuyo metodo no existe en esta version de Android.
constexpr const char* kUnavailablePrefix = "(no disponible) ";

// Comprueba una entrada: firma bien formada (parseSignature), clase en formato interno, indices de los pasos dentro de
// los parametros y con el tipo que piden, RET/RET_BYTES_FROM_ENTRY solo en onReturn, etc. Si falla, `why` explica.
bool validateHook(const HookSpec& h, std::string& why);
// validateHook(table[i]) + que (clase, metodo, firma) no aparezca antes en la tabla ("duplicado del gancho N").
bool validateHook(const HookSpec* table, size_t i, std::string& why);

}  // namespace insp
