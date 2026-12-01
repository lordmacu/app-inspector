# Demo Tarea 5: allowlist + inspectord + `ctl launch`; verifica proceso vivo, wrap limpio y log sin excepciones.
param([string]$Pkg = 'com.lordmacu.fixture', [string]$Serial = 'emulator-5556')
$ErrorActionPreference = 'Stop'
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
$env:ANDROID_SERIAL = $Serial
$res = [ordered]@{}
$agentPending = $false

if ($Pkg -notmatch '^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$') { Write-Host "Paquete invalido: $Pkg"; exit 1 }

try {
    $p = (& $adb -s $Serial shell pm path $Pkg) -join ''
    $res["Paquete $Pkg instalado"] = ($p -match 'package:')
} catch { $res["Paquete $Pkg instalado"] = $false }

try {
    $uid = ((& $adb -s $Serial shell su 0 stat -c %u /data/data/$insp) -join '').Trim()
    if ($uid -notmatch '^\d+$') { throw "uid inesperado: $uid" }
    $cur = (& $adb -s $Serial shell su 0 cat $allow) -join "`n"
    $lines = @($cur -split "`r?`n" | Where-Object { $_.Trim() -ne '' -and $_ -notmatch 'No such file' })
    if ($lines -notcontains $Pkg) { $lines += $Pkg }
    $tmp = "$env:TEMP\enabled-apps.txt"
    [IO.File]::WriteAllText($tmp, (($lines -join "`n") + "`n"))
    & $adb -s $Serial push $tmp /data/local/tmp/enabled-apps.txt | Out-Null
    & $adb -s $Serial shell su 0 mkdir -p /data/data/$insp/files | Out-Null
    & $adb -s $Serial shell su 0 cp /data/local/tmp/enabled-apps.txt $allow | Out-Null
    & $adb -s $Serial shell su 0 chown "${uid}:${uid}" /data/data/$insp/files $allow | Out-Null
    & $adb -s $Serial shell su 0 restorecon -R /data/data/$insp/files | Out-Null
    $now = (& $adb -s $Serial shell su 0 cat $allow) -join "`n"
    $res['Paquete en allowlist'] = ($now -split "`r?`n" -contains $Pkg)
} catch { $res['Paquete en allowlist'] = $false; Write-Host $_ }

try {
    & "$PSScriptRoot\start-daemon.ps1" -Serial $Serial
    $res['inspectord en ejecucion'] = ($LASTEXITCODE -eq 0)
} catch { $res['inspectord en ejecucion'] = $false; Write-Host $_ }

try {
    $out = (& "$PSScriptRoot\ctl.ps1" launch $Pkg) -join "`n"
    Write-Host "ctl launch -> $out"
    if ($out -match 'err agent-timeout') { $agentPending = $true; $res['launch (agente aun no implementado, tarea 6)'] = $true }
    else { $res['launch respondio ok <pid>'] = ($out -match '^ok \d+') }
} catch { $res['launch'] = $false; Write-Host $_ }

try {
    $pid1 = ((& $adb -s $Serial shell pidof $Pkg) -join '').Trim()
    $res['Proceso de la app vivo'] = ($pid1 -match '^\d+')
} catch { $res['Proceso de la app vivo'] = $false }

try {
    $w = ((& $adb -s $Serial shell getprop "wrap.$Pkg") -join '').Trim()
    $res["wrap.$Pkg vacio"] = ($w -eq '')
} catch { $res["wrap.$Pkg vacio"] = $false }

try {
    $log = (& $adb -s $Serial shell su 0 cat /data/local/tmp/inspectord/log) -join "`n"
    $res['Log del daemon sin excepciones'] = ($log -notmatch 'Exception|FATAL|Error')
    if ($log.Trim()) { Write-Host "--- log del daemon ---`n$log" }
} catch { $res['Log del daemon sin excepciones'] = $false }

Write-Host "`n===== RESUMEN Tarea 5 ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($agentPending) { Write-Host 'Nota: agente aun no implementado (tarea 6); el agent-timeout es lo esperado.' }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
