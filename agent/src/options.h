#pragma once
#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

namespace insp {

// Opciones del -agentpath: "uid=<n>;proc=<nombre>;trace=0|1[;exc=0|1|2][;hooks=0|1][;stats=0|1][;inc=p1,p2][;cfg=<ruta>]". Claves
// desconocidas se ignoran.
struct Options {
  int uid = -1;  // -1 = falta o invalida: el agente no se activa
  std::string process;
  bool traceFromStart = false;
  // Eventos de excepciones (events.cpp): 0 = ninguno, 1 = solo exception.throw, 2 = throw + catch. Opcion `exc=`.
  // Por defecto 1: el benchmark (bench-exceptions.ps1, 100k throw/catch) midio exc=2 en 2.4x el tiempo de exc=1 (ver informe).
  int exc = 1;
  // Medicion (tools/bench-kino.ps1; el daemon no las manda): hooks=0 no arma ningun gancho ni eventos (agente "pelado");
  // stats=1 cuenta disparos y tiempo por gancho y lo resume en el log cada segundo (desde el hilo emisor).
  bool hooks = true;
  bool stats = false;
  // Captura TLS nativa (sslhook.h): engancha SSL_read/SSL_write y vuelca el claro a logcat. Opcion `nativetls=1`; apagada por defecto.
  bool nativeTls = false;
  // Auto-habilita WebView.setWebContentsDebugging en el hilo UI de este proceso (CDP sin que la app lo haga). Opcion `webviewdbg=1`.
  bool webviewDbg = false;
  // Captura de claro por GOT (memcap.h): engancha memcpy/memmove de ESTE modulo y manda a `net` los buffers que
  // parecen HTTP. Para clientes nativos que cifran en su propia lib sin exportar SSL_*. Vacio = apagado. Opcion `memcap=<modulo>`.
  std::string memCapModule;
  // Prefijos con puntos desde el launch; vacio = preset "app". El daemon solo recibe include: el filtro de arranque
  // es include + exclusiones del preset (gana el prefijo mas largo); los exclude del usuario llegan al conectar
  // el Inspector, con CMD_FILTERS (ver docs/protocol.md).
  std::vector<std::string> include;
  // Archivo de arranque (launchcfg.h) que copio inspectord; vacio = sin archivo. La ruta no lleva ';'.
  std::string cfgPath;
  // Incluir el hilo principal (UI) en la traza: opcion `main=1`. Por defecto no (trazarlo satura la UI y dispara ANR).
  bool traceMain = false;
};

// En Linux el tid del hilo principal == pid.
inline bool shouldSkipThread(bool traceMain, uint32_t tid, uint32_t pid) { return !traceMain && tid == pid; }

Options parseOptions(std::string_view s);

}  // namespace insp
