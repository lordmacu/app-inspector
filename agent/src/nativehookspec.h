#pragma once
#include <cstdint>
#include <functional>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

namespace insp {

// Piezas PURAS (sin Dobby/JVMTI/android) del enganche nativo arbitrario, con tests en agent_tests.

// true si el modulo cargado en `path` (su dlpi_name = ruta completa) casa con lo que pidio el usuario en `spec`:
//   - sin '/': basename exacto (como siempre; "libcrypto.so" casa cualquier .../libcrypto.so).
//   - con '/': sufijo de la ruta completa ("conscrypt/lib64/libcrypto.so" casa /apex/com.android.conscrypt/lib64/libcrypto.so).
// La ruta es estable entre arranques (a diferencia de 0xADDR), asi que un selector por ruta sirve pre-armado. Puro.
bool moduleMatches(std::string_view path, std::string_view spec);

// true si `path` cuelga de una ruta del sistema (/system, /apex, /vendor, /product, /system_ext). Puro.
bool systemModulePath(std::string_view path);

// moduleMatches para el PRE-ARMADO: un basename suelto con localizacion por offset/patron (offsetLoc) no casa modulos del
// sistema (la libcrypto de zygote aparecia antes que la de la app y se parcheaba la equivocada); con ruta o simbolo, igual. Puro.
bool moduleMatchesPrearm(std::string_view path, std::string_view spec, bool offsetLoc);

constexpr size_t kNhookMaxPattern = 64;   // bytes del patron (1..64)
constexpr uint16_t kNhookMaxDeref = 8192;  // bytes derefeados por registro (tope)
constexpr size_t kDumpCap = 16 * 1024;     // tope del texto completo del volcado de un evento (inline y hw)
constexpr uint8_t kNhookMaxReg = 7;       // registros por defecto (sin --dump) y tope del parser si no se indica otro: x0..x7
constexpr uint8_t kNhookMaxRegHw = 32;  // tope real de inline (DobbyInstrument) y hw: x0..x30, sp=31, pc=32
constexpr uint8_t kNhookRetReg = 0xFF;  // DumpReg centinela del token `ret` (captura-en-retorno hw): no es un registro real;
                                        // marca que el gancho se arma como captura-en-retorno y que se emite el w0 devuelto como `ret`
constexpr size_t kNhookSlots = 8;         // ganchos nativos concurrentes

// Ids de cable de los ganchos nativos; fuera del rango de los dinamicos (0x4000..) y de la tabla fija.
constexpr uint16_t kNativeHookWireBase = 0x6000;

// Id de cable de la ranura `slot` en su armado numero `arm`: cada armado estrena id. El emisor manda los HOOK_DEF nuevos
// delante de lo que sigue en los rings/pend, asi que un HOOK del armado anterior aun en cola llega DESPUES de la definicion
// nueva; con el mismo id el cliente lo atribuia al dump nuevo. (id - base) % kNhookSlots == slot.
// shortcut: el id se repite cada 512 armados de la misma ranura (0x6000..0x6FFF); de sobra para que no quede nada en cola.
inline uint16_t nhookWireId(size_t slot, uint32_t arm) {
  return static_cast<uint16_t>(kNativeHookWireBase + (arm % (0x1000 / kNhookSlots)) * kNhookSlots + slot);
}

// Un registro a volcar: `reg` (x0..x7 inline por defecto; hasta x30/sp/pc en hw), `hops` = saltos encadenados
// (xN->+OFF=>+OFF: cada salto DEREFERENCIA el valor actual (lee w bytes: 8 con `->`, 4 con `=>`) y al puntero leido le
// suma OFF; ese es el nuevo valor; vacio = sin saltos),
// `bytes` = cuantos leer al final en el valor tras el ultimo salto (0 = solo el valor del registro).
struct DumpHop {
  int64_t off;
  uint8_t w;  // ancho del deref: 8 (`->`, puntero nativo) o 4 (`=>`, referencia comprimida de ART, cero-extendida)
};
struct DumpReg {
  uint8_t reg;
  std::vector<DumpHop> hops;
  uint16_t bytes;
  int64_t base = 0;  // `REG+OFF`: el valor arranca en reg + base y LUEGO se aplican los saltos (*(x0+N) = x0+N->+0)
};

// Patron de bytes hexadecimales ("deadbeef" o con espacios "de ad be ef"); 1..64 bytes. false si vacio, impar,
// con un caracter que no es hex, o de mas de 64 bytes. No admite el prefijo "0x".
bool parseHexPattern(std::string_view s, std::vector<uint8_t>& out);

// "x0:32,x1:16" -> [{0,32},{1,16}]; "x0" (sin :n) = solo el valor del registro (bytes 0); "x2->+0x10=>+0:64" = cadena de
// hasta 4 saltos (cada salto lee el valor actual: 8 B con ->, 4 B con =>, y suma OFF) y luego :bytes en el valor final
// (obligatorio y > 0 con saltos). "x0+0xc10->+0:256" = offset base opcional antes de la primera flecha: el valor arranca en
// x0+0xc10 y luego los saltos (= *(u64*)(x0+0xc10)); "x0+16:32" sin flechas lee en x0+16 (:bytes > 0 obligatorio con base).
// Vacio = x0..x7 sin deref.
// false (con el motivo en `err`) si un registro no es x0..x7, un deref pasa de 8192, o la sintaxis no cuadra.
// `maxReg` = mayor registro admitido (kNhookMaxReg = x0..x7; kNhookMaxRegHw acepta xN hasta 30, sp y pc: lo usan inline y hw).
// `maxEvents` (si no es null): recoge un token de opcion `max=N` (decimal, 1..1M) que sube el presupuesto y el ritmo de ESE
// hook (el resto de tokens son registros). 0 = no se pidio -> el llamador usa el tope por defecto.
bool parseDumpSpec(std::string_view s, std::vector<DumpReg>& out, std::string& err, uint8_t maxReg = kNhookMaxReg,
                   uint32_t* maxEvents = nullptr);

// Texto del volcado de un evento ("x0=0x.. x1=0x..=[hex] x2=0x..=[?]"), siempre <= kDumpCap. `regVal(reg, v)` da el valor
// del registro (false = saltarlo); `readMem(addr, out, n)` tiene la firma de safeRead (devuelve cuantos bytes leyo).
// Cada salto de `hops` lee w B en el valor, los cero-extiende y suma OFF; si no se leen w, `=[?]` y no se sigue.
// Presupuesto: primero se reservan los escalares de TODOS los registros (y 12 caracteres de marca por deref); los bytes
// de cada deref salen en orden de lo que sobra. El deref que no cabe se recorta y acaba en `...+N]` (N = bytes omitidos).
std::string formatDump(const std::vector<DumpReg>& spec, const std::function<bool(uint8_t, uint64_t&)>& regVal,
                       const std::function<size_t(uint64_t, uint8_t*, size_t)>& readMem);

// Nombre del HOOK_DEF de un armado: "nhook#<id> <desc>" o, con --dump, "nhook#<id> <desc> [<dumpSpec>]". Puro.
std::string nhookDefName(int id, const std::string& desc, const std::string& dumpSpec);

enum class NhookLocKind : uint8_t { Pattern, Absolute, ModuleOffset, Symbol, InsnPattern };
struct NhookLoc {
  NhookLocKind kind = NhookLocKind::Pattern;
  std::vector<uint8_t> pattern;  // kind == Pattern
  uint64_t value = 0;            // kind == Absolute (direccion) o ModuleOffset (offset)
  std::string symbol;            // kind == Symbol (exportado, .dynsym) o InsnPattern (familia, p. ej. "sha256")
  bool ok = false;
  std::string err;
};

// Localizacion pedida: "0xADDR" = Absolute, "+0xOFF" = ModuleOffset (sobre la base del modulo), "sym:NOMBRE" = Symbol,
// "insn:FAMILIA" = InsnPattern (localizar por patron de instrucciones, familia hoy solo "sha256"); si no, patron de bytes, y
// si no lo es y parece un identificador con algun caracter no hex (SHA256_Init), Symbol.
NhookLoc parseLoc(std::string_view loc);

// true si la palabra de 32 bits (little-endian, ARMv8) es una instruccion de la familia SHA-256: SHA256H / SHA256H2 /
// SHA256SU0 / SHA256SU1 (mascara por instruccion, los Rn/Rd/Rm quedan libres). Puro. El emulador x86_64 usa SHANI (otros
// encodings) y no ejercita esta tabla: se fija en los tests con bytes conocidos.
bool isSha256Insn(uint32_t word);

// Offsets (0-based, alineados a 4) en [buf, buf+n) donde EMPIEZA una rutina que contiene un bloque de la familia `family`
// (hoy "sha256"): una ventana corta (<=16 palabras) con >= 3 instrucciones de la familia, retrocediendo al prologo
// (STP x29,x30 / SUB sp,sp,#N, o el RET anterior si es asm sin frame) para devolver la ENTRADA, no una direccion a mitad de
// funcion (enganchar a mitad corromperia el flujo). Una entrada por rutina. Puro.
std::vector<size_t> findInsnRoutine(const uint8_t* buf, size_t n, std::string_view family);

// true si la palabra es un retorno ARMv8: RET Rn, o RETAA/RETAB (retorno con autenticación de puntero). Puro.
bool isReturnInsn(uint32_t word);

// Offsets (0-based, alineados a 4) de las instrucciones de retorno de la función que empieza en `entryOff`, para poner un
// breakpoint de hardware en cada salida (captura-en-retorno). Escanea hacia delante desde la entrada y corta al llegar al
// prólogo de la función siguiente (tras ver >=1 retorno) o a una ventana/`cap` máximos. Vacío si no hay RET (tail-call puro)
// o entryOff inválido. Puro; heurístico (best-effort) para código stripped. Ver findReturns en nativehookspec.cpp.
// Tope de RET enganchables: 1 entrada + 5 RET = 6 breakpoints hw (el banco ronda 6). El escaneo por defecto busca uno MÁS para que
// hwHookSetReturn detecte el exceso y falle en claro en vez de truncar en silencio.
constexpr size_t kMaxRetHooks = 5;
std::vector<size_t> findReturns(const uint8_t* buf, size_t n, size_t entryOff, size_t cap = kMaxRetHooks + 1);

// Regiones EJECUTABLES ('x') de /proc/self/maps recortadas a la interseccion con `ranges` (rangos [lo,hi) del modulo
// segun dl_iterate_phdr; maps no sirve para emparejar por nombre: una lib dentro del APK aparece como base.apk). Puro.
std::vector<std::pair<uint64_t, uint64_t>> execRegionsInRanges(std::string_view maps,
                                                               const std::vector<std::pair<uint64_t, uint64_t>>& ranges);

// Como execRegionsInRanges pero las regiones LEGIBLES ('r'): el rango del modulo segun dl_iterate_phdr abarca de la primera
// a la ultima PT_LOAD con sus huecos sin mapear; leer el span entero falla por el hueco. Para escanear el .gopclntab (en una
// region r--) hay que ir region a region de las mapeadas de verdad. Puro.
std::vector<std::pair<uint64_t, uint64_t>> readRegionsInRanges(std::string_view maps,
                                                               const std::vector<std::pair<uint64_t, uint64_t>>& ranges);

// Lecturas [lo, len) para escanear el .gopclntab: una por VMA legible, extendida sobre las VMAs ADYACENTES contiguas (hi de
// una == lo de la siguiente, sin hueco) para no cortar una tabla a caballo de una frontera, con tope `cap` por lectura. NO
// descarta ninguna VMA aunque el tramo contiguo pase de `cap` (si no, una tabla en una VMA tardia se perderia). Puro.
std::vector<std::pair<uint64_t, uint64_t>> goScanReads(std::vector<std::pair<uint64_t, uint64_t>> regions, uint64_t cap);

// Offsets de `buf` (0-based) donde empieza el patron. Puro.
std::vector<size_t> findPattern(const uint8_t* buf, size_t n, const uint8_t* pat, size_t plen);

// true si `addr` (de `len` bytes) cae entero en una region ejecutable de /proc/self/maps. Puro.
bool rangeExecutable(std::string_view maps, uint64_t addr, uint64_t len);

// arm64: instrucciones de 4 bytes; enganchar a mitad de una rompe el codigo (SIGILL/SIGSEGV). En x86_64 la longitud
// es variable y no se puede comprobar aqui (1).
#if defined(__aarch64__)
constexpr uint64_t kNhookInsnAlign = 4;
#else
constexpr uint64_t kNhookInsnAlign = 1;
#endif
constexpr uint64_t kNhookPatchBytes = 16;  // lo que DobbyInstrument reescribe como mucho en el inicio del gancho

// "" si `addr` se puede enganchar (alineada y con el tramo que se toca ejecutable: 16 B inline, una instruccion hw);
// si no, el motivo para el usuario. Puro.
std::string nhookAddrProblem(std::string_view maps, uint64_t addr, bool hw, uint64_t align = kNhookInsnAlign);

}  // namespace insp
