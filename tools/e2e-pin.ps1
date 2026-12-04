# E2E Task G (pin): call --pin y pin/unpin de handles frente al GC.
# Uso: tools\e2e-pin.ps1 [-Serial <serie>] [-Build] [-KeepDevice]
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
$owner = "e2e-pin-$PID"
$res = [ordered]@{}
$leased = $false

function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }
function Ctl([string]$a) {
    $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + $a
    return ((& $adb -s $Serial shell "su 0 sh -c '$inner'") -join "`n")
}
function StartCtl([string]$a, [string]$file) {
    $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + $a
    return Start-Process -FilePath $adb -ArgumentList "-s $Serial shell `"su 0 sh -c '$inner'`"" -RedirectStandardOutput $file -NoNewWindow -PassThru
}
function Log { return ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") }
function WaitLog([string]$p, [int]$tries) { for ($i = 0; $i -lt $tries; $i++) { if ((Log) -match $p) { return $true }; Start-Sleep -Milliseconds 500 }; return $false }
function Scenario([string]$sc, [string]$done) { Sh "am start -f 0x20000000 -n $pkg/.MainActivity --es scenario $sc" | Out-Null; return (WaitLog $done 40) }
function Lines([string]$file) { return @([IO.File]::ReadAllText($file, [Text.Encoding]::UTF8) -split "`r?`n") }
function Has($lines, [string]$p) { return (@($lines | Where-Object { $_ -match $p }).Count -ge 1) }
function Alive([string]$appPid) { return ((Sh "pidof $pkg").Trim() -split '\s+') -contains $appPid }
function Q([string]$s) { return [regex]::Escape($s) }
function LaunchApi([string]$cfgArg) {
    Sh "am force-stop $pkg" | Out-Null
    & $adb -s $Serial logcat -c | Out-Null
    $out = Ctl "launch $pkg --include com.lordmacu.fixture. $cfgArg"
    Write-Host "ctl launch $cfgArg -> $out"
    $pid2 = if ($out -match '(?m)^ok (\d+)') { $Matches[1] } else { '' }
    if (-not $pid2) { throw "no se pudo lanzar la fixture ($cfgArg)" }
    [void](Scenario 'api' 'api-ready')
    return $pid2
}
function RunMem([string]$appPid, [string]$stepsRemote, [string]$outFile) {
    $p = StartCtl "mem $appPid --steps $stepsRemote" $outFile
    if (-not $p.WaitForExit(120000)) { $p.Kill() }
    $l = Lines $outFile
    Write-Host "--- mem $stepsRemote ---`n$($l -join "`n")`n----------------------"
    return $l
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
    $uid = (Sh "su 0 stat -c %u /data/data/$insp").Trim()
    $lines = @((Sh "su 0 cat $allow") -split "`r?`n" | Where-Object { $_.Trim() -ne '' -and $_ -notmatch 'No such file' })
    if ($lines -notcontains $pkg) { $lines += $pkg }
    $tmp = "$env:TEMP\enabled-apps-$Serial.txt"
    [IO.File]::WriteAllText($tmp, (($lines -join "`n") + "`n"))
    & $adb -s $Serial push $tmp /data/local/tmp/enabled-apps.txt | Out-Null
    Sh "su 0 mkdir -p /data/data/$insp/files; su 0 cp /data/local/tmp/enabled-apps.txt $allow; su 0 chown ${uid}:${uid} /data/data/$insp/files $allow; su 0 restorecon -R /data/data/$insp/files" | Out-Null
    $res['Allowlist con la fixture'] = ((Sh "su 0 cat $allow") -split "`r?`n" -contains $pkg)
    foreach ($f in 'pin-steps.txt', 'call.cfg') {
        & $adb -s $Serial push "$PSScriptRoot\e2e-data\$f" "/data/local/tmp/fx-$f" | Out-Null
        Sh "chmod 644 /data/local/tmp/fx-$f" | Out-Null
    }
    Sh "su 0 setprop dalvik.vm.checkjni true" | Out-Null

    $appPid = LaunchApi '--cfg /data/local/tmp/fx-call.cfg'
    $la = RunMem $appPid '/data/local/tmp/fx-pin-steps.txt' "$env:TEMP\e2e-pin-$Serial.txt"
    $res['(1) call --pin devuelve handle'] = Has $la '^\[call\] status 0 ok req=1 .* handle=[1-9]'
    $res['(4) pin @3 fijado'] = Has $la '^\[mem\] status 0 ok count=1 .* req=4 '
    $res['(7) el fijado con --pin sigue vivo tras GC'] = Has $la '^\[mem\] obj #\d+ Ljava/lang/Long;'
    $res['(8) el fijado con pin sigue vivo tras GC'] = (@($la | Where-Object { $_ -match '^\[mem\] obj #\d+ Ljava/lang/Long;' }).Count -ge 2)
    $res['(9) el no fijado: ya no existe (GC)'] = Has $la '^\[mem\] status 3 .* req=9 .*ya no existe \(GC\)'
    $res['(12) unpin @1 + GC: ya no existe'] = Has $la '^\[mem\] status 3 .* req=12 .*ya no existe \(GC\)'
    $res['(15) unpin all + GC: el 3 ya no existe'] = Has $la '^\[mem\] status 3 .* req=15 .*ya no existe \(GC\)'
    $res['la fixture sigue viva'] = Alive $appPid
    $jni = (& $adb -s $Serial logcat -d "--pid=$appPid") -join "`n"
    $res['(CheckJNI) sin JNI DETECTED ERROR ni abort'] = -not ($jni -match 'JNI DETECTED ERROR|Abort message|Fatal signal')
} catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
$owner = "e2e-call-$PID"
$res = [ordered]@{}
$leased = $false

function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }
function Ctl([string]$a) {
    $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + $a
    return ((& $adb -s $Serial shell "su 0 sh -c '$inner'") -join "`n")
}
function StartCtl([string]$a, [string]$file) {
    $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + $a
    return Start-Process -FilePath $adb -ArgumentList "-s $Serial shell `"su 0 sh -c '$inner'`"" -RedirectStandardOutput $file -NoNewWindow -PassThru
}
function Log { return ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") }
function WaitLog([string]$p, [int]$tries) { for ($i = 0; $i -lt $tries; $i++) { if ((Log) -match $p) { return $true }; Start-Sleep -Milliseconds 500 }; return $false }
function Scenario([string]$sc, [string]$done) { Sh "am start -f 0x20000000 -n $pkg/.MainActivity --es scenario $sc" | Out-Null; return (WaitLog $done 40) }
function Lines([string]$file) { return @([IO.File]::ReadAllText($file, [Text.Encoding]::UTF8) -split "`r?`n") }
function Has($lines, [string]$p) { return (@($lines | Where-Object { $_ -match $p }).Count -ge 1) }
function Alive([string]$appPid) { return ((Sh "pidof $pkg").Trim() -split '\s+') -contains $appPid }
function Q([string]$s) { return [regex]::Escape($s) }
function LaunchApi([string]$cfgArg) {
    Sh "am force-stop $pkg" | Out-Null
    & $adb -s $Serial logcat -c | Out-Null
    $out = Ctl "launch $pkg --include com.lordmacu.fixture. $cfgArg"
    Write-Host "ctl launch $cfgArg -> $out"
    $pid2 = if ($out -match '(?m)^ok (\d+)') { $Matches[1] } else { '' }
    if (-not $pid2) { throw "no se pudo lanzar la fixture ($cfgArg)" }
    [void](Scenario 'api' 'api-ready')
    return $pid2
}
function RunMem([string]$appPid, [string]$stepsRemote, [string]$outFile) {
    $p = StartCtl "mem $appPid --steps $stepsRemote" $outFile
    if (-not $p.WaitForExit(120000)) { $p.Kill() }
    $l = Lines $outFile
    Write-Host "--- mem $stepsRemote ---`n$($l -join "`n")`n----------------------"
    return $l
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
    $uid = (Sh "su 0 stat -c %u /data/data/$insp").Trim()
    $lines = @((Sh "su 0 cat $allow") -split "`r?`n" | Where-Object { $_.Trim() -ne '' -and $_ -notmatch 'No such file' })
    if ($lines -notcontains $pkg) { $lines += $pkg }
    $tmp = "$env:TEMP\enabled-apps-$Serial.txt"
    [IO.File]::WriteAllText($tmp, (($lines -join "`n") + "`n"))
    & $adb -s $Serial push $tmp /data/local/tmp/enabled-apps.txt | Out-Null
    Sh "su 0 mkdir -p /data/data/$insp/files; su 0 cp /data/local/tmp/enabled-apps.txt $allow; su 0 chown ${uid}:${uid} /data/data/$insp/files $allow; su 0 restorecon -R /data/data/$insp/files" | Out-Null
    $res['Allowlist con la fixture'] = ((Sh "su 0 cat $allow") -split "`r?`n" -contains $pkg)
    foreach ($f in 'pin-steps.txt', 'call.cfg') {
        & $adb -s $Serial push "$PSScriptRoot\e2e-data\$f" "/data/local/tmp/fx-$f" | Out-Null
        Sh "chmod 644 /data/local/tmp/fx-$f" | Out-Null
    }
    Sh "su 0 setprop dalvik.vm.checkjni true" | Out-Null

    # ---- Paso 0: sin allow call -> status 9 ----
    $pid0 = LaunchApi ''
    $res['(CheckJNI) CheckJNI is ON'] = (((& $adb -s $Serial logcat -d "--pid=$pid0") -join "`n") -match 'CheckJNI is ON')
    $l0 = RunMem $pid0 '/data/local/tmp/fx-call-deny-steps.txt' "$env:TEMP\e2e-call-0-$Serial.txt"
    $res['(0) CALL sin allow call -> status 9'] = Has $l0 '^\[call\] status 9 no permitido req=1'
    $res['(0) la fixture sigue viva'] = Alive $pid0

    # ---- Pasos 1-4: con allow call ----
    $appPid = LaunchApi '--cfg /data/local/tmp/fx-call.cfg'
    $t0 = [Diagnostics.Stopwatch]::StartNew()
    $la = RunMem $appPid '/data/local/tmp/fx-call-steps.txt' "$env:TEMP\e2e-call-1-$Serial.txt"
    $elapsed = $t0.Elapsed.TotalSeconds
    $res['(1) sumar (II)I -> INT 5'] = Has $la '^\[call\] status 0 ok req=1 .* INT 5$'
    $res['(1) sumar (JJ)J -> LONG 5'] = Has $la '^\[call\] status 0 ok req=2 .* LONG 5$'
    $res['(1) Contador.INSTANCIA abierto'] = Has $la ('^\[mem\] obj #\d+ ' + (Q 'Lcom/lordmacu/fixture/api/Contador;'))
    $res['(1) incrementar on=@k -> INT 11'] = Has $la '^\[call\] status 0 ok req=5 .* INT 11$'
    $res['(1) releer valor=11'] = Has $la ('^\[mem\] obj #\d+ ' + (Q 'Lcom/lordmacu/fixture/api/Contador;') + '.* valor=11(\s|$)')
    $res['(1b) describir(@Contador) tipo correcto -> "valor=11"'] = Has $la '^\[call\] status 0 ok req=7 .* "valor=11"$'
    $res['(1b) describir(@Class) tipo equivocado -> status 8 (sin abort)'] = Has $la '^\[call\] status 8 tipo incompatible req=8'
    # Regex sin caracteres acentuados: PowerShell 5.1 lee el .ps1 en ANSI y una 'o'/'i' acentuada literal no casaria el UTF-8 del archivo.
    $res['(2) Falla.lanzar -> status 11 con clase y mensaje'] = Has $la '^\[call\] status 11 .* req=9 .* Ljava/lang/IllegalStateException; fx-call-boom'
    $res['(3) Lento.dormir -> status 12'] = Has $la '^\[call\] status 12 .* req=10'
    $res['(3) siguiente sumar responde INT 5'] = Has $la '^\[call\] status 0 ok req=11 .* INT 5$'
    $res['(3) IV_EVENT 7 termino tras'] = Has $la '^\[iv\] evento 7 .*termin.* tras'
    $res['(4) call main Hilo.nombre -> "main"'] = Has $la '^\[call\] status 0 ok req=12 .* "main"$'
    $res['(4) call Hilo.nombre (hilo dedicado) -> "inspector-call"'] = Has $la '^\[call\] status 0 ok req=13 .* "inspector-call"$'
    $res['(3) el timeout no colgó la corrida (< 30 s)'] = ($elapsed -lt 30)
    $res['(1-4) la fixture sigue viva'] = Alive $appPid
    $res['wrap vacio'] = ((Sh "getprop wrap.$pkg").Trim() -eq '')
    $jni = (& $adb -s $Serial logcat -d "--pid=$appPid") -join "`n"
    $res['(CheckJNI) sin JNI DETECTED ERROR ni abort'] = -not ($jni -match 'JNI DETECTED ERROR|Abort message|Fatal signal')
} catch {
    $res['sin errores del script'] = $false
    Write-Host $_
} finally {
    if ($Serial) { & $adb -s $Serial shell "su 0 setprop dalvik.vm.checkjni false" | Out-Null }
    if ($leased -and -not $KeepDevice) { & "$PSScriptRoot\emu.ps1" down -Owner $owner | Out-Host }
}
Write-Host "`n===== RESUMEN e2e-pin ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
