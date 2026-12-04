#pragma once

namespace insp {

// Reescribe la entrada GOT del simbolo IMPORTADO `sym` en el primer modulo ya mapeado cuyo path contenga `module`, de
// modo que las llamadas de ESE modulo a `sym` salten a `fake`. No toca el resto del proceso (a diferencia de un inline
// hook de Dobby, que parchea la funcion para todos). Recorre .rela.plt y .rela.dyn (JUMP_SLOT/GLOB_DAT) del modulo y
// hace mprotect del slot antes de escribir. ELF arm64. No deshace: el agente no retira ganchos nativos en vida.
//
// `fake` debe tener la MISMA ABI que `sym` y llamar al original (resuelto aparte con dlsym) para no romper la funcion.
// Si `oldOut` no es null, recibe el valor anterior del primer slot (solo diagnostico; no es fiable como "original" si
// el binding era perezoso). Devuelve cuantos slots reescribio (0 = simbolo no importado por ese modulo, o no mapeado).
int elfGotHook(const char* module, const char* sym, void* fake, void** oldOut = nullptr);

}  // namespace insp
