#pragma once

namespace insp {

// Engancha SSL_read/SSL_write (BoringSSL, via inline-hook Dobby) y vuelca el texto en claro a logcat. Best-effort: si
// falta el simbolo o el hook falla, lo loguea y sigue. Solo se llama con nativetls=1. Idempotente.
void sslHookInstall();

}  // namespace insp
