#!/system/bin/sh
# MECANISMO REAL de ro.debuggable: fijarlo acá, ANTES de que arranque AMS. Es static final (Build.IS_DEBUGGABLE) y AMS
# lo cachea en el arranque, así que un dispositivo que lo necesita se habilita de forma confiable con este módulo. El
# toggle transitorio del daemon durante el attach es solo un fallback best-effort (puede no surtir efecto en builds
# user). Esto se hace SOLO si existe la bandera: muchos dispositivos (p. ej. el Redmi del sondeo) ya traen
# ro.debuggable=1 y no hay que crear la bandera ni tocar nada.
MODDIR=${0%/*}
[ -f "$MODDIR/debuggable" ] && resetprop ro.debuggable 1
