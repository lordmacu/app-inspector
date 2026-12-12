#pragma once

namespace insp {

// Oculta de /proc/self/maps (y /proc/<pid|thread-self>/maps y .../task/<tid>/maps) las lineas de libopenjdkjvmti y del
// propio agente, para que un anti-tamper que escanea maps al init (p. ej. libranger (anti-tamper que lee /proc/self/maps))
// no detecte el agente JVMTI. Hook inline de openat (Dobby): al abrir un maps del proceso devuelve un memfd filtrado.
// Idempotente, fail-open (si algo falla, abre el maps real). Instalar lo antes posible (commonInit, en bindApplication,
// antes de Application.onCreate donde el SDK anti-tamper se inicializa). No depende de la traza ni de permisos.
void mapsCloakInstall();

// Complemento scoped a un modulo (p. ej. "ranger"): reescribe por GOT las entradas `open` y `syscall` de ESE modulo, para
// que sus lecturas crudas de maps (no por fopen, que no se puede inline-hookear sin trampolin) tambien reciban el memfd
// filtrado. Lo llama scanThread en bucle hasta que engancha (el modulo carga en Application.onCreate, despues del agente).
// Devuelve true cuando ya engancho (o no hay nada que hacer); false mientras el modulo no este mapeado. No toca Kino: si
// no hay modulo que contenga `module`, no reescribe nada.
bool mapsCloakTry(const char* module);

}  // namespace insp
