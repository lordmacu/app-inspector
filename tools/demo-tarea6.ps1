# Demo Tarea 6: lanza una app con el agente (--trace), espera su onResume, muestra la traza en vivo N segundos
# y verifica que la app sigue viva, que wrap.<pkg> quedo vacio y que no hubo FATAL del pid.
# Uso: tools\demo-tarea6.ps1 [-Pkg com.lordmacu.fixture] [-Include <prefijo>] [-Seconds 15] [-Serial emulator-5556]
# Sin -Include se usa el preset "app" (todo menos android/java/kotlin/...).
param([string]$Pkg = 'com.lordmacu.fixture', [string]$Include = '', [int]$Seconds = 15, [string]$Serial = 'emulator-5556')
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
$env:ANDROID_SERIAL = $Serial
$res = [ordered]@{}
$appPid = ''

if ($Pkg -notmatch '^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$') { Write-Host "Paquete invalido: $Pkg"; exit 1 }
if ($Include -and $Include -notmatch '^[A-Za-z0-9_.$]+$') { Write-Host "Prefijo invalido: $Include"; exit 1 }

function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }

try {
    $res["Paquete $Pkg instalado"] = ((Sh "pm path $Pkg") -match 'package:')
} catch { $res["Paquete $Pkg instalado"] = $false; Write-Host $_ }

try {
    $uid = (Sh "su 0 stat -c %u /data/data/$insp").Trim()
    if ($uid -notmatch '^\d+$') { throw "uid inesperado: $uid" }
    $cur = Sh "su 0 cat $allow"
    $lines = @($cur -split "`r?`n" | Where-Object { $_.Trim() -ne '' -and $_ -notmatch 'No such file' })
    if ($lines -notcontains $Pkg) { $lines += $Pkg }
    $tmp = "$env:TEMP\enabled-apps.txt"
    [IO.File]::WriteAllText($tmp, (($lines -join "`n") + "`n"))
    & $adb -s $Serial push $tmp /data/local/tmp/enabled-apps.txt | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'adb push fallo' }
    Sh "su 0 mkdir -p /data/data/$insp/files; su 0 cp /data/local/tmp/enabled-apps.txt $allow; su 0 chown ${uid}:${uid} /data/data/$insp/files $allow; su 0 restorecon -R /data/data/$insp/files" | Out-Null
    $res['Paquete en allowlist (lineas previas conservadas)'] = ((Sh "su 0 cat $allow") -split "`r?`n" -contains $Pkg)
} catch { $res['Paquete en allowlist (lineas previas conservadas)'] = $false; Write-Host $_ }

try {
    & "$PSScriptRoot\start-daemon.ps1" -Serial $Serial
    $res['inspectord en ejecucion'] = ($LASTEXITCODE -eq 0)
} catch { $res['inspectord en ejecucion'] = $false; Write-Host $_ }

try {
    & $adb -s $Serial logcat -c | Out-Null
    $sw = [Diagnostics.Stopwatch]::StartNew()
    $launchArgs = @('launch', $Pkg, '--trace')
    if ($Include) { $launchArgs += @('--include', $Include) }  # filtra tambien el backlog de arranque
    $out = (& "$PSScriptRoot\ctl.ps1" @launchArgs) -join "`n"
    Write-Host ("ctl launch -> {0}  ({1:N1} s hasta @inspector.<pid>)" -f $out, $sw.Elapsed.TotalSeconds)
    if ($out -match '^ok (\d+)') { $appPid = $Matches[1] }
    $res['launch --trace -> ok <pid>'] = ($appPid -ne '')
    if ($appPid) {
        # Esperar al onResume (el arranque en modo wrap tarda ~30 s): lo previo sale del backlog del agente.
        $resumed = $false
        while (-not $resumed -and $sw.Elapsed.TotalSeconds -lt 150) {
            Start-Sleep -Seconds 1
            $resumed = ((Sh "logcat -d -b events --pid=$appPid") -match '(am|wm)_on_resume_called')
        }
        Write-Host ("onResume: {0}" -f $(if ($resumed) { '{0:N1} s desde el launch' -f $sw.Elapsed.TotalSeconds } else { 'no visto en 150 s' }))
    }
} catch { $res['launch --trace -> ok <pid>'] = $false; Write-Host $_ }

$trace = New-Object System.Collections.Generic.List[string]
if ($appPid) {
    try {
        $dumpArgs = @('dump', $appPid, "$Seconds")
        if ($Include) { $dumpArgs += @('--include', $Include) }
        Write-Host "--- traza en vivo ($Seconds s, filtro: $(if ($Include) { $Include } else { 'preset app' })) ---"
        & "$PSScriptRoot\ctl.ps1" @dumpArgs | ForEach-Object { Write-Host $_; $trace.Add([string]$_) }
        Write-Host '-----------------------'
    } catch { Write-Host $_ }
}
$calls = @($trace | Where-Object { $_ -match '^\s*(->|<-) ' }).Count
$res["Traza con lineas -> / <- ($calls)"] = ($calls -gt 0)

try {
    $alive = (Sh "pidof $Pkg").Trim()
    $res['App sigue viva (mismo pid)'] = ($appPid -ne '' -and ($alive -split '\s+') -contains $appPid)
} catch { $res['App sigue viva (mismo pid)'] = $false }

try {
    $res["wrap.$Pkg vacio"] = ((Sh "getprop wrap.$Pkg").Trim() -eq '')
} catch { $res["wrap.$Pkg vacio"] = $false }

try {
    $all = (& $adb -s $Serial logcat -d) -join "`n"
    $fatal = ($all -match "Process: $([regex]::Escape($Pkg)), PID: $appPid\b") -or ($all -match "Fatal signal .* pid $appPid \(")
    $res['Sin FATAL EXCEPTION ni Fatal signal del pid'] = ($appPid -ne '' -and -not $fatal)
    foreach ($m in [regex]::Matches($all, 'Fatal signal 31 \(SIGSYS\)[^\r\n]*')) { Write-Host "(info, esperado en modo wrap) hijo SIGSYS: $($m.Value)" }
} catch { $res['Sin FATAL EXCEPTION ni Fatal signal del pid'] = $false }

Write-Host "`n===== RESUMEN Tarea 6 ($Pkg) ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
