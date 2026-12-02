#!/system/bin/sh
# Antes de que arranque AMS: ro.debuggable es static final (Build.IS_DEBUGGABLE) y AMS lo cachea, así que si el
# dispositivo lo necesita hay que fijarlo acá y NO con resetprop transitorio en el attach. Solo si existe la bandera:
# muchos dispositivos (p. ej. el Redmi del sondeo) ya traen ro.debuggable=1 y no hace falta tocar nada.
MODDIR=${0%/*}
[ -f "$MODDIR/debuggable" ] && resetprop ro.debuggable 1
