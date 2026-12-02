#!/system/bin/sh
# App Inspector solo trae agente arm64/x86_64: abortar en dispositivos de 32 bits.
ABI=$(getprop ro.product.cpu.abi)
case "$ABI" in
  arm64*|x86_64*) ui_print "- ABI soportado: $ABI" ;;
  *) abort "! App Inspector necesita un dispositivo de 64 bits (ABI actual: $ABI)" ;;
esac

# Para encender ro.debuggable en el arranque (solo si el dispositivo lo exige), crear el archivo bandera.
# El usuario lo activa a mano si el sondeo del Redmi prueba que hace falta (ver docs/notes y post-fs-data.sh):
#   touch /data/adb/modules/app-inspector/debuggable
ui_print "- Si el sistema es build 'user' y attach-agent falla, cree el archivo 'debuggable' del modulo."

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/post-fs-data.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
