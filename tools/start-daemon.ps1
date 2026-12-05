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

# El socket solo no basta: tras un `install -r` del Inspector el daemon viejo sigue escuchando hasta su chequeo de
# confianza (<=10 s o la siguiente conexion) y entonces se cierra; un `status` que no responde ok = hay que relanzarlo.
function Test-Responds {
    $o = (Invoke-RootScript $Serial 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl status' 'inspector-status.sh') -join "`n"
    # cualquier respuesta del daemon (ok, o `err ocupado` con los 8 cupos tomados) = vivo; uso: = InspectorCtl de antes de
    # `status` (no se puede saber: se da por vivo). Solo un fallo de conexion cuenta como muerto.
    return ($o -match '(?m)^(ok|err |uso:)')
}
if ((Test-Daemon) -and -not $Force) {
    if (Test-Responds) { Write-Host 'inspectord ya esta en ejecucion'; exit 0 }
    if ((Get-DeviceProfile $Serial) -eq 'magisk') {
        # Telefono con el modulo: service.sh re-verifica la APK y relanza el daemon; no se le gana el socket con uno sin verificar.
        for ($i = 0; $i -lt 20; $i++) { Start-Sleep -Seconds 1; if ((Test-Daemon) -and (Test-Responds)) { Write-Host 'inspectord relanzado por el modulo'; exit 0 } }
        Write-Host 'inspectord no responde y el modulo no lo relanzo en 20 s; revisa /data/local/tmp/inspectord/log'
        exit 1
    }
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
