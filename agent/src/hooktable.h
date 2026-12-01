#pragma once
#include <cstddef>
#include <cstdint>
#include <initializer_list>
#include <string>
#include <vector>

namespace insp {

// Pasos de extraccion de un gancho. Solo lectura con JNI/JVMTI: nunca se ejecuta codigo Java de la app.
// Indices de argumento: 0-based sobre los parametros de la firma (sin this); -1 = this (solo en FIELD).
enum class StepOp : uint8_t {
  End = 0,
  Arg,                // ARG(i): valor del parametro i (byte[] -> BYTES)
  ArgBytes,           // ARG_BYTES(iArr, iOff, iLen): BYTES arr[off..off+len)
  Ret,                // RET(): valor de retorno (solo en onReturn; byte[] -> BYTES)
  RetBytesFromEntry,  // RET_BYTES_FROM_ENTRY(iArr, iOff): en la entrada se guardan arr y off; en el retorno se emite
                      // BYTES arr[off..off+ret) con el int devuelto como largo (solo en onReturn, metodo que devuelve int)
  Field,              // FIELD(argIdx, "campo", "sig"): campo de instancia del argumento (o de this con -1)
  ThisId,             // THIS_ID(): objId del HOOK = hash de identidad de this (no agrega valor)
  // --- Eventos ligeros (Task 5). Los Entry* solo en onReturn: en la entrada guardan una global ref del argumento. ---
  ConstInt,           // CONST_INT(n): valor int constante (p. ej. la prioridad de Log.i)
  EntryArg,           // ENTRY_ARG(i): en el retorno, el argumento i tal como estaba en la entrada (byte[] -> BYTES)
  EntryArgText,       // ENTRY_ARG_TEXT(i): idem, un Object[] como texto "[a, b]" (String/boxed/clase)
  EntryBytes,         // ENTRY_BYTES(iArr,iOff,iLen): en el retorno, BYTES arr[off..off+len) de la entrada
  ElapsedUs,          // ELAPSED_US(): tiempo entrada -> retorno, emitido como DOUBLE en milisegundos (con decimales)
  IntentExtras,       // INTENT_EXTRAS(i): extras del Intent i como texto "k=v, k=v" (mExtras.mMap.mArray, solo campos)
  EntryThisField,     // ENTRY_THIS_FIELD("a.b"): en el retorno, un campo (con saltos) de this tal como estaba en la entrada
  BufferBytes,        // BUFFER_BYTES(i): bytes restantes (limit - position) de un ByteBuffer o de un ByteBuffer[] (LONG)
  Outcome,            // OUTCOME(): "ok" al retornar; "threw" si el frame salio por excepcion (se emite al descubrirlo)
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
constexpr Step ENTRY_ARG(int i) { return Step{StepOp::EntryArg, static_cast<int8_t>(i), 0, 0, nullptr, nullptr}; }
constexpr Step ENTRY_ARG_TEXT(int i) { return Step{StepOp::EntryArgText, static_cast<int8_t>(i), 0, 0, nullptr, nullptr}; }
constexpr Step ENTRY_BYTES(int iArr, int iOff, int iLen) {
  return Step{StepOp::EntryBytes, static_cast<int8_t>(iArr), static_cast<int8_t>(iOff), static_cast<int8_t>(iLen), nullptr, nullptr};
}
constexpr Step ELAPSED_US() { return Step{StepOp::ElapsedUs, 0, 0, 0, nullptr, nullptr}; }
constexpr Step ENTRY_THIS_FIELD(const char* path) { return Step{StepOp::EntryThisField, 0, 0, 0, path, nullptr}; }
constexpr Step BUFFER_BYTES(int i) { return Step{StepOp::BufferBytes, static_cast<int8_t>(i), 0, 0, nullptr, nullptr}; }
constexpr Step OUTCOME() { return Step{StepOp::Outcome, 0, 0, 0, nullptr, nullptr}; }
constexpr Step INTENT_EXTRAS(int i) { return Step{StepOp::IntentExtras, static_cast<int8_t>(i), 0, 0, nullptr, nullptr}; }

constexpr int kMaxSteps = 8;
// Cantidad maxima de argumentos que un gancho guarda en la entrada para el retorno (Entry*).
constexpr int kMaxEntryRefs = 3;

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

}  // namespace insp
