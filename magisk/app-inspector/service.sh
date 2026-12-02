#!/system/bin/sh
# late_start service (root): espera el arranque y que el Inspector esté instalado, luego mantiene inspectord vivo.
LOG=/data/local/tmp/inspectord/log
mkdir -p /data/local/tmp/inspectord

# Esperar a que el sistema termine de arrancar.
while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 1; done
# Esperar a que el APK del Inspector esté instalado (puede llegar después del primer arranque).
until pm path com.lordmacu.inspector >/dev/null 2>&1; do sleep 2; done

# Relanzar si muere (espera 10 s entre intentos). setsid: el daemon sobrevive a la sesión que lo arrancó.
(
  while true; do
    CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) setsid app_process /system/bin \
      com.lordmacu.inspector.daemon.InspectorDaemon >>"$LOG" 2>&1
    sleep 10
  done
) &
