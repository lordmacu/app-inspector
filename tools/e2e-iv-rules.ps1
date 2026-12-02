# E2E Task 3 (fase 7): permiso de intervenir, reglas de valores y deshacer todo, con InspectorCtl ivs sobre la fixture
# (escenario intervene: cada 500 ms "iv doble=42 texto=hola fx activa=false").
#  Paso 0 (Review Focus 2): fixture SIN --cfg -> ivs rule-return ... 99 contesta status 9, AGENT_CAPS sin el bit 4 y el
#      logcat sigue con doble=42.
#  Paso 1: con tools/e2e-data/iv.cfg (allow intervene) e iv-rules-steps.txt: doble=99 y [iv] evento 0; texto=hola mundo;
#      activa=true; tras rule-clear 1 la regla con if=arg0==22 no se aplica (doble=42, sin evento 0 de la regla 4);
#      (Review Focus 4) clear-all -> en <= 1 s las tres lineas vuelven a "doble=42 texto=hola fx activa=false".
#  Paso 2: con reglas puestas se mata el ctl ivs (cliente que se va) -> en <= 1 s valores normales.
#  Todo con CheckJNI (setprop dalvik.vm.checkjni true antes del launch; vuelve a false al final): sin abortos de JNI, app
#  viva y wrap vacio.
# Uso: tools\e2e-iv-rules.ps1 [-Serial <serie>]  (sin -Serial: presta un emulador con emu.ps1) [-Build] [-KeepDevice]
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
$owner = "e2e-iv-rules-$PID"
$iv = 'Lcom/lordmacu/fixture/iv'
$normal = 'iv doble=42 texto=hola fx activa=false'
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
# Lineas de logcat con hora (epoch, segundos con decimales) de la fixture y del agente.
function Timed {
    $out = @()
    foreach ($l in @(& $adb -s $Serial logcat -d -v epoch -s fixture:I inspector:I)) {
        if ("$l" -match '^\s*(\d+\.\d+)\s+\d+\s+\d+\s+\w\s+(\w+)\s*:\s?(.*)$') {
            $out += [pscustomobject]@{ t = [double]$Matches[1]; tag = $Matches[2]; text = $Matches[3] }
        }
    }
    return $out
}
function IvLines($timed) { return @($timed | Where-Object { $_.tag -eq 'fixture' -and $_.text -match '^iv doble=' }) }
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
# Lanza la fixture con el agente (extra = '' o '--cfg <archivo>'), espera que arranque y empieza el escenario intervene.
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
    Sh "am start -f 0x20000000 -n $pkg/.MainActivity --es scenario intervene --ei seconds 180" | Out-Null
    $res["$label escenario intervene en marcha (doble=42)"] = (WaitLog 'iv doble=42' 40)
    return $p
}
function CapsOf($lines) {
    $c = @($lines | Where-Object { $_ -match '^\[iv\] caps (\d+)' } | Select-Object -First 1)
    if ($c.Count -eq 0) { return -1 }
    $null = $c[0] -match '^\[iv\] caps (\d+)'
    return [int]$Matches[1]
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
    PushText 'enabled-apps.txt' (($lines -join "`n") + "`n")
    Sh "su 0 mkdir -p /data/data/$insp/files; su 0 cp /data/local/tmp/enabled-apps.txt $allow; su 0 chown ${uid}:${uid} /data/data/$insp/files $allow; su 0 restorecon -R /data/data/$insp/files" | Out-Null
    $res['Allowlist con la fixture'] = ((Sh "su 0 cat $allow") -split "`r?`n" -contains $pkg)
    foreach ($f in 'iv.cfg', 'iv-rules-steps.txt') {
        & $adb -s $Serial push "$PSScriptRoot\e2e-data\$f" "/data/local/tmp/$f" | Out-Null
        Sh "chmod 644 /data/local/tmp/$f" | Out-Null
    }
    PushText 'iv-deny-steps.txt' "rule-return $iv/Calculo; doble (I)I 99`nsleep 2500`n"
    PushText 'iv-leave-steps.txt' "rule-return $iv/Calculo; doble (I)I 99`nrule-arg $iv/Saludo; texto (Ljava/lang/String;)Ljava/lang/String; 0 `"mundo`"`nsleep 60000`n"
    Sh "su 0 setprop dalvik.vm.checkjni true" | Out-Null

    # ---- Paso 0 (Review Focus 2): sin permiso ----
    $appPid = LaunchIv '' '(0)'
    $f0 = "$env:TEMP\e2e-iv-rules-0-$Serial.txt"
    $p = StartCtl "ivs $appPid --steps /data/local/tmp/iv-deny-steps.txt" $f0
    if (-not $p.WaitForExit(60000)) { $p.Kill() }
    $l0 = Lines $f0
    Write-Host "--- ivs sin permiso ---`n$($l0 -join "`n")`n----------------------"
    $res['(0) rule-return -> status 9 no permitido'] = Has $l0 '^\[iv\] status 9 count 0 req=1 '
    $caps0 = CapsOf $l0
    $res["(0) AGENT_CAPS sin el bit 4 (caps=$caps0)"] = ($caps0 -ge 0 -and ($caps0 -band 4) -eq 0 -and ($caps0 -band 16) -eq 0)
    Start-Sleep -Milliseconds 1500
    $iv0 = IvLines (Timed)
    $res['(0) logcat sigue con doble=42 (nunca 99)'] = ($iv0.Count -ge 4 -and @($iv0 | Where-Object { $_.text -ne $normal }).Count -eq 0)
    $res['(0) la fixture sigue viva'] = Alive $appPid

    # ---- Paso 1: con allow intervene ----
    $appPid = LaunchIv '--cfg /data/local/tmp/iv.cfg' '(1)'
    $f1 = "$env:TEMP\e2e-iv-rules-1-$Serial.txt"
    $p = StartCtl "ivs $appPid --steps /data/local/tmp/iv-rules-steps.txt" $f1
    if (-not $p.WaitForExit(120000)) { $p.Kill() }
    Start-Sleep -Milliseconds 500
    $l1 = Lines $f1
    Write-Host "--- ivs iv-rules-steps ---`n$($l1 -join "`n")`n----------------------"
    $t1 = Timed
    $iv1 = IvLines $t1
    $caps1 = CapsOf $l1
    $res["(1) AGENT_CAPS con los bits 4 y 16 (caps=$caps1)"] = ($caps1 -ge 0 -and ($caps1 -band 4) -ne 0 -and ($caps1 -band 16) -ne 0)
    $res['(1) rule-return doble 99 instalada (status 0 count 1)'] = Has $l1 '^\[iv\] status 0 count 1 req=1 '
    $res['(1) [iv] evento 0 regla 1 ...Calculo;.doble(I)I -> 99'] = Has $l1 ('^\[iv\] evento 0 regla 1 ' + (Q "$iv/Calculo;.doble(I)I ") + '\S+ 99$')
    $res['(1) logcat doble=99'] = (@($iv1 | Where-Object { $_.text -match 'doble=99 ' }).Count -ge 1)
    $res['(1) rule-arg texto "mundo" instalada'] = Has $l1 '^\[iv\] status 0 count 1 req=3 '
    $res['(1) [iv] evento 1 regla 2'] = Has $l1 '^\[iv\] evento 1 regla 2 '
    $res['(1) logcat texto=hola mundo'] = (@($iv1 | Where-Object { $_.text -match 'texto=hola mundo ' }).Count -ge 1)
    $res['(1) rule-return activa true instalada'] = Has $l1 '^\[iv\] status 0 count 1 req=5 '
    $res['(1) logcat activa=true'] = (@($iv1 | Where-Object { $_.text -match 'activa=true$' }).Count -ge 1)
    $res['(1) rule-clear 1 -> count 1'] = Has $l1 '^\[iv\] status 0 count 1 req=7 '
    $res['(1) regla if=arg0==22 instalada'] = Has $l1 '^\[iv\] status 0 count 1 req=8 '
    $res['(1) tras rule-clear 1: doble=42 con las otras reglas'] = (@($iv1 | Where-Object { $_.text -eq 'iv doble=42 texto=hola mundo activa=true' }).Count -ge 1)
    $res['(1) if=arg0==22 no se aplica (nunca doble=77, sin evento 0 de la regla 4)'] = (-not (@($iv1 | Where-Object { $_.text -match 'doble=77' }).Count) -and -not (Has $l1 '^\[iv\] evento 0 regla 4 '))
    $res['(1) clear-all -> status 0'] = Has $l1 '^\[iv\] status 0 count 0 req=10 '
    $clr = @($t1 | Where-Object { $_.tag -eq 'inspector' -and $_.text -match 'deshacer todo \(motivo 2\)' } | Select-Object -First 1)
    if ($clr.Count -eq 1) {
        $tc = $clr[0].t
        $after = @($iv1 | Where-Object { $_.t -gt $tc + 1.0 })
        $res["(1) RF4: deshacer todo (motivo 2) -> en <= 1 s todo normal ($($after.Count) lineas despues)"] = ($after.Count -ge 2 -and @($after | Where-Object { $_.text -ne $normal }).Count -eq 0)
        Write-Host "deshacer todo: $($clr[0].text)"
    } else {
        $res['(1) RF4: el agente logueo deshacer todo (motivo 2)'] = $false
    }
    $res['(1) la fixture sigue viva'] = Alive $appPid

    # ---- Paso 2: cliente que se va con reglas puestas ----
    $f2 = "$env:TEMP\e2e-iv-rules-2-$Serial.txt"
    $p = StartCtl "ivs $appPid --steps /data/local/tmp/iv-leave-steps.txt" $f2
    $seen = $false
    for ($i = 0; $i -lt 60 -and -not $seen; $i++) {
        Start-Sleep -Milliseconds 500
        $seen = (Peek $f2) -match '\[iv\] paso 3: sleep' -and ((Log) -match 'iv doble=99 texto=hola mundo')
    }
    $res['(2) con reglas puestas: doble=99 texto=hola mundo'] = $seen
    Sh "su 0 pkill -f 'InspectorCtl ivs'" | Out-Null
    if (-not $p.WaitForExit(15000)) { $p.Kill() }
    Start-Sleep -Seconds 3
    $t2 = Timed
    $lv = @($t2 | Where-Object { $_.tag -eq 'inspector' -and $_.text -match 'deshacer todo \(motivo 3\)' } | Select-Object -Last 1)
    if ($lv.Count -eq 1) {
        $tl = $lv[0].t
        $after = @(IvLines $t2 | Where-Object { $_.t -gt $tl + 1.0 })
        $res["(2) cliente que se va (motivo 3) -> en <= 1 s todo normal ($($after.Count) lineas despues)"] = ($after.Count -ge 2 -and @($after | Where-Object { $_.text -ne $normal }).Count -eq 0)
        Write-Host "cliente que se va: $($lv[0].text)"
    } else {
        $res['(2) el agente logueo deshacer todo (motivo 3)'] = $false
    }
    $res['(2) la fixture sigue viva'] = Alive $appPid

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
Write-Host "`n===== RESUMEN e2e-iv-rules ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
