# E2E Task 4 (fase 7): puntos de parada, pausa con tiempo maximo, inspeccion/cambio de locales y pasos, con InspectorCtl
# ivs sobre la fixture (escenario intervene: hilo principal Principal.tick(n) cada 1 s; hilo fx-iv Calculo.doble(21) cada
# 500 ms). Todo con allow intervene (tools/e2e-data/iv.cfg) y CheckJNI.
#  Paso 1 (RF1): bp Principal.tick timeout=3000 once + wait-park -> IV_PARKED tid=pid, marco0 Principal.tick, un local
#      int; los iv-main tick se detienen ~3 s; luego IV_RESUMED motivo 1 y vuelven; pidof vivo.
#  Paso 2: bp Calculo.doble once + wait-park -> frame con local 21; set-local arg0=5; resume -> logcat doble=10.
#  Paso 3: bp Calculo.doble once + resume over -> nuevo IV_PARKED motivo 1 (paso); resume.
#  Paso 4 (RF1): bp Principal.tick timeout=60000 + wait-park; (a) matar el ctl ivs -> en <=1 s vuelven los ticks (motivo 3);
#      (b) clear-all -> idem (motivo 2). App viva, wrap vacio, sin abortos de CheckJNI.
# Uso: tools\e2e-iv-break.ps1 [-Serial <serie>]  (sin -Serial: presta un emulador con emu.ps1) [-Build] [-KeepDevice]
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
$owner = "e2e-iv-break-$PID"
$iv = 'Lcom/lordmacu/fixture/iv'
$res = [ordered]@{}
$leased = $false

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
    for ($i = 0; $i -lt $tries; $i++) { if ((Log) -match $pattern) { return $true }; Start-Sleep -Milliseconds 500 }
    return $false
}
function Timed {
    $out = @()
    foreach ($l in @(& $adb -s $Serial logcat -d -v epoch -s fixture:I inspector:I)) {
        if ("$l" -match '^\s*(\d+\.\d+)\s+\d+\s+\d+\s+\w\s+(\w+)\s*:\s?(.*)$') {
            $out += [pscustomobject]@{ t = [double]$Matches[1]; tag = $Matches[2]; text = $Matches[3] }
        }
    }
    return $out
}
function MainTicks($timed) { return @($timed | Where-Object { $_.tag -eq 'fixture' -and $_.text -match '^iv-main tick=' }) }
function MaxGap($ticks) {
    $ts = @($ticks | ForEach-Object { $_.t } | Sort-Object)
    $g = 0.0
    for ($i = 1; $i -lt $ts.Count; $i++) { $d = $ts[$i] - $ts[$i - 1]; if ($d -gt $g) { $g = $d } }
    return $g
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
function PushText([string]$name, [string]$text) {
    $tmp = "$env:TEMP\$name-$Serial"
    [IO.File]::WriteAllText($tmp, $text)
    & $adb -s $Serial push $tmp "/data/local/tmp/$name" | Out-Null
    Sh "chmod 644 /data/local/tmp/$name" | Out-Null
}
function LaunchIv([string]$extra, [string]$label) {
    Sh "am force-stop $pkg" | Out-Null
    & $adb -s $Serial logcat -c | Out-Null
    $out = Ctl "launch $pkg $extra"
    Write-Host "ctl launch $extra -> $out"
    $p = if ($out -match '(?m)^ok (\d+)') { $Matches[1] } else { '' }
    $res["$label ctl launch -> ok <pid>"] = ($p -ne '')
    if (-not $p) { throw "no se pudo lanzar la fixture ($label)" }
    $res["$label la fixture arranco"] = (WaitLog 'result=' 180)
    $res["$label CheckJNI is ON"] = (((& $adb -s $Serial logcat -d "--pid=$p") -join "`n") -match 'CheckJNI is ON')
    Sh "am start -f 0x20000000 -n $pkg/.MainActivity --es scenario intervene --ei seconds 240" | Out-Null
    $res["$label escenario intervene en marcha"] = (WaitLog 'iv-main tick=' 40)
    return $p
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
    & "$PSScriptRoot\start-daemon.ps1" -Serial $Serial -Force
    $res['inspectord en ejecucion'] = ($LASTEXITCODE -eq 0)
    $uid = (Sh "su 0 stat -c %u /data/data/$insp").Trim()
    if ($uid -notmatch '^\d+$') { throw "uid inesperado: $uid" }
    $lines = @((Sh "su 0 cat $allow") -split "`r?`n" | Where-Object { $_.Trim() -ne '' -and $_ -notmatch 'No such file' })
    if ($lines -notcontains $pkg) { $lines += $pkg }
    PushText 'enabled-apps.txt' (($lines -join "`n") + "`n")
    Sh "su 0 mkdir -p /data/data/$insp/files; su 0 cp /data/local/tmp/enabled-apps.txt $allow; su 0 chown ${uid}:${uid} /data/data/$insp/files $allow; su 0 restorecon -R /data/data/$insp/files" | Out-Null
    $res['Allowlist con la fixture'] = ((Sh "su 0 cat $allow") -split "`r?`n" -contains $pkg)
    foreach ($f in 'iv.cfg', 'iv-break-steps.txt') {
        & $adb -s $Serial push "$PSScriptRoot\e2e-data\$f" "/data/local/tmp/$f" | Out-Null
        Sh "chmod 644 /data/local/tmp/$f" | Out-Null
    }
    PushText 'iv-break-park60.txt' "bp $iv/Principal; tick (I)V timeout=60000`nwait-park`nsleep 60000`n"
    PushText 'iv-break-clear.txt' "bp $iv/Principal; tick (I)V timeout=60000`nwait-park`nclear-all`nsleep 3000`n"
    Sh "su 0 setprop dalvik.vm.checkjni true" | Out-Null

    # ---- Pasos 1-3: una sola conexion ----
    $appPid = LaunchIv '--cfg /data/local/tmp/iv.cfg' '(1-3)'
    $f1 = "$env:TEMP\e2e-iv-break-13-$Serial.txt"
    $p = StartCtl "ivs $appPid --steps /data/local/tmp/iv-break-steps.txt" $f1
    if (-not $p.WaitForExit(120000)) { $p.Kill() }
    Start-Sleep -Milliseconds 500
    $l1 = Lines $f1
    Write-Host "--- ivs iv-break-steps ---`n$($l1 -join "`n")`n----------------------"
    $t1 = Timed
    $caps1 = @($l1 | Where-Object { $_ -match '^\[iv\] caps (\d+)' } | Select-Object -First 1)
    $capv = if ($caps1.Count -and $caps1[0] -match '(\d+)') { [int]$Matches[1] } else { -1 }
    $res["(caps) bits 4 (intervenir) y 8 (pasos) (caps=$capv)"] = ($capv -ge 0 -and ($capv -band 4) -ne 0 -and ($capv -band 8) -ne 0)
    # Paso 1
    $res['(1) IV_PARKED en el hilo principal (tid=pid, motivo 0)'] = Has $l1 ('^\[iv\] parked park=\d+ bp=\d+ motivo=0 tid=' + $appPid + ' ')
    $res['(1) marco 0 = Principal.tick'] = Has $l1 ('^\[iv\]   marco0 ' + (Q "$iv/Principal;.tick(I)V"))
    $res['(1) un local int en el marco 0'] = Has $l1 '^\[iv\]   local \S+ I reg=\d+ = -?\d+$'
    $res['(1) IV_RESUMED motivo 1 (tiempo agotado)'] = Has $l1 '^\[iv\] resumed park=\d+ motivo=1 '
    $tk1 = @(MainTicks $t1 | Where-Object { $_.t -le (@(MainTicks $t1 | Where-Object { $true } | ForEach-Object { $_.t })[0] + 12) })
    $res["(1) los ticks se detuvieron ~3 s durante la pausa (gap max $([math]::Round((MaxGap (MainTicks $t1)),1)) s)"] = ((MaxGap (MainTicks $t1)) -ge 2.5)
    # Paso 2
    $res['(2) frame con el local 21'] = Has $l1 '^\[iv\]   local \S+ I reg=0 = 21$'
    $res['(2) set-local arg0=5 -> status 0 (req 7)'] = Has $l1 '^\[iv\] status 0 count 1 req=7 '
    $res['(2) IV_EVENT 2 (local cambiado)'] = Has $l1 '^\[iv\] evento 2 '
    $res['(2) logcat doble=10'] = (@(MainTicks $t1).Count -ge 0 -and (@($t1 | Where-Object { $_.tag -eq 'fixture' -and $_.text -match 'iv doble=10 ' }).Count -ge 1))
    # Paso 3
    $res['(3) segundo IV_PARKED con motivo 1 (paso)'] = ((@($l1 | Where-Object { $_ -match '^\[iv\] parked park=\d+ bp=\d+ motivo=1 ' }).Count) -ge 1)
    $res['(1-3) la fixture sigue viva'] = Alive $appPid

    # ---- Paso 4a: cliente que se va con el principal en pausa ----
    $f4a = "$env:TEMP\e2e-iv-break-4a-$Serial.txt"
    & $adb -s $Serial logcat -c | Out-Null
    $p = StartCtl "ivs $appPid --steps /data/local/tmp/iv-break-park60.txt" $f4a
    $parked = $false
    for ($i = 0; $i -lt 40 -and -not $parked; $i++) { Start-Sleep -Milliseconds 500; $parked = (Peek $f4a) -match '\[iv\] parked ' }
    $res['(4a) el principal quedo en pausa'] = $parked
    Sh "su 0 pkill -f 'InspectorCtl ivs'" | Out-Null
    if (-not $p.WaitForExit(15000)) { $p.Kill() }
    $res['(4a) los iv-main tick vuelven en <=2 s tras cerrar el cliente'] = (WaitLog 'iv-main tick=' 4)
    Start-Sleep -Seconds 1
    $t4a = Timed
    $res['(4a) el agente logueo deshacer todo (motivo 3)'] = (@($t4a | Where-Object { $_.tag -eq 'inspector' -and $_.text -match 'deshacer todo \(motivo 3\)' }).Count -ge 1)
    $res['(4a) la fixture sigue viva'] = Alive $appPid

    # ---- Paso 4b: clear-all con el principal en pausa ----
    $f4b = "$env:TEMP\e2e-iv-break-4b-$Serial.txt"
    & $adb -s $Serial logcat -c | Out-Null
    $p = StartCtl "ivs $appPid --steps /data/local/tmp/iv-break-clear.txt" $f4b
    if (-not $p.WaitForExit(30000)) { $p.Kill() }
    Start-Sleep -Milliseconds 500
    $l4b = Lines $f4b
    Write-Host "--- ivs iv-break-clear ---`n$($l4b -join "`n")`n----------------------"
    $t4b = Timed
    $res['(4b) clear-all -> status 0'] = Has $l4b '^\[iv\] status 0 '
    $res['(4b) el agente logueo deshacer todo (motivo 2)'] = (@($t4b | Where-Object { $_.tag -eq 'inspector' -and $_.text -match 'deshacer todo \(motivo 2\)' }).Count -ge 1)
    $res['(4b) los iv-main tick vuelven tras clear-all'] = (WaitLog 'iv-main tick=' 4)
    $res['(4b) la fixture sigue viva'] = Alive $appPid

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
Write-Host "`n===== RESUMEN e2e-iv-break ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
