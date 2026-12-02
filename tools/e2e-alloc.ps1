# E2E Task 4 (fase 5): asignaciones muestreadas (ALLOC_START/ALLOC_STOP -> ALLOC_STATS) con InspectorCtl mem.
#  (1) alloc-start every=16 ms=5000 SIN alloc-stop: llega ALLOC_STATS (corte a los 5 s); Burbuja entre 20000/16 x 0,7 y x 1,3,
#      un sitio con Generador.crear y otro con [B. (2) un alloc sin muestreo despues tarda <= 1,2 x su linea base (el evento
#      quedo deshabilitado). (3) ALLOC_STOP de la misma conexion corta antes de maxMs y contesta REPLY_STATUS 0; sin corrida -> 3.
#  -CheckJni: la fixture corre con CheckJNI (setprop dalvik.vm.checkjni true antes del launch); sin JNI DETECTED ERROR, app viva.
# Uso: tools\e2e-alloc.ps1 [-Serial <serie>] [-Build] [-KeepDevice] [-CheckJni]
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice, [switch]$CheckJni)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
$owner = "e2e-alloc-$PID"
$mem = 'Lcom/lordmacu/fixture/mem'
$res = [ordered]@{}
$leased = $false

function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }
function StartCtl([string]$args1, [string]$file) {
    $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + $args1
    return Start-Process -FilePath $adb -ArgumentList "-s $Serial shell `"su 0 sh -c '$inner'`"" -RedirectStandardOutput $file -NoNewWindow -PassThru
}
function Ctl([string]$args1) {
    $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + $args1
    return ((& $adb -s $Serial shell "su 0 sh -c '$inner'") -join "`n")
}
function Log { return ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") }
function WaitLog([string]$pattern, [int]$tries) {
    for ($i = 0; $i -lt $tries; $i++) { if ((Log) -match $pattern) { return $true }; Start-Sleep -Milliseconds 500 }
    return $false
}
function Fire([string]$sc) { Sh "am start -f 0x20000000 -n $pkg/.MainActivity --es scenario $sc" | Out-Null }
# alloc-done ms=N del escenario alloc (limpia logcat antes: cada medida es la suya).
function AllocMs {
    & $adb -s $Serial logcat -c | Out-Null
    Fire 'alloc'
    if (-not (WaitLog 'alloc-done ms=' 60)) { return -1 }
    return [int]([regex]::Match((Log), 'alloc-done ms=(\d+)').Groups[1].Value)
}
function Peek([string]$file) {
    try {
        $fs = [IO.File]::Open($file, 'Open', 'Read', 'ReadWrite')
        try { return (New-Object IO.StreamReader($fs)).ReadToEnd() } finally { $fs.Close() }
    } catch { return '' }
}
function Lines([string]$file) { return @([IO.File]::ReadAllText($file, [Text.Encoding]::UTF8) -split "`r?`n") }
function Has($lines, [string]$pattern) { return (@($lines | Where-Object { $_ -match $pattern }).Count -ge 1) }
function Alive([string]$appPid) { return ((Sh "pidof $pkg").Trim() -split '\s+') -contains $appPid }
function Q([string]$s) { return [regex]::Escape($s) }
# Espera a que el ctl imprima el patron (arranque del muestreo) antes de lanzar la carga.
function WaitOut([string]$file, [string]$pattern, [int]$tries) {
    for ($i = 0; $i -lt $tries; $i++) { if ((Peek $file) -match $pattern) { return $true }; Start-Sleep -Milliseconds 250 }
    return $false
}

try {
    if (-not $Serial) {
        $o = @(& "$PSScriptRoot\emu.ps1" up -Avd kino_phone -Owner $owner)
        $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
        if (-not $Serial) { throw "emu.ps1 up no devolvio un serial: $($o -join ' ')" }
        $leased = $true
    }
    $env:ANDROID_SERIAL = $Serial

    if ($Build) {
        & "$root\gradlew.bat" -p $root :app:assembleDebug :fixture:assembleRelease --console=plain | Out-Null
        $res['Compilar :app debug + fixture release'] = ($LASTEXITCODE -eq 0)
    }
    & $adb -s $Serial install -r "$root\app\build\outputs\apk\debug\app-debug.apk" | Out-Null
    $ok1 = ($LASTEXITCODE -eq 0)
    & $adb -s $Serial install -r "$root\fixture\build\outputs\apk\release\fixture-release.apk" | Out-Null
    $res['Instalar inspector debug y fixture release'] = ($ok1 -and $LASTEXITCODE -eq 0)
    & "$PSScriptRoot\start-daemon.ps1" -Serial $Serial
    $res['inspectord en ejecucion'] = ($LASTEXITCODE -eq 0)
    $uid = (Sh "su 0 stat -c %u /data/data/$insp").Trim()
    if ($uid -notmatch '^\d+$') { throw "uid inesperado: $uid" }
    $lines = @((Sh "su 0 cat $allow") -split "`r?`n" | Where-Object { $_.Trim() -ne '' -and $_ -notmatch 'No such file' })
    if ($lines -notcontains $pkg) { $lines += $pkg }
    $tmp = "$env:TEMP\enabled-apps-$Serial.txt"
    [IO.File]::WriteAllText($tmp, (($lines -join "`n") + "`n"))
    & $adb -s $Serial push $tmp /data/local/tmp/enabled-apps.txt | Out-Null
    Sh "su 0 mkdir -p /data/data/$insp/files; su 0 cp /data/local/tmp/enabled-apps.txt $allow; su 0 chown ${uid}:${uid} /data/data/$insp/files $allow; su 0 restorecon -R /data/data/$insp/files" | Out-Null
    $res['Allowlist con la fixture'] = ((Sh "su 0 cat $allow") -split "`r?`n" -contains $pkg)
    foreach ($f in 'alloc-steps.txt', 'alloc-stop-steps.txt', 'alloc-idle-stop-steps.txt') {
        & $adb -s $Serial push "$PSScriptRoot\e2e-data\$f" "/data/local/tmp/fx-$f" | Out-Null
        Sh "chmod 644 /data/local/tmp/fx-$f" | Out-Null
    }

    if ($CheckJni) { Sh "su 0 setprop dalvik.vm.checkjni true" | Out-Null }
    Sh "am force-stop $pkg" | Out-Null
    & $adb -s $Serial logcat -c | Out-Null
    $out = Ctl "launch $pkg --include com.lordmacu.fixture."
    Write-Host "ctl launch -> $out"
    $appPid = if ($out -match '(?m)^ok (\d+)') { $Matches[1] } else { '' }
    $res['ctl launch -> ok <pid>'] = ($appPid -ne '')
    if (-not $appPid) { throw 'no se pudo lanzar la fixture con el agente' }
    $res['la fixture arranco (result=)'] = (WaitLog 'result=' 180)
    if ($CheckJni) { $res['(CheckJNI) CheckJNI is ON en el proceso de la fixture'] = (((& $adb -s $Serial logcat -d "--pid=$appPid") -join "`n") -match 'CheckJNI is ON') }

    $base = AllocMs
    $res["linea base: alloc-done ms=$base"] = ($base -gt 0)

    # ---- (1) corte a los 5 s sin alloc-stop ----
    $fa = "$env:TEMP\e2e-alloc-a-$Serial.txt"
    $p = StartCtl "mem $appPid --steps /data/local/tmp/fx-alloc-steps.txt" $fa
    $started = WaitOut $fa '\[mem\] status 0 .* req=1 ' 80
    $res['(1) alloc-start: REPLY_STATUS 0 al empezar'] = $started
    & $adb -s $Serial logcat -c | Out-Null
    Fire 'alloc'
    if (-not $p.WaitForExit(60000)) { $p.Kill() }
    $la = Lines $fa
    Write-Host "--- mem alloc-steps ---`n$(($la | Select-Object -First 25) -join "`n")`n----------------------"
    $st = @($la | Where-Object { $_ -match '^\[mem\] alloc status=' })
    $res['(1) llega ALLOC_STATS sin alloc-stop'] = ($st.Count -eq 1)
    $res['(1) ALLOC_STATS status 0, cadaN=16 y duracion ~5 s'] = ($st.Count -eq 1 -and $st[0] -match 'status=0 ms=(\d+)\.\d cadaN=16 ' -and [int]$Matches[1] -ge 4500 -and [int]$Matches[1] -le 6500)
    $bur = @($la | Where-Object { $_ -match ('^\[mem\]   ' + (Q "$mem/Burbuja;") + ' objetos=(\d+) ') })
    $n = if ($bur.Count -ge 1 -and $bur[0] -match 'objetos=(\d+) ') { [int]$Matches[1] } else { -1 }
    $lo = 20000 / 16 * 0.7; $hi = 20000 / 16 * 1.3
    $res["(1) Burbuja muestreadas=$n en [$lo, $hi]"] = ($n -ge $lo -and $n -le $hi)
    $res['(1) sitio con Generador.crear'] = Has $la ('^\[mem\]   sitio .* en .*' + (Q "$mem/Generador;") + '\.crear:-?\d+')
    $res['(1) sitio de [B'] = Has $la '^\[mem\]   sitio \[B objetos=\d+ '
    $res['(1) alloc-done de la corrida con muestreo'] = (WaitLog 'alloc-done ms=' 20)
    $res['(1) la fixture sigue viva'] = Alive $appPid

    # ---- (2) el evento quedo deshabilitado: el alloc siguiente no se enlentece ----
    $after = AllocMs
    $res["(2) alloc sin muestreo: $after ms <= 1,2 x $base ms"] = ($after -gt 0 -and $after -le 1.2 * $base)

    # ---- (3) ALLOC_STOP ----
    $fs = "$env:TEMP\e2e-alloc-s-$Serial.txt"
    $p = StartCtl "mem $appPid --steps /data/local/tmp/fx-alloc-stop-steps.txt" $fs
    WaitOut $fs '\[mem\] status 0 .* req=1 ' 80 | Out-Null
    Fire 'alloc'
    if (-not $p.WaitForExit(60000)) { $p.Kill() }
    $ls = Lines $fs
    Write-Host "--- mem alloc-stop-steps ---`n$(($ls | Select-Object -First 12) -join "`n")`n----------------------"
    $res['(3) ALLOC_STOP: ALLOC_STATS status 0 en ~2,5 s (maxMs 30 s)'] = ((Has $ls '^\[mem\] alloc status=0 ms=\d+\.\d ') -and ([int]([regex]::Match(($ls -join "`n"), 'alloc status=0 ms=(\d+)').Groups[1].Value) -lt 10000))
    $res['(3) ALLOC_STOP: REPLY_STATUS 0 (req=3)'] = Has $ls '^\[mem\] status 0 ok .* req=3 '
    $fi = "$env:TEMP\e2e-alloc-i-$Serial.txt"
    $p = StartCtl "mem $appPid --steps /data/local/tmp/fx-alloc-idle-stop-steps.txt" $fi
    if (-not $p.WaitForExit(60000)) { $p.Kill() }
    $res['(3) ALLOC_STOP sin corrida -> status 3'] = Has (Lines $fi) '^\[mem\] status 3 .* req=1 '
    $after2 = AllocMs
    $res["(3) tras STOP: alloc sin muestreo $after2 ms <= 1,2 x $base ms"] = ($after2 -gt 0 -and $after2 -le 1.2 * $base)

    $res['la fixture sigue viva'] = Alive $appPid
    if ($CheckJni) {
        $jni = (& $adb -s $Serial logcat -d "--pid=$appPid") -join "`n"
        $res['(CheckJNI) sin JNI DETECTED ERROR ni abort'] = -not ($jni -match 'JNI DETECTED ERROR|Abort message|Fatal signal')
    }
    $res["wrap.$pkg vacio"] = ((Sh "getprop wrap.$pkg").Trim() -eq '')
    $all = (& $adb -s $Serial logcat -d) -join "`n"
    $res['Sin FATAL EXCEPTION ni Fatal signal de la fixture'] = (-not (($all -match "Process: $([regex]::Escape($pkg)), PID: $appPid\b") -or ($all -match "Fatal signal .* pid $appPid \(")))
} catch {
    $res['sin errores del script'] = $false
    Write-Host $_
} finally {
    if ($CheckJni -and $Serial) { & $adb -s $Serial shell "su 0 setprop dalvik.vm.checkjni false" | Out-Null }
    if ($leased -and -not $KeepDevice) { & "$PSScriptRoot\emu.ps1" down -Avd kino_phone -Owner $owner | Out-Host }
}
Write-Host "`n===== RESUMEN e2e-alloc ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
