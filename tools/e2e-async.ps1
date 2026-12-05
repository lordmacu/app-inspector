# E2E Task 1 (fase 6): ganchos de traspaso entre hilos (async.*), activos solo con captura. Lanza la fixture con el agente
# (CheckJNI encendido) y corre el escenario `analysis` (auto=true) tres veces, cada una con su conexion de `ctl dump`:
#   1) dump con traza (START): async.thread.start de fx-hilo + async.thread.begin con el mismo hash en otro hilo;
#      async.exec.post/run con el mismo Runnable en hilos distintos; async.msg.post en main y su async.msg.run en fx-handler.
#   2) dump --no-trace (sin START; la desconexion de 1 apago la captura): ninguna linea HOOK async.* (HOOK_DEF si).
#   3) dump con traza otra vez: los async.* reaparecen sin duplicarse (un solo post/run por objeto del escenario).
# shortcut: start/stop/start va en tres conexiones (STOP = la desconexion; mismo setCapture(false) que CMD_STOP) porque
# InspectorCtl no manda STOP a mitad de un dump; si hace falta en una sola, agregarle un modo de pasos.
# Uso: tools\e2e-async.ps1 [-Serial <serie>]  (sin -Serial: presta inspector_2 con emu.ps1) [-Build] [-KeepDevice]
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
$res = [ordered]@{}
$appPid = ''
$leased = $false
$checkjniWas = ''

function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }

# Un dump en segundo plano + una corrida del escenario analysis; devuelve las lineas del dump.
function DumpRun([string]$tag, [string]$dumpArgs, [int]$secs) {
    $f = "$env:TEMP\e2e-async-$Serial-$tag.txt"
    $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + "dump $appPid $secs $dumpArgs"
    $p = Start-Process -FilePath $adb -ArgumentList "-s $Serial shell `"su 0 sh -c '$inner'`"" -RedirectStandardOutput $f -NoNewWindow -PassThru
    Start-Sleep -Seconds 3
    $before = @(((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") -split "`n" | Where-Object { $_ -match 'analysis-done' }).Count
    # CLEAR_TOP|SINGLE_TOP: cierra la AnalisisActivity de la corrida anterior y el Intent entra por onNewIntent (auto=true: toca solo).
    Sh "am start -f 0x24000000 -n $pkg/.MainActivity --es scenario analysis --ez auto true" | Out-Null
    $done = $false
    for ($i = 0; $i -lt 60 -and -not $done; $i++) {
        Start-Sleep -Milliseconds 500
        $done = @(((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") -split "`n" | Where-Object { $_ -match 'analysis-done' }).Count -gt $before
    }
    $res["[$tag] escenario analysis terminado (analysis-done)"] = $done
    if (-not $p.WaitForExit(($secs + 30) * 1000)) { $p.Kill() }
    return @([IO.File]::ReadAllText($f, [Text.Encoding]::UTF8) -split "`r?`n")
}

# Formato estable de dump: HOOK <-|-> nombre [hilo] obj=<hex> v1, v2
$hookRx = '^HOOK (->|<-) (async\.[a-z.]+) \[([^\]]*)\] obj=([0-9a-f]+) ?(.*)$'
function AsyncHooks($lines) {
    foreach ($l in $lines) {
        if ($l -match $hookRx) { [pscustomobject]@{ Phase = $Matches[1]; Name = $Matches[2]; Thread = $Matches[3]; Obj = $Matches[4]; Vals = $Matches[5]; Line = $l } }
    }
}
function First([string]$vals) { return ($vals -split ', ')[0] }

# Las tres comprobaciones del escenario sobre los HOOK async de un dump; devuelve los objetos traspasados.
function CheckPairs([string]$tag, $h) {
    $starts = @($h | Where-Object { $_.Name -eq 'async.thread.start' -and $_.Vals -match '"fx-hilo"' })
    $begin = $null
    foreach ($s in $starts) {
        $hash = (First $s.Vals) -replace '^Thread@', ''
        $begin = @($h | Where-Object { $_.Name -eq 'async.thread.begin' -and $_.Obj -eq $hash -and $_.Thread -ne $s.Thread }) | Select-Object -First 1
        if ($begin) { break }
    }
    $res["[$tag] async.thread.start fx-hilo + async.thread.begin con el mismo #obj en otro hilo"] = ($null -ne $begin)
    $pair = $null
    foreach ($p in @($h | Where-Object { $_.Name -eq 'async.exec.post' })) {
        $pair = @($h | Where-Object { $_.Name -eq 'async.exec.run' -and (First $_.Vals) -eq (First $p.Vals) -and $_.Thread -ne $p.Thread }) | Select-Object -First 1
        if ($pair) { break }
    }
    $res["[$tag] async.exec.post y async.exec.run con el mismo Runnable en hilos distintos"] = ($null -ne $pair)
    $runs = @($h | Where-Object { $_.Name -eq 'async.msg.run' -and $_.Phase -eq '->' -and $_.Thread -eq 'fx-handler' })
    $msg = $null
    foreach ($r in $runs) {
        $msg = @($h | Where-Object { $_.Name -eq 'async.msg.post' -and $_.Thread -eq 'main' -and (First $_.Vals) -eq (First $r.Vals) }) | Select-Object -First 1
        if ($msg) { break }
    }
    $res["[$tag] async.msg.post en main y su async.msg.run en fx-handler"] = ($null -ne $msg)
    $task = if ($pair) { First $pair.Vals } else { '' }
    return [pscustomobject]@{
        Starts = $starts.Count; FxRuns = $runs.Count
        ExecPosts = @($h | Where-Object { $_.Name -eq 'async.exec.post' -and (First $_.Vals) -eq $task }).Count
        ExecRuns = @($h | Where-Object { $_.Name -eq 'async.exec.run' -and (First $_.Vals) -eq $task }).Count
        Begins = @($h | Where-Object { $_.Name -eq 'async.thread.begin' -and $_.Thread -eq 'fx-hilo' }).Count
    }
}

try {
    if (-not $Serial) {
        $o = @(& "$PSScriptRoot\emu.ps1" up -Avd inspector_2 -Owner "e2e-async-$PID")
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

    & "$PSScriptRoot\start-daemon.ps1" -Serial $Serial -Force
    $res['inspectord reiniciado'] = ($LASTEXITCODE -eq 0)

    # La allowlist va DESPUES de reiniciar el daemon (en un emulador compartido otro proceso la puede reescribir).
    $uid = (Sh "su 0 stat -c %u /data/data/$insp").Trim()
    if ($uid -notmatch '^\d+$') { throw "uid inesperado: $uid" }
    $lines = @((Sh "su 0 cat $allow") -split "`r?`n" | Where-Object { $_.Trim() -ne '' -and $_ -notmatch 'No such file' })
    if ($lines -notcontains $pkg) { $lines += $pkg }
    $tmp = "$env:TEMP\enabled-apps-$Serial.txt"
    [IO.File]::WriteAllText($tmp, (($lines -join "`n") + "`n"))
    & $adb -s $Serial push $tmp /data/local/tmp/enabled-apps.txt | Out-Null
    Sh "su 0 mkdir -p /data/data/$insp/files; su 0 cp /data/local/tmp/enabled-apps.txt $allow; su 0 chown ${uid}:${uid} /data/data/$insp/files $allow; su 0 restorecon -R /data/data/$insp/files" | Out-Null
    $res['Allowlist con la fixture'] = ((Sh "su 0 cat $allow") -split "`r?`n" -contains $pkg)

    # CheckJNI para el proceso nuevo (wrap lee la propiedad al arrancar); se restaura en el finally.
    $checkjniWas = (Sh 'getprop dalvik.vm.checkjni').Trim()
    Sh 'su 0 setprop dalvik.vm.checkjni true' | Out-Null
    Sh "am force-stop $pkg" | Out-Null
    & $adb -s $Serial logcat -c | Out-Null
    $out = (& "$PSScriptRoot\ctl.ps1" launch $pkg) -join "`n"
    Write-Host "ctl launch -> $out"
    if ($out -match '^ok (\d+)') { $appPid = $Matches[1] }
    $res['ctl launch -> ok <pid>'] = ($appPid -ne '')
    if (-not $appPid) { throw 'no se pudo lanzar la fixture con el agente' }
    $up = $false
    for ($i = 0; $i -lt 180 -and -not $up; $i++) {
        Start-Sleep -Milliseconds 500
        $up = ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") -match 'result='
    }
    $res['la fixture arranco (result=)'] = $up
    $res['CheckJNI encendido en el proceso'] = ((& $adb -s $Serial logcat -d) -join "`n") -match "\b$appPid\b.*(CheckJNI is on|Late-enabling -Xcheck:jni)"

    # 1) START: los tres traspasos del escenario.
    $d1 = DumpRun 'start' '--include com.lordmacu.fixture.' 15
    $h1 = @(AsyncHooks $d1)
    Write-Host "--- [start] $($h1.Count) HOOK async ---"
    $h1 | Where-Object { $_.Line -match 'fx-|main\] obj=0 Message|exec\.' } | Select-Object -First 40 | ForEach-Object { Write-Host $_.Line }
    $c1 = CheckPairs 'start' $h1

    # 2) STOP (la desconexion apago la captura): --no-trace no manda START.
    $d2 = DumpRun 'stop' '--no-trace' 10
    $h2 = @(AsyncHooks $d2)
    $res['[stop] ninguna linea HOOK async.* con --no-trace'] = ($h2.Count -eq 0)
    if ($h2.Count) { $h2 | Select-Object -First 10 | ForEach-Object { Write-Host "(sobra) $($_.Line)" } }
    $res['[stop] los HOOK_DEF async siguen saliendo'] = (@($d2 | Where-Object { $_ -match '^HOOK_DEF \d+ \[async\] async\.' }).Count -gt 0)

    # 3) START otra vez: reaparecen y sin duplicarse.
    $d3 = DumpRun 'restart' '--include com.lordmacu.fixture.' 15
    $h3 = @(AsyncHooks $d3)
    $c3 = CheckPairs 'restart' $h3
    $res["[restart] un solo async.thread.start de fx-hilo (hay $($c3.Starts))"] = ($c3.Starts -eq 1)
    $res["[restart] un solo async.msg.run en fx-handler (hay $($c3.FxRuns))"] = ($c3.FxRuns -eq 1)
    $res["[restart] un solo async.exec.post/run del FutureTask (hay $($c3.ExecPosts)/$($c3.ExecRuns))"] = ($c3.ExecPosts -eq 1 -and $c3.ExecRuns -eq 1)
    $res["[restart] un solo async.thread.begin en fx-hilo (hay $($c3.Begins))"] = ($c3.Begins -eq 1)
    # Un breakpoint doble daria dos lineas seguidas identicas del mismo hilo. Solo objetos de un solo uso: los Message vienen
    # de un pool (Message.obtain) y se reciclan, y un Runnable cualquiera puede re-ejecutarse (el TaskRunner de OkHttp del
    # MockWebServer de la fixture manda su mismo Runnable al executor cada vez que pide hilo: con un hilo libre reutilizado
    # salen dos exec.post identicos seguidos en fx-red). Un FutureTask corre una sola vez y un Thread arranca una sola vez.
    $dup = 0
    $byThread = @{}
    foreach ($x in @($h3 | Where-Object { $_.Name -like 'async.thread.*' -or ($_.Name -like 'async.exec.*' -and $_.Vals -match '(^|, )FutureTask@') })) {
        if ($byThread[$x.Thread] -eq $x.Line) { $dup++; Write-Host "repetida seguida en [$($x.Thread)]: $($x.Line)" }
        $byThread[$x.Thread] = $x.Line
    }
    $res["[restart] sin HOOK async.exec/thread repetidos seguidos en un hilo (hay $dup)"] = ($dup -eq 0)

    $alive = (Sh "pidof $pkg").Trim()
    $res['Fixture sigue viva (mismo pid)'] = (($alive -split '\s+') -contains $appPid)
    $res["wrap.$pkg vacio"] = ((Sh "getprop wrap.$pkg").Trim() -eq '')
    $all = (& $adb -s $Serial logcat -d) -join "`n"
    $fatal = ($all -match "Process: $([regex]::Escape($pkg)), PID: $appPid\b") -or ($all -match "Fatal signal .* pid $appPid \(")
    $res['Sin FATAL EXCEPTION ni Fatal signal del pid'] = (-not $fatal)
    $res['Sin errores de CheckJNI (JNI DETECTED ERROR)'] = (-not ($all -match "JNI DETECTED ERROR"))
    foreach ($m in [regex]::Matches($all, 'inspector\s*:\s*(gancho \d+ async\.[^\r\n]*|categoria async[^\r\n]*|descartes:[^\r\n]*)')) { Write-Host "(agente) $($m.Value)" }
} catch {
    $res['sin errores del script'] = $false
    Write-Host $_
} finally {
    if ($Serial -and $checkjniWas -ne $null) { Sh "su 0 setprop dalvik.vm.checkjni '$(if ($checkjniWas) { $checkjniWas } else { 'false' })'" | Out-Null }
    if ($leased -and -not $KeepDevice) { & "$PSScriptRoot\emu.ps1" down -Avd inspector_2 -Owner "e2e-async-$PID" | Out-Host }
}
Write-Host "`n===== RESUMEN e2e-async ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
