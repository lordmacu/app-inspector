# E2E Task 5 (fase 7): reglas de red (respuesta HTTP/1.1 falsa y degradacion de h2) con InspectorCtl ivs sobre la fixture
# (escenario intervene: cada ~2 s "iv-net modo=real" por http/1.1 y "iv-net2 modo=real2 proto=h2"; el pool se vacia antes
# de cada pedido, asi cada pedido es una conexion nueva).
#  Paso 1: net-rule GET */config config-falso.http -> logcat "iv-net modo=falso"; la salida de ivs tiene "[iv] evento 3" y
#      "[net] net.iv.read" con "HTTP/1.1 200" y {"modo":"falso"}.
#  Paso 2: net-rule GET */config2 -> "iv-net2 modo=falso proto=http/1.1" y "[iv] evento 4" (ALPN sin h2).
#  Paso 3: regla once -> una sola respuesta falsa (un solo evento 3 de esa regla) y despues "iv-net modo=real".
#  Paso 4 (Review Focus 4): clear-all -> "iv-net modo=real" e "iv-net2 modo=real2 proto=h2".
#  Todo con CheckJNI (setprop dalvik.vm.checkjni true antes del launch; vuelve a false al final): app viva y wrap vacio.
# Uso: tools\e2e-iv-net.ps1 [-Serial <serie>]  (sin -Serial: presta un emulador con emu.ps1) [-Build] [-KeepDevice]
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
$owner = "e2e-iv-net-$PID"
$res = [ordered]@{}
$leased = $false

function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }
function Ctl([string]$args1) {
    $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + $args1
    return ((& $adb -s $Serial shell "su 0 sh -c '$inner'") -join "`n")
}
function Log { return ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") }
function WaitLog([string]$pattern, [int]$tries) {
    for ($i = 0; $i -lt $tries; $i++) { if ((Log) -match $pattern) { return $true }; Start-Sleep -Milliseconds 500 }
    return $false
}
# Lineas de logcat con hora (epoch) de la fixture y del agente.
function Timed {
    $out = @()
    foreach ($l in @(& $adb -s $Serial logcat -d -v epoch -s fixture:I fixture:W inspector:I)) {
        if ("$l" -match '^\s*(\d+\.\d+)\s+\d+\s+\d+\s+\w\s+(\w+)\s*:\s?(.*)$') {
            $out += [pscustomobject]@{ t = [double]$Matches[1]; tag = $Matches[2]; text = $Matches[3] }
        }
    }
    return $out
}
function Lines([string]$file) { return @([IO.File]::ReadAllText($file, [Text.Encoding]::UTF8) -split "`r?`n") }
function Has($lines, [string]$pattern) { return (@($lines | Where-Object { $_ -match $pattern }).Count -ge 1) }
function Count($lines, [string]$pattern) { return @($lines | Where-Object { $_ -match $pattern }).Count }
function Alive([string]$appPid) { return ((Sh "pidof $pkg").Trim() -split '\s+') -contains $appPid }
# Lineas de la salida de ivs desde el paso `from` (incluido) hasta el paso `to` (excluido; 0 = hasta el final).
function Between($lines, [int]$from, [int]$to) {
    $on = $false; $out = @()
    foreach ($l in $lines) {
        if ($l -match "^\[iv\] paso $from`:") { $on = $true }
        elseif ($to -gt 0 -and $l -match "^\[iv\] paso $to`:") { $on = $false }
        if ($on) { $out += $l }
    }
    return $out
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
    & "$PSScriptRoot\start-daemon.ps1" -Serial $Serial -Force  # el daemon de otro carril puede ser de otro APK
    $res['inspectord en ejecucion'] = ($LASTEXITCODE -eq 0)
    $uid = (Sh "su 0 stat -c %u /data/data/$insp").Trim()
    if ($uid -notmatch '^\d+$') { throw "uid inesperado: $uid" }
    $lines = @((Sh "su 0 cat $allow") -split "`r?`n" | Where-Object { $_.Trim() -ne '' -and $_ -notmatch 'No such file' })
    if ($lines -notcontains $pkg) { $lines += $pkg }
    $tmp = "$env:TEMP\enabled-apps.txt-$Serial"
    [IO.File]::WriteAllText($tmp, (($lines -join "`n") + "`n"))
    & $adb -s $Serial push $tmp /data/local/tmp/enabled-apps.txt | Out-Null
    Sh "su 0 mkdir -p /data/data/$insp/files; su 0 cp /data/local/tmp/enabled-apps.txt $allow; su 0 chown ${uid}:${uid} /data/data/$insp/files $allow; su 0 restorecon -R /data/data/$insp/files" | Out-Null
    $res['Allowlist con la fixture'] = ((Sh "su 0 cat $allow") -split "`r?`n" -contains $pkg)
    foreach ($f in 'iv.cfg', 'iv-net-steps.txt', 'config-falso.http') {
        & $adb -s $Serial push "$PSScriptRoot\e2e-data\$f" "/data/local/tmp/$f" | Out-Null
        Sh "chmod 644 /data/local/tmp/$f" | Out-Null
    }
    Sh "su 0 setprop dalvik.vm.checkjni true" | Out-Null

    Sh "am force-stop $pkg" | Out-Null
    & $adb -s $Serial logcat -c | Out-Null
    $out = Ctl "launch $pkg --cfg /data/local/tmp/iv.cfg"
    Write-Host "ctl launch -> $out"
    $appPid = if ($out -match '(?m)^ok (\d+)') { $Matches[1] } else { '' }
    $res['ctl launch --cfg iv.cfg -> ok <pid>'] = ($appPid -ne '')
    if (-not $appPid) { throw 'no se pudo lanzar la fixture' }
    $res['la fixture arranco'] = (WaitLog 'result=' 180)
    $res['CheckJNI is ON'] = (((& $adb -s $Serial logcat -d "--pid=$appPid") -join "`n") -match 'CheckJNI is ON')
    Sh "am start -f 0x20000000 -n $pkg/.MainActivity --es scenario intervene --ei seconds 180" | Out-Null
    $res['escenario intervene: red real (iv-net modo=real, iv-net2 ... proto=h2)'] = (WaitLog 'iv-net2 modo=real2 proto=h2' 60) -and ((Log) -match 'iv-net modo=real')

    $f1 = "$env:TEMP\e2e-iv-net-$Serial.txt"
    $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + "ivs $appPid --steps /data/local/tmp/iv-net-steps.txt"
    $p = Start-Process -FilePath $adb -ArgumentList "-s $Serial shell `"su 0 sh -c '$inner'`"" -RedirectStandardOutput $f1 -NoNewWindow -PassThru
    if (-not $p.WaitForExit(180000)) { $p.Kill() }
    Start-Sleep -Milliseconds 500
    $l = Lines $f1
    Write-Host "--- ivs iv-net-steps ---`n$($l -join "`n")`n----------------------"
    $t = Timed
    $net = @($t | Where-Object { $_.tag -eq 'fixture' -and $_.text -match '^iv-net2? ' })
    Write-Host "--- red de la fixture ---`n$(($net | ForEach-Object { '{0:F1} {1}' -f $_.t, $_.text }) -join "`n")`n----------------------"
    $alpn = @($t | Where-Object { $_.tag -eq 'inspector' -and $_.text -match 'ALPN sin h2' } | Select-Object -First 3)
    Write-Host "sondeo ALPN: $(($alpn | ForEach-Object text) -join ' | ')"

    # Paso 1
    $s1 = Between $l 1 3
    $res['(1) net-rule */config -> status 0'] = Has $s1 '^\[iv\] status 0 .*req=1 '
    $res['(1) [iv] evento 3 regla 1'] = Has $s1 '^\[iv\] evento 3 regla 1 https://127\.0\.0\.1:\d+/config '
    $res['(1) [net] net.iv.read con HTTP/1.1 200 y {"modo":"falso"}'] = (Has $s1 '^\[net\] net\.iv\.read .*HTTP/1\.1 200') -and (Has $s1 '^\[net\] net\.iv\.read .*\{"modo":"falso"\}')
    $res['(1) logcat iv-net modo=falso'] = (@($net | Where-Object { $_.text -eq 'iv-net modo=falso' }).Count -ge 1)
    # Paso 2
    $s2 = Between $l 3 5
    $res['(2) net-rule */config2 -> status 0'] = Has $s2 '^\[iv\] status 0 .*req=3 '
    $res['(2) [iv] evento 4 (ALPN sin h2)'] = Has $l '^\[iv\] evento 4 regla 0 127\.0\.0\.1'
    $res['(2) [iv] evento 3 regla 2'] = Has $s2 '^\[iv\] evento 3 regla 2 https://127\.0\.0\.1:\d+/config2 '
    $res['(2) logcat iv-net2 modo=falso proto=http/1.1'] = (@($net | Where-Object { $_.text -eq 'iv-net2 modo=falso proto=http/1.1' }).Count -ge 1)
    # Paso 3
    $s3 = Between $l 5 8
    $res['(3) net-rule-clear 1 y 2 -> status 0'] = (Has $s3 '^\[iv\] status 0 .*req=5 ') -and (Has $s3 '^\[iv\] status 0 .*req=6 ')
    $res['(3) once: un solo evento 3 de la regla 3'] = ((Count $l '^\[iv\] evento 3 regla 3 ') -eq 1)
    $res['(3) despues de la falsa vuelve iv-net modo=real'] = $false
    $clr = @($t | Where-Object { $_.tag -eq 'inspector' -and $_.text -match 'deshacer todo \(motivo 2\)' } | Select-Object -First 1)
    $tc = if ($clr.Count -eq 1) { $clr[0].t } else { [double]::MaxValue }
    $lastFake = @($net | Where-Object { $_.text -eq 'iv-net modo=falso' -and $_.t -lt $tc } | Select-Object -Last 1)
    if ($lastFake.Count -eq 1) {
        $res['(3) despues de la falsa vuelve iv-net modo=real'] = (@($net | Where-Object { $_.text -eq 'iv-net modo=real' -and $_.t -gt $lastFake[0].t -and $_.t -lt $tc }).Count -ge 1)
    }
    # Paso 4 (RF4)
    $res['(4) clear-all -> status 0'] = Has $l '^\[iv\] status 0 .*req=9 '
    $res['(4) el agente logueo deshacer todo (motivo 2)'] = ($clr.Count -eq 1)
    $after = @($net | Where-Object { $_.t -gt $tc })
    $res['(4) RF4: tras clear-all iv-net modo=real'] = (@($after | Where-Object { $_.text -eq 'iv-net modo=real' }).Count -ge 1)
    $res['(4) RF4: tras clear-all iv-net2 modo=real2 proto=h2'] = (@($after | Where-Object { $_.text -eq 'iv-net2 modo=real2 proto=h2' }).Count -ge 1)
    $res['(4) tras clear-all nada falso'] = (@($after | Where-Object { $_.text -match 'falso' }).Count -eq 0)
    $res['la fixture sigue viva'] = Alive $appPid

    $res["wrap.$pkg vacio"] = ((Sh "getprop wrap.$pkg").Trim() -eq '')
    $jni = (& $adb -s $Serial logcat -d "--pid=$appPid") -join "`n"
    $res['(CheckJNI) sin JNI DETECTED ERROR ni abort'] = -not ($jni -match 'JNI DETECTED ERROR|Abort message|Fatal signal')
    $all = (& $adb -s $Serial logcat -d) -join "`n"
    $res['Sin FATAL EXCEPTION ni Fatal signal de la fixture'] = (-not (($all -match "Process: $([regex]::Escape($pkg)), PID: $appPid\b") -or ($all -match "Fatal signal .* pid $appPid \(")))
} catch {
    $res['sin errores del script'] = $false
    Write-Host $_
} finally {
    if ($Serial) { & $adb -s $Serial shell "su 0 setprop dalvik.vm.checkjni false" | Out-Null }
    if ($leased -and -not $KeepDevice) { & "$PSScriptRoot\emu.ps1" down -Owner $owner | Out-Host }
}
Write-Host "`n===== RESUMEN e2e-iv-net ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
