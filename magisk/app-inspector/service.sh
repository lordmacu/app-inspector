#!/system/bin/sh
# late_start service (root): espera el arranque y que el Inspector esté instalado, luego mantiene inspectord vivo.
# Confianza: el daemon corre como root, así que NUNCA se ejecuta desde la ruta de `pm path`. Se copia el APK a un
# directorio privado de root, se verifica que su certificado de firma sea el del módulo (cert.sha256, fijado al
# construir el módulo) y se ejecuta la copia verificada.
MODDIR=${0%/*}
PRIV=/data/adb/inspectord
APKCOPY=$PRIV/inspector.apk
LOGDIR=/data/local/tmp/inspectord
LOG=$LOGDIR/log

# Directorio del log: sin symlinks (los puede plantar shell), dueño root, 700; antes de truncar nada.
[ -L "$LOGDIR" ] && rm -f "$LOGDIR"
mkdir -p "$LOGDIR" && chown 0:0 "$LOGDIR" && chmod 700 "$LOGDIR"
[ -L "$LOG" ] && rm -f "$LOG"
mkdir -p "$PRIV" && chown 0:0 "$PRIV" && chmod 700 "$PRIV"

# Esperar a que el sistema termine de arrancar.
while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 1; done
# Esperar a que el APK del Inspector esté instalado (puede llegar después del primer arranque).
until pm path com.lordmacu.inspector >/dev/null 2>&1; do sleep 2; done

# Relanzar si muere (espera 10 s entre intentos). setsid: el daemon sobrevive a la sesión que lo arrancó.
# Si ya hay un @inspectord (p. ej. lo arrancó start-daemon.ps1) no lanzar otro: solo esperar. El log se rota (log.1) en
# cada (re)arranque para no crecer sin fin cuando un intento falla con el socket ya tomado.
(
  while true; do
    if grep -q '@inspectord' /proc/net/unix 2>/dev/null; then sleep 10; continue; fi
    # Cada vuelta re-valida el directorio (shell puede plantar un symlink después del arranque) y rota el log en vez de
    # truncarlo: así la salida del fallo anterior sobrevive (log.1) a los 10 s de espera.
    [ -L "$LOGDIR" ] && rm -f "$LOGDIR"
    mkdir -p "$LOGDIR" && chown 0:0 "$LOGDIR" && chmod 700 "$LOGDIR"
    [ -L "$LOG" ] && rm -f "$LOG"
    mv -f "$LOG" "$LOG.1" 2>/dev/null
    SRC=$(pm path com.lordmacu.inspector | head -n1 | cut -d: -f2)
    if [ -n "$SRC" ] && cp "$SRC" "$APKCOPY.new" && chmod 600 "$APKCOPY.new" && mv -f "$APKCOPY.new" "$APKCOPY" &&
       CLASSPATH=$MODDIR/verifier.apk app_process / com.lordmacu.inspector.daemon.ApkCert "$APKCOPY" "$(cat "$MODDIR/cert.sha256")" >>"$LOG" 2>&1; then
      CLASSPATH=$APKCOPY setsid app_process /system/bin com.lordmacu.inspector.daemon.InspectorDaemon >>"$LOG" 2>&1
    else
      echo "inspectord NO arranca: el APK instalado no tiene la firma esperada (o falta cert.sha256/verifier.apk). Reconstruye e instala el módulo con la llave actual." >>"$LOG"
    fi
    sleep 10
  done
) &
