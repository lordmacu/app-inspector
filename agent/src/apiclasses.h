#pragma once
#include <string>
#include <utility>
#include <vector>

namespace insp {

// Access flags (JVM), en crudo igual que hooks.cpp. Un método no armable por breakpoint si trae alguno de estos.
constexpr int ACC_PUBLIC = 0x0001, ACC_BRIDGE = 0x0040, ACC_NATIVE = 0x0100, ACC_ABSTRACT = 0x0400, ACC_SYNTHETIC = 0x1000;
constexpr int ACC_UNARMABLE = ACC_NATIVE | ACC_ABSTRACT | ACC_BRIDGE | ACC_SYNTHETIC;

// Modos de enumeración de clases.
enum ClassMode { MODE_IMPLEMENTS = 0, MODE_RETURNS = 1 };

// Qué enumerar: un modo, un ámbito, una ventana de paginación por índice de clase.
struct ClassSpec {
  int mode = MODE_IMPLEMENTS;
  std::string name;    // interfaz (MODE_IMPLEMENTS), p. ej. "okhttp3.Interceptor"
  std::string retSig;  // retorno JNI (MODE_RETURNS), p. ej. "[B"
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
};

// true si el método es armable por breakpoint (no nativo/abstracto/bridge/sintético).
bool armable(int modifiers);

// true si la firma JNI de método jniSig declara el retorno want (p. ej. "[B"): casa el tramo tras el ')'.
bool returnMatches(const std::string& jniSig, const std::string& want);

}  // namespace insp
