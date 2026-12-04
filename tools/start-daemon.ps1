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

if ((Test-Daemon) -and -not $Force) { Write-Host 'inspectord ya esta en ejecucion'; exit 0 }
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
