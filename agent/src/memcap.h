#pragma once

namespace insp {

// Captura de claro de un cliente HTTP NATIVO que cifra en su propia lib (p. ej. Cronet/BoringSSL sin simbolos, donde
// el gancho de SSL_read/SSL_write no llega): engancha por GOT (acotado al modulo `memcap=<modulo>`) las copias de libc
// memcpy/memmove/__memcpy_chk de ESE modulo, y los buffers que parecen HTTP en claro los mete en la MISMA tuberia de
// `net` que la captura TLS. Idempotente y best-effort: se reintenta tras cada carga de librerias, como sslHookTry.
// Devuelve true cuando memcpy y memmove quedaron enganchados. `module` = subcadena del path del .so (p. ej.
// "libapp2_.so"); vacio/null = no hace nada y devuelve true. Solo lo llama agent.cpp cuando la opcion memcap= esta puesta.
bool memCapTry(const char* module);

}  // namespace insp
