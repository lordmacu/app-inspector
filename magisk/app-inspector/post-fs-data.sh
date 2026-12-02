#!/system/bin/sh
# MECANISMO REAL de ro.debuggable: fijarlo acá, ANTES de que arranque AMS. Es static final (Build.IS_DEBUGGABLE) y AMS
# lo cachea en el arranque, así que un dispositivo que lo necesita se habilita de forma confiable con este módulo. El
# toggle transitorio del daemon durante el attach es solo un fallback best-effort (puede no surtir efecto en builds
# user). Esto se hace SOLO si existe la bandera: muchos dispositivos (p. ej. el Redmi del sondeo) ya traen
# ro.debuggable=1 y no hay que crear la bandera ni tocar nada.
MODDIR=${0%/*}
[ -f "$MODDIR/debuggable" ] && resetprop ro.debuggable 1

# BEST-EFFORT (el daemon NO depende de esto): en MIUI el tipo inspector_file no sobrevive la recarga de política, así
# que el camino primario monta el agente en la carpeta de libs de la app (ver InspectorDaemon.stealthLaunch). Esta
# carpeta queda como alternativa documentada para un dispositivo donde el parche de magiskpolicy sí persista. 0751:
# otros solo atraviesan (x), no listan; los .so quedarían 0644. chcon falla silencioso si el tipo no está en la política.
mkdir -p /data/inspector
chmod 0751 /data/inspector
chcon u:object_r:inspector_file:s0 /data/inspector 2>/dev/null
