# E2E Task 5 (fase 5): busqueda de texto en todo el heap (InspectorCtl mem, paso `text`) con la fixture escenario `text`.
#  (1) text "correo-fx@ejemplo.test" in=s,b -> >= 2 coincidencias: un String con retenedor Contacto via `correo` y un [B
#      con retenedor Contacto via `firma`, y la pausa en ms.
#  (2) CORREO-FX@EJEMPLO.TEST con ci in=s -> el String; sin ci -> 0 coincidencias y status 0.
#  (3) hex 636f7272656f2d6678 in=b -> el [B. (4) text "a" max=5 -> 5 coincidencias y status 5.
#  (5) Review Focus 1: refs del Contacto responde; despues `ctl dump <pid> 5` sigue con traza y la app viva.
#  -CheckJni: la fixture corre con CheckJNI (setprop dalvik.vm.checkjni true antes del launch; vuelve a false al final).
# Uso: tools\e2e-text.ps1 [-Serial <serie>] [-Build] [-KeepDevice] [-CheckJni]  (sin -Serial: presta el emulador con emu.ps1)
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice, [switch]$CheckJni)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
$owner = "e2e-text-$PID"
$mem = 'Lcom/lordmacu/fixture/mem'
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
function Scenario([string]$sc, [string]$done) {
    Sh "am start -f 0x20000000 -n $pkg/.MainActivity --es scenario $sc" | Out-Null
    return (WaitLog $done 40)
}
function Lines([string]$file) { return @([IO.File]::ReadAllText($file, [Text.Encoding]::UTF8) -split "`r?`n") }
function Has($lines, [string]$pattern) { return (@($lines | Where-Object { $_ -match $pattern }).Count -ge 1) }
function Count($lines, [string]$pattern) { return @($lines | Where-Object { $_ -match $pattern }).Count }
function Alive([string]$appPid) { return ((Sh "pidof $pkg").Trim() -split '\s+') -contains $appPid }
function Q([string]$s) { return [regex]::Escape($s) }
# Lineas de la salida del paso $k (entre `[mem] paso k:` y `[mem] paso k+1:`).
function Sec($all, [int]$k) {
    $on = $false; $r = @()
    foreach ($l in $all) {
        if ($l -match '^\[mem\] paso (\d+):') { $on = ([int]$Matches[1] -eq $k); continue }
        if ($on) { $r += $l }
    }
    return $r
}

try {
    if (-not $Serial) {
        $o = @(& "$PSScriptRoot\emu.ps1" up -Avd inspector_2 -Owner $owner)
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
    & $adb -s $Serial push "$PSScriptRoot\e2e-data\text-steps.txt" /data/local/tmp/fx-text-steps.txt | Out-Null
    Sh "chmod 644 /data/local/tmp/fx-text-steps.txt" | Out-Null

    if ($CheckJni) { Sh "su 0 setprop dalvik.vm.checkjni true" | Out-Null }
    Sh "am force-stop $pkg" | Out-Null
    & $adb -s $Serial logcat -c | Out-Null
    $out = Ctl "launch $pkg --trace --include com.lordmacu.fixture."
    Write-Host "ctl launch -> $out"
    $appPid = if ($out -match '(?m)^ok (\d+)') { $Matches[1] } else { '' }
    $res['ctl launch --trace -> ok <pid>'] = ($appPid -ne '')
    if (-not $appPid) { throw 'no se pudo lanzar la fixture con el agente' }
    $res['la fixture arranco (result=)'] = (WaitLog 'result=' 180)
    if ($CheckJni) { $res['(CheckJNI) CheckJNI is ON en el proceso de la fixture'] = (((& $adb -s $Serial logcat -d "--pid=$appPid") -join "`n") -match 'CheckJNI is ON') }
    $res['escenario text'] = (Scenario 'text' 'text-done')

    $fh = "$env:TEMP\e2e-text-a-$Serial.txt"
    $p = StartCtl "mem $appPid --steps /data/local/tmp/fx-text-steps.txt" $fh
    if (-not $p.WaitForExit(180000)) { $p.Kill() }
    $la = Lines $fh
    Write-Host "--- mem text-steps ---`n$($la -join "`n")`n----------------------"
    $s1 = Sec $la 1; $s2 = Sec $la 2; $s3 = Sec $la 3; $s4 = Sec $la 4; $s5 = Sec $la 5; $s7 = Sec $la 7
    $res['(1) al menos 2 coincidencias'] = ((Count $s1 '^\[mem\] obj #') -ge 2)
    $res['(1) status con la pausa en ms'] = Has $s1 '^\[mem\] status [05] .* count=\d+ pausa=\d+\.\d ms req=1 '
    $res['(1) un String'] = Has $s1 '^\[mem\] obj #\d+ Ljava/lang/String; '
    $res['(1) un [B'] = Has $s1 '^\[mem\] obj #\d+ \[B largo=\d+ '
    $res['(1) texto y posicion en los HEAP_OBJECT'] = (Has $s1 '\(texto\)=') -and (Has $s1 '\(bytes\)=') -and (Has $s1 '\(posici.n\)=\d+')
    $res['(1) retenedor Contacto via correo'] = Has $s1 ('^\[mem\]   ref tipo=0 #\d+ ' + (Q "$mem/Contacto;") + '@[0-9a-f]+ v.a=correo$')
    $res['(1) retenedor Contacto via firma'] = Has $s1 ('^\[mem\]   ref tipo=0 #\d+ ' + (Q "$mem/Contacto;") + '@[0-9a-f]+ v.a=firma$')
    $res['(2) ci: el String'] = (Has $s2 '^\[mem\] obj #\d+ Ljava/lang/String; ') -and (Has $s2 '^\[mem\] status 0 ok count=[1-9]')
    $res['(2) sin ci: 0 coincidencias y status 0'] = ((Count $s3 '^\[mem\] obj #') -eq 0) -and (Has $s3 '^\[mem\] status 0 ok count=0 ')
    $res['(3) hex en byte[]: el [B'] = Has $s4 '^\[mem\] obj #\d+ \[B largo=\d+ '
    $res['(4) max=5: 5 coincidencias y status 5'] = ((Count $s5 '^\[mem\] obj #') -eq 5) -and (Has $s5 '^\[mem\] status 5 .* count=5 ')
    $res['(5) refs del Contacto responde'] = Has $s7 '^\[mem\] status [05] .* req=7 '
    $res['(5) la fixture sigue viva'] = Alive $appPid

    $fd = "$env:TEMP\e2e-text-dump-$Serial.txt"
    $p = StartCtl "dump $appPid 5 --include com.lordmacu.fixture." $fd
    Start-Sleep -Seconds 2
    $res['(5) escenario memory-leak durante el dump'] = (Scenario 'memory-leak' 'memory-leak-done total=')
    if (-not $p.WaitForExit(60000)) { $p.Kill() }
    $ld = Lines $fd
    $res['(5) dump: traza de la fixture'] = Has $ld '-> com\.lordmacu\.fixture\.'
    $res['(5) la fixture sigue viva tras el dump'] = Alive $appPid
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
    if ($leased -and -not $KeepDevice) { & "$PSScriptRoot\emu.ps1" down -Avd inspector_2 -Owner $owner | Out-Host }
}
Write-Host "`n===== RESUMEN e2e-text ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
