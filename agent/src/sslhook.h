#pragma once

namespace insp {

// Engancha SSL_read/SSL_write (BoringSSL, via inline-hook Dobby) y vuelca el texto en claro a logcat. Cada simbolo se
// engancha UNA vez; si aun no hay libssl/libcrypto mapeada, no hace nada. Idempotente y best-effort: se reintenta tras
// cada escaneo de librerias. Devuelve true cuando ambos estan enganchados. Solo se llama con nativetls=1.
bool sslHookTry();

// true si SSL_read y SSL_write quedaron enganchados en el libssl que usa la Conscrypt de PLATAFORMA (mismo directorio
// que libjavacrypto: apex en Android 10+, /system antes): entonces sus tls.*/engine.* repiten lo de tls.native.*.
// Se decide una vez (barato despues); false mientras falte algo.
bool sslHookCoversConscrypt();

}  // namespace insp
