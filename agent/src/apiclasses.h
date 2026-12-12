#pragma once
#include <jni.h>

#include <cstdint>
#include <string>
#include <utility>
#include <vector>

#include "jvmti.h"

namespace insp {

struct MemCmd;  // en memwire.h

// Access flags (JVM), en crudo igual que hooks.cpp. Un método no armable por breakpoint si trae alguno de estos.
constexpr int ACC_PUBLIC = 0x0001, ACC_BRIDGE = 0x0040, ACC_NATIVE = 0x0100, ACC_ABSTRACT = 0x0400, ACC_SYNTHETIC = 0x1000;
constexpr int ACC_UNARMABLE = ACC_NATIVE | ACC_ABSTRACT | ACC_BRIDGE | ACC_SYNTHETIC;

// Modos de enumeración de clases.
enum ClassMode { MODE_IMPLEMENTS = 0, MODE_RETURNS = 1, MODE_ASSIGNABLE = 2, MODE_DECLARES = 3 };

// Modo 4 (CAP_CLASSES_ANNOTATIONS): clases del loader de la app con alguna anotación (clase/método/campo/parámetro) cuyo tipo
// contiene el filtro (spec.name; "*" = cualquiera). Por reflexión JNI: solo ve retención RUNTIME; ART resuelve los valores de las anotaciones de TODAS las clases al leerlas (un enum/Class inicializa su tipo: corre su <clinit>; verificado en e2e).
// La página es un prefijo contiguo y se corta en la primera coincidencia que no cabe (total = coincidencias hasta ahí, no hasta el final).
constexpr int MODE_ANNOTATED = 4;

// Modo 5 (CAP_CLASSES_ALL): todas las clases del loader de la app (inApp forzado), cada una con TODOS sus métodos {nombre, descriptor JNI}.
// Sin filtro ni nombre: volcado para descubrir en apps packeadas (las clases reales solo existen tras descifrar). Pagina por índice como los demás.
constexpr int MODE_ALL = 5;

// Modo 6: clases cargadas cuyo nombre con puntos contiene spec.name (subcadena). VM-wide (GetLoadedClasses), NO exige inApp: así ve
// las clases de classloaders hijos (dex descifrados en memoria, InMemoryDexClassLoader) que `inApp` descartaría. Base (sig/super/interfaces, sin métodos).
constexpr int MODE_NAME = 6;

// Una anotación que casó: kind 0 clase, 1 método, 2 campo, 3 parámetro; member según annMember; text = toString recortado.
struct AnnHit {
  uint8_t kind;
  std::string member;
  std::string text;
};

// Tipo de anotación en su toString ("@pkg.Tipo(valores)" -> "pkg.Tipo"); "" si no empieza por '@'.
std::string annType(const std::string& text);
// true si el tipo de la anotación contiene filter ("*" = cualquiera). Solo el nombre del tipo, no los valores.
bool annMatches(const std::string& text, const std::string& filter);
// true si sig es una clase (L...;) cuyo nombre con puntos contiene q (subcadena, sensible a mayúsculas). MODE_NAME.
bool nameMatches(const std::string& sig, const std::string& q);
// true si el nombre con puntos [d] empieza por un prefijo de framework o librería grande (androidx., com.google., kotlin., org., anet.…).
bool libPrefixed(const std::string& d);
// true si la clase sig cae bajo libPrefixed y NO es de [ownPkg] (el paquete de la app): se excluye del barrido por nombre.
bool libExcluded(const std::string& sig, const std::string& ownPkg = "");
// Recorta a max bytes sin partir un carácter UTF-8.
std::string clipText(const std::string& s, size_t max = 256);
// "" (clase) | "nombre(sig)" (método; sig = descriptor completo) | "nombre:tipo" (campo) | "nombre(sig)#i" (parámetro i).
std::string annMember(int kind, const std::string& name, const std::string& sig, int idx);

// Largo del JSON escapado de s (peor caso) y de una anotación serializada; presupuesto de página sobre lo serializado.
size_t jsonLen(const std::string& s);
size_t annBytes(const AnnHit& a);
// Cursor (--from) al vencer el plazo: conserva el de la primera coincidencia omitida por tamaño si ya la hubo.
int timeoutCursor(bool alreadyTruncated, int scannedTo, int i);

// Qué enumerar: un modo, un ámbito, una ventana de paginación por índice de clase.
struct ClassSpec {
  int mode = MODE_IMPLEMENTS;
  std::string name;    // interfaz (MODE_IMPLEMENTS), p. ej. "okhttp3.Interceptor"
  std::string retSig;  // retorno JNI (MODE_RETURNS), p. ej. "[B"; nombre de metodo exacto (MODE_DECLARES)
  bool inApp = false;  // limitar al classloader de la app
  int from = 0;        // índice de clase donde empezar (paginación)
  int limit = 200;     // cuántas clases devolver como máximo
};

// Una clase que casa: firma JNI, super, interfaces, y los métodos (armables) que casan con su descriptor JNI completo.
struct ClassHit {
  std::string sig;
  std::string super;
  std::vector<std::string> interfaces;
  std::vector<std::pair<std::string, std::string>> methods;  // {nombre, descriptor}
  std::vector<AnnHit> anns;                                   // solo en MODE_ANNOTATED
};


// Aviso kind 6 de fallos de reflexion en una clase, y si la clase se devuelve (confirmada, incompleta por plazo o con fallos).
AnnHit reflectErrorMarker(int n);
bool annKeep(bool confirmed, bool partial, int reflectErrors);
// Recorta un hit hasta hitBytes <= max declarando lo quitado en una entrada kind 4; true si recortó.
bool clipHit(ClassHit& h, size_t max);
// Modo anotado: ¿entra el hit en la página? La primera siempre; luego solo si cabe entera (la página es un prefijo contiguo).
bool admitAnnotated(size_t bytes, size_t hitBytesFull, bool pageEmpty, size_t budget);

// Tamaño estimado del JSON de un hit (para el presupuesto de la página).
size_t hitBytes(const ClassHit& h);

// true si el método es armable por breakpoint (no nativo/abstracto/bridge/sintético).
bool armable(int modifiers);

// true si la firma JNI de método jniSig declara el retorno want (p. ej. "[B"): casa el tramo tras el ')'.
bool returnMatches(const std::string& jniSig, const std::string& want);

// true si el metodo (nombre, descriptor) casa con q segun el modo: 1 = retorno JNI, 3 = nombre exacto (un prefijo no casa).
bool methodMatches(int mode, const std::string& name, const std::string& sig, const std::string& q);

// Candidata para resolver un nombre: firma JNI, access flags y si la define el loader de la app.
struct ClassCand {
  std::string sig;
  int mods;
  bool inApp;
};

// Indice de la candidata para `dotted` (o -1). Exacta primero (prefiere la del loader de la app); si no, sufijo del nombre simple
// (con onlyIface solo interfaces). Los sufijos se acotan al ambito app si hay alguno; si onlyIface es false (assignable) y quedan
// 2+ firmas distintas -> -1 y ambiguous=true. Con onlyIface el sufijo elige el primero (comportamiento historico de --implements).
int pickClassByName(const std::vector<ClassCand>& cs, const std::string& dotted, bool onlyIface, bool& ambiguous);

// Enumera clases cargadas según spec. `total` = coincidencias en [from, n) (no las previas a from; aunque `out` se corte por limit o
// presupuesto); `out` = hasta spec.limit clases desde spec.from; `scannedTo` = índice hasta donde se recorrió;
// `truncated` = se cortó la lista; `err` (si no es null) recibe el aviso si el nombre es ambiguo. SOLO desde el hilo inspector-mem (hace JNI/JVMTI). Verificado en e2e.
void enumClasses(jvmtiEnv*, JNIEnv*, const ClassSpec&, std::vector<ClassHit>& out, int& total, int& scannedTo, bool& truncated, std::string* err = nullptr,
                  int* nativeSkipped = nullptr);  // nativeSkipped (modo 3): metodos nativos con ese nombre, no armables por breakpoint

// Handler de CMD_CLASSES (0xA4): arma el ClassSpec desde el MemCmd, llama enumClasses y emite MSG_CLASSES.
void classesEnum(jvmtiEnv*, JNIEnv*, const MemCmd&);

}  // namespace insp
