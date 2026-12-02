# E2E Task 6 (fase 5): captura automatica de objetos (gancho capture: copia profunda acotada en el callback).
#  (0) linea base: la fixture con el agente y SIN captura (otro arranque, mismas condiciones) corre capture-burst -> ms.
#  (1) Review Focus 6: launch con tools/e2e-data/capture.cfg (Sesion.iniciar, this*1,args*3|ret*3), dump en segundo
#      plano y escenario capture -> "[capture] cap.Sesion.iniciar retorno" con valor="tk-7f3a" y sin tk-usado, y la
#      entrada con intentos=0, nombre="ana", rol="admin", "lectura" y "escritura"; despues `mem` find Token -> 0 objetos
#      o solo valor="tk-usado" (la captura ya tenia "tk-7f3a").
#  (2) --hooks-file capture-hooks-depth2.txt (args*2) + capture -> permisos sale como arreglo sin elementos (la
#      especificacion se actualizo en caliente, mismo hookId).
#  (3) Review Focus 7: capture-burst (500 llamadas) con la linea en off (T_off), con la linea por defecto (a: C = 500,
#      O = 0, 500 valores tk-b distintos y 500 retornos; informa (T_all - T_off)/500; T_all <= 3 x base + 150 ms + 2 ms por
#      captura, base = mediana de 3) y con
#      porSeg=20,rafaga=50 (b: C + O = 500, O > 0 visible); app viva.
#  (4) off + capture -> ninguna captura nueva; app viva. (5) bytes=512 -> la entrada sale "(recortada)" y decodifica.
#  Las lineas de (1), (2) y (5) llevan ms=20: con CheckJNI en un emulador cargado, la primera captura (en frio) pasa de los
#      2 ms por disparo y saldria recortada por tiempo (lo que se prueba ahi es el valor, no el tope).
#  -CheckJni (por defecto): setprop dalvik.vm.checkjni true antes de cada launch (la VM del wrap la lee), false al final.
# Uso: tools\e2e-capture.ps1 [-Serial <serie>] (sin -Serial: turno con emu.ps1) [-Build] [-KeepDevice] [-NoCheckJni]
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice, [switch]$NoCheckJni)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
$owner = "e2e-capture-$PID"
$res = [ordered]@{}
$leased = $false
$checkJni = -not $NoCheckJni
$cap = '^\[capture\] cap\.Sesion\.iniciar '

function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }
function Ctl([string]$args1) {
    $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + $args1
    return ((& $adb -s $Serial shell "su 0 sh -c '$inner'") -join "`n")
}
function StartCtl([string]$args1, [string]$file) {
    $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + $args1
    return Start-Process -FilePath $adb -ArgumentList "-s $Serial shell `"su 0 sh -c '$inner'`"" -RedirectStandardOutput $file -NoNewWindow -PassThru
}
function Log { return ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") }
function WaitLog([string]$pattern, [int]$tries) {
    for ($i = 0; $i -lt $tries; $i++) { $l = Log; if ($l -match $pattern) { return $Matches[0] }; Start-Sleep -Milliseconds 500 }
    return $null
}
function Scenario([string]$sc, [string]$done) {
    & $adb -s $Serial logcat -c | Out-Null
    Sh "am start -f 0x20000000 -n $pkg/.MainActivity --es scenario $sc" | Out-Null
    return (WaitLog $done 60)
}
function Lines([string]$file) { return @([IO.File]::ReadAllText($file, [Text.Encoding]::UTF8) -split "`r?`n") }
function Has($lines, [string]$pattern) { return (@($lines | Where-Object { $_ -match $pattern }).Count -ge 1) }
function Alive([string]$appPid) { return ((Sh "pidof $pkg").Trim() -split '\s+') -contains $appPid }
function MaxOmitted($lines) {
    $m = 0
    foreach ($l in $lines) { if ($l -match "$cap.*omitidas=(\d+)") { $m = [Math]::Max($m, [int]$Matches[1]) } }
    return $m
}
# Pone la fixture en la allowlist (otro carril del emulador compartido puede haberla reescrito entre dos lanzamientos).
function Allow {
    $uid = (Sh "su 0 stat -c %u /data/data/$insp").Trim()
    if ($uid -notmatch '^\d+$') { throw "uid inesperado: $uid" }
    $lines = @((Sh "su 0 cat $allow") -split "`r?`n" | Where-Object { $_.Trim() -ne '' -and $_ -notmatch 'No such file' })
    if ($lines -contains $pkg) { return $true }
    $lines += $pkg
    $tmp = "$env:TEMP\enabled-apps-$Serial.txt"
    [IO.File]::WriteAllText($tmp, (($lines -join "`n") + "`n"))
    & $adb -s $Serial push $tmp /data/local/tmp/enabled-apps.txt | Out-Null
    Sh "su 0 mkdir -p /data/data/$insp/files; su 0 cp /data/local/tmp/enabled-apps.txt $allow; su 0 chown ${uid}:${uid} /data/data/$insp/files $allow; su 0 restorecon -R /data/data/$insp/files" | Out-Null
    return ((Sh "su 0 cat $allow") -split "`r?`n" -contains $pkg)
}
function Launch([string]$extra) {
    Allow | Out-Null
    if ($checkJni) { Sh "su 0 setprop dalvik.vm.checkjni true" | Out-Null }
    Sh "am force-stop $pkg" | Out-Null
    & $adb -s $Serial logcat -c | Out-Null
    $out = Ctl "launch $pkg $extra"
    # El servicio del Inspector reescribe enabled-apps.txt desde su DataStore al arrancar (p. ej. tras el install):
    # si piso la allowlist antes que el, se reintenta.
    for ($i = 0; $i -lt 3 -and $out -match 'not-enabled'; $i++) { Start-Sleep -Seconds 3; Allow | Out-Null; $out = Ctl "launch $pkg $extra" }
    Write-Host "ctl launch $extra -> $out"
    $p = if ($out -match '(?m)^ok (\d+)') { $Matches[1] } else { '' }
    if (-not $p) { throw "no se pudo lanzar la fixture con el agente ($extra)" }
    if (-not (WaitLog 'result=' 180)) { throw 'la fixture no arranco' }
    return $p
}
# dump en segundo plano con un escenario en el medio; devuelve las lineas y la marca *-done del escenario.
function DumpWith([string]$appPid, [int]$secs, [string]$hooksFile, [string]$sc, [string]$done, [string]$tag) {
    $f = "$env:TEMP\e2e-capture-$tag-$Serial.txt"
    $hf = if ($hooksFile) { " --hooks-file /data/local/tmp/fx-$hooksFile" } else { '' }
    $p = StartCtl "dump $appPid $secs --no-trace$hf" $f
    Start-Sleep -Seconds 3  # HELLO + HOOKS_ADD
    $d = Scenario $sc $done
    if (-not $p.WaitForExit(($secs + 30) * 1000)) { $p.Kill() }
    $l = Lines $f
    Write-Host "--- dump $tag ($($l.Count) lineas; las [capture] y avisos) ---"
    Write-Host (($l | Where-Object { $_ -match '^\[(capture|hooks|aviso)' } | Select-Object -First 12) -join "`n")
    Write-Host '----------------------'
    return @{ lines = $l; done = $d }
}

try {
    if (-not $Serial) {
        $o = @(& "$PSScriptRoot\emu.ps1" up -Owner $owner)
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
    $res['Allowlist con la fixture'] = (Allow)
    foreach ($f in 'capture.cfg', 'capture-hooks-depth2.txt', 'capture-hooks-default.txt', 'capture-hooks-burst.txt', 'capture-hooks-off.txt', 'capture-hooks-bytes.txt', 'capture-steps.txt') {
        & $adb -s $Serial push "$PSScriptRoot\e2e-data\$f" "/data/local/tmp/fx-$f" | Out-Null
        Sh "chmod 644 /data/local/tmp/fx-$f" | Out-Null
    }

    # ---- (0) linea base: agente sin captura ----
    $basePid = Launch ''
    # mediana de 3 (el emulador es compartido: una sola medida varia mucho)
    $bs = @(1..3 | ForEach-Object { $b = Scenario 'capture-burst' 'capture-burst-done ms=(\d+)'; if ($b -match 'ms=(\d+)') { [int]$Matches[1] } else { -1 } })
    $baseMs = @($bs | Sort-Object)[1]
    Write-Host "linea base capture-burst sin captura: $baseMs ms (mediana de $($bs -join ', '))"
    $res['(0) linea base capture-burst sin captura'] = ($baseMs -ge 0)

    # ---- (1) Review Focus 6 ----
    $appPid = Launch '--cfg /data/local/tmp/fx-capture.cfg'
    if ($checkJni) { $res['(CheckJNI) CheckJNI is ON en la fixture'] = (((& $adb -s $Serial logcat -d "--pid=$appPid") -join "`n") -match 'CheckJNI is ON') }
    $d1 = DumpWith $appPid 15 '' 'capture' 'capture-done' 'uno'
    $l1 = $d1.lines
    $res['(1) escenario capture'] = [bool]$d1.done
    $ret = @($l1 | Where-Object { $_ -match "${cap}retorno " })
    $ent = @($l1 | Where-Object { $_ -match "${cap}entrada " })
    $res['(1) retorno con valor="tk-7f3a"'] = ($ret.Count -ge 1 -and $ret[0] -match 'ret=Token\{.*valor="tk-7f3a"')
    $res['(1) retorno sin tk-usado'] = ($ret.Count -ge 1 -and $ret[0] -notmatch 'tk-usado')
    $okEnt = $ent.Count -ge 1
    foreach ($want in 'intentos=0', 'nombre="ana"', 'rol="admin"', '"lectura"', '"escritura"') {
        $res["(1) entrada con $want"] = ($okEnt -and $ent[0].Contains($want))
    }
    $o1 = MaxOmitted $l1
    $fm = "$env:TEMP\e2e-capture-mem-$Serial.txt"
    $p = StartCtl "mem $appPid --steps /data/local/tmp/fx-capture-steps.txt" $fm
    if (-not $p.WaitForExit(120000)) { $p.Kill() }
    $lm = Lines $fm
    Write-Host "--- mem find Token ---`n$($lm -join "`n")`n----------------------"
    $tok = @($lm | Where-Object { $_ -match '^\[mem\] obj #\d+ Lcom/lordmacu/fixture/mem/Token;' })
    $res['(1) mem find Token cerro'] = Has $lm '^\[mem\] status [05] '
    $res['(1) Token en el heap: ninguno o solo "tk-usado"'] = (@($tok | Where-Object { $_ -notmatch 'valor="tk-usado"' }).Count -eq 0)
    $res['(1) la fixture sigue viva'] = Alive $appPid

    # ---- (2) especificacion actualizada en caliente: args*2 ----
    $d2 = DumpWith $appPid 15 'capture-hooks-depth2.txt' 'capture' 'capture-done' 'dos'
    $l2 = $d2.lines
    $e2 = @($l2 | Where-Object { $_ -match "${cap}entrada " })
    $res['(2) HOOKS_ADD aceptado (mismo gancho)'] = Has $l2 '^\[hooks\] req=1 estados=0$'
    $res['(2) permisos como arreglo sin elementos'] = ($e2.Count -ge 1 -and $e2[0].Contains("permisos=String[2][$([char]0x2026)]") -and $e2[0] -notmatch 'lectura')
    $o2 = [Math]::Max($o1, (MaxOmitted $l2))

    # ---- (3) Review Focus 7: 500 llamadas seguidas ----
    # T_off: la linea en off (solo breakpoints, sin copia)
    $d3o = DumpWith $appPid 12 'capture-hooks-off.txt' 'capture-burst' 'capture-burst-done ms=(\d+)' 'rafaga-off'
    $tOff = if ($d3o.done -match 'ms=(\d+)') { [int]$Matches[1] } else { -1 }
    $res['(3) off: sin capturas en la rafaga'] = -not (Has $d3o.lines "$cap(entrada|retorno) ")
    # (a) linea por defecto (sin 8.a columna): el presupuesto de bytes (1 MiB) entra entera
    $d3 = DumpWith $appPid 20 'capture-hooks-default.txt' 'capture-burst' 'capture-burst-done ms=(\d+)' 'rafaga'
    $l3 = $d3.lines
    $tAll = if ($d3.done -match 'ms=(\d+)') { [int]$Matches[1] } else { -1 }
    $c = @($l3 | Where-Object { $_ -match "${cap}entrada " }).Count
    $cr = @($l3 | Where-Object { $_ -match "${cap}retorno " -and $_ -match 'valor="tk-b\d+"' }).Count
    $om = (MaxOmitted $l3) - $o2
    $vals = @($l3 | Where-Object { $_ -match "${cap}entrada " } | ForEach-Object { if ($_ -match 'siguiente="(tk-b\d+)"') { $Matches[1] } })
    $perUs = if ($tAll -ge 0 -and $tOff -ge 0) { [Math]::Round(($tAll - $tOff) * 1000.0 / 500, 1) } else { -1 }
    Write-Host "(3a) C=$c O=$om T_off=$tOff ms T_all=$tAll ms base=$baseMs ms costo por captura=$perUs us valores=$(@($vals | Select-Object -First 2) -join ',')...$(@($vals | Select-Object -Last 1))"
    $res['(3a) capture-burst termino'] = ($tAll -ge 0 -and $tOff -ge 0)
    $res['(3a) C = 500 y O = 0'] = ($c -eq 500 -and $om -eq 0)
    $res['(3a) 500 retornos con su Token tk-b'] = ($cr -eq 500)
    $res['(3a) 500 valores tk-b distintos, desde tk-b0'] = ($vals.Count -eq 500 -and $vals[0] -eq 'tk-b0' -and @($vals | Select-Object -Unique).Count -eq 500)
    # informativo: en el emulador compartido 0,6-1,2 ms; el presupuesto (32 KiB/s, ratelimit.h) se fijo con esa medida
    Write-Host "[INFO] costo por captura (T_all - T_off)/500 = $perUs us (objetivo 150 us sin CheckJNI)"
    # Tope holgado mientras no se haga el perfilado (tarea aparte): 3 x base + 150 ms mas 2 ms por llamada capturada
    # (entrada + retorno; medido ~1-1,2 ms solo la entrada en el emulador compartido).
    $lim = 3 * $baseMs + 150 + 2 * $c
    Write-Host "[INFO] T_all=$tAll ms, tope $lim ms (3 x base + 150 + 2 ms x $c)"
    $res['(3a) T_all <= 3 x base + 150 ms + 2 ms por captura'] = ($tAll -ge 0 -and $tAll -le $lim)
    $o3 = $o2 + $om
    # (b) presupuesto chico (porSeg=20,rafaga=50): se pierde parte, pero contado y visible
    $d3b = DumpWith $appPid 20 'capture-hooks-burst.txt' 'capture-burst' 'capture-burst-done ms=(\d+)' 'rafaga-chica'
    $l3b = $d3b.lines
    $cb = @($l3b | Where-Object { $_ -match "${cap}entrada " }).Count
    $ob = (MaxOmitted $l3b) - $o3
    Write-Host "(3b) C=$cb O=$ob"
    $res['(3b) C + O = 500 con O > 0'] = ($cb + $ob -eq 500 -and $ob -gt 0)
    $res['(3b) omitidas visible (captura o resumen)'] = Has $l3b "${cap}(entrada|resumen) omitidas=[1-9]"
    $o2 = $o3 + $ob
    $res['(3) la fixture sigue viva'] = Alive $appPid

    # ---- (4) off ----
    $d4 = DumpWith $appPid 10 'capture-hooks-off.txt' 'capture' 'capture-done' 'off'
    $res['(4) escenario capture con off'] = [bool]$d4.done
    $res['(4) off: ninguna captura nueva'] = -not (Has $d4.lines "$cap(entrada|retorno) ")
    $res['(4) la fixture sigue viva'] = Alive $appPid

    # ---- (5) bytes=512 ----
    $d5 = DumpWith $appPid 10 'capture-hooks-bytes.txt' 'capture' 'capture-done' 'bytes'
    $e5 = @($d5.lines | Where-Object { $_ -match "${cap}entrada " })
    $res['(5) entrada marcada (recortada)'] = ($e5.Count -ge 1 -and $e5[0].Contains('(recortada)'))
    $res['(5) la copia recortada decodifica'] = ($e5.Count -ge 1 -and -not $e5[0].Contains('copia inv') -and $e5[0] -match 'arg0=Usuario')
    $res['(5) la fixture sigue viva'] = Alive $appPid

    if ($checkJni) {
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
    if ($checkJni -and $Serial) { & $adb -s $Serial shell "su 0 setprop dalvik.vm.checkjni false" | Out-Null }
    if ($leased -and -not $KeepDevice) { & "$PSScriptRoot\emu.ps1" down -Owner $owner | Out-Host }
}
Write-Host "`n===== RESUMEN e2e-capture ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
