# Arranca inspectord como root en el dispositivo (idempotente: no lanza un segundo si @inspectord ya existe).
param([string]$Serial, [switch]$Force)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\device.ps1"
$Serial = Resolve-DeviceSerial $Serial
$adb = Get-AdbPath

function Test-Daemon {
    $u = (& $adb -s $Serial shell cat /proc/net/unix) -join "`n"
    return ($u -match '@inspectord\s*$' -or $u -match '@inspectord\r?\n')
}

# Telefono con el modulo Magisk: service.sh copia la APK a /data/adb/inspectord, verifica su firma y mantiene vivo el
# daemon. Aqui nunca se ejecuta como root la APK de `pm path` ni se lanza un daemon propio (le ganaria el socket sin verificar).
$module = ((Get-DeviceProfile $Serial) -eq 'magisk') -and
    (((Invoke-Root $Serial 'test -f /data/adb/modules/app-inspector/service.sh && echo modulo') -join '') -match 'modulo')
$probeApk = if ($module) { '/data/adb/inspectord/inspector.apk' } else { '$(pm path com.lordmacu.inspector | cut -d: -f2)' }

# El socket solo no basta: tras un `install -r` del Inspector el daemon viejo sigue escuchando hasta su chequeo de
# confianza (<=10 s o la siguiente conexion) y entonces se cierra; un `status` sin respuesta = hay que relanzarlo.
function Test-Responds {
    $o = (Invoke-RootScript $Serial "CLASSPATH=$probeApk app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl status" 'inspector-status.sh') -join "`n"
    # cualquier respuesta del daemon (ok, o `err ocupado` con los 8 cupos tomados) = vivo; uso: = InspectorCtl de antes de
    # `status` (no se puede saber: se da por vivo). Solo un fallo de conexion cuenta como muerto.
    return ($o -match '(?m)^(ok|err (?!no-response)|uso:)')
}
if ($module) {
    if ((Test-Daemon) -and -not $Force -and (Test-Responds)) { Write-Host 'inspectord ya esta en ejecucion'; exit 0 }
    if ($Force -or (Test-Daemon)) { Invoke-Root $Serial 'pkill -f com.lordmacu.inspector.daemon.InspectorDaemon' | Out-Null }
    # service.sh mira el socket cada 10 s y verifica la APK antes de lanzar: hasta ~30 s
    for ($i = 0; $i -lt 30; $i++) { Start-Sleep -Seconds 1; if ((Test-Daemon) -and (Test-Responds)) { Write-Host 'inspectord lanzado por el modulo (APK verificada)'; exit 0 } }
    Write-Host 'el modulo no lanzo inspectord en 30 s; revisa /data/local/tmp/inspectord/log (firma de la APK o cert.sha256)'
    exit 1
}
if ((Test-Daemon) -and -not $Force) {
    if (Test-Responds) { Write-Host 'inspectord ya esta en ejecucion'; exit 0 }
    Write-Host 'inspectord no responde (Inspector reinstalado?): se relanza'
    $Force = $true
}
if ($Force) { Invoke-Root $Serial 'pkill -f com.lordmacu.inspector.daemon.InspectorDaemon' | Out-Null; Start-Sleep -Seconds 1 }

Invoke-Root $Serial 'mkdir -p /data/local/tmp/inspectord' | Out-Null
$inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) setsid app_process /system/bin com.lordmacu.inspector.daemon.InspectorDaemon >/data/local/tmp/inspectord/log 2>&1 &'
# avd: idéntico a antes (su 0 sh -c). magisk: como script temporal (el & y el $(...) rompen con su -c inline).
Invoke-RootScript $Serial $inner 'inspector-start.sh' | Out-Null
for ($i = 0; $i -lt 20; $i++) {
    Start-Sleep -Milliseconds 500
    if (Test-Daemon) { Write-Host 'inspectord iniciado'; exit 0 }
}
Write-Host 'inspectord NO inicio; revisa /data/local/tmp/inspectord/log'
exit 1
