# Arranca inspectord como root en el dispositivo (idempotente: no lanza un segundo si @inspectord ya existe).
param([string]$Serial = 'emulator-5556', [switch]$Force)
$ErrorActionPreference = 'Stop'
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"

function Test-Daemon {
    $u = (& $adb -s $Serial shell cat /proc/net/unix) -join "`n"
    return ($u -match '@inspectord\s*$' -or $u -match '@inspectord\r?\n')
}

if ((Test-Daemon) -and -not $Force) { Write-Host 'inspectord ya esta en ejecucion'; exit 0 }
if ($Force) { & $adb -s $Serial shell su 0 pkill -f com.lordmacu.inspector.daemon.InspectorDaemon | Out-Null; Start-Sleep -Seconds 1 }

& $adb -s $Serial shell su 0 mkdir -p /data/local/tmp/inspectord | Out-Null
$inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) setsid app_process /system/bin com.lordmacu.inspector.daemon.InspectorDaemon >/data/local/tmp/inspectord/log 2>&1 &'
& $adb -s $Serial shell "su 0 sh -c '$inner'" | Out-Null
for ($i = 0; $i -lt 20; $i++) {
    Start-Sleep -Milliseconds 500
    if (Test-Daemon) { Write-Host 'inspectord iniciado'; exit 0 }
}
Write-Host 'inspectord NO inicio; revisa /data/local/tmp/inspectord/log'
exit 1
