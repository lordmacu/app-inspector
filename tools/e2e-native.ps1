# E2E Task 1 (fase 4): aviso de red nativa. Lanza la fixture con el agente (traza apagada) y el escenario `native`
# (System.loadLibrary("cronet_fx"), una .so dentro del APK); `ctl dump <pid> 5` tiene que imprimir
# `[native] cronet libcronet_fx.so`, y un SEGUNDO dump (conexion nueva, secuencial: el agente admite un cliente a la vez)
# lo vuelve a mostrar (re-emision al conectar). Sin escenario `native` no hay ninguna linea [native].
# Uso: tools\e2e-native.ps1 [-Serial <serie>]  (sin -Serial: presta inspector_2 con emu.ps1) [-Build] [-KeepDevice]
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
$leased = $false

function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }

# Lanza la fixture con el agente y espera a que arranque; devuelve el pid ('' si falla).
function Launch-Fixture {
    Sh "am force-stop $pkg" | Out-Null
    & $adb -s $Serial logcat -c | Out-Null
    $out = (& "$PSScriptRoot\ctl.ps1" launch $pkg) -join "`n"
    Write-Host "ctl launch -> $out"
    $p = ''
    if ($out -match '^ok (\d+)') { $p = $Matches[1] }
    if (-not $p) { return '' }
    $up = $false
    for ($i = 0; $i -lt 180 -and -not $up; $i++) {
        Start-Sleep -Milliseconds 500
        $up = ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") -match 'result='
    }
    if (-not $up) { return '' }
    return $p
}
function Dump-Native([string]$procId) {
    $o = (& "$PSScriptRoot\ctl.ps1" dump $procId 5 --no-trace) -join "`n"
    Write-Host "--- dump $procId ---`n$o`n--------------------"
    return @($o -split "`r?`n" | Where-Object { $_ -match '^\[native\] ' })
}

try {
    if (-not $Serial) {
        $leased = $true  # antes de `up`: si falla tras tomar el turno, el finally lo suelta
        $o = @(& "$PSScriptRoot\emu.ps1" up -Avd inspector_2 -Owner "e2e-native-$PID")
        $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
        if (-not $Serial) { throw "emu.ps1 up no devolvio un serial: $($o -join ' ')" }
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

    # La allowlist va DESPUES de reiniciar el daemon.
    $uid = (Sh "su 0 stat -c %u /data/data/$insp").Trim()
    if ($uid -notmatch '^\d+$') { throw "uid inesperado: $uid" }
    $lines = @((Sh "su 0 cat $allow") -split "`r?`n" | Where-Object { $_.Trim() -ne '' -and $_ -notmatch 'No such file' })
    if ($lines -notcontains $pkg) { $lines += $pkg }
    $tmp = "$env:TEMP\enabled-apps-$Serial.txt"
    [IO.File]::WriteAllText($tmp, (($lines -join "`n") + "`n"))
    & $adb -s $Serial push $tmp /data/local/tmp/enabled-apps.txt | Out-Null
    Sh "su 0 mkdir -p /data/data/$insp/files; su 0 cp /data/local/tmp/enabled-apps.txt $allow; su 0 chown ${uid}:${uid} /data/data/$insp/files $allow; su 0 restorecon -R /data/data/$insp/files" | Out-Null
    $res['Allowlist con la fixture'] = ((Sh "su 0 cat $allow") -split "`r?`n" -contains $pkg)

    # 1) Sin escenario native: ninguna linea [native].
    $appPid = Launch-Fixture
    $res['launch sin escenario -> ok <pid>'] = ($appPid -ne '')
    if (-not $appPid) { throw 'no se pudo lanzar la fixture con el agente' }
    $none = @(Dump-Native $appPid)
    $res['sin escenario native: ninguna linea [native]'] = ($none.Count -eq 0)

    # 2) Con escenario native, ANTES de conectar (la .so aparece tarde; el aviso espera en el backlog / se re-emite).
    $appPid = Launch-Fixture
    $res['launch con escenario -> ok <pid>'] = ($appPid -ne '')
    if (-not $appPid) { throw 'no se pudo lanzar la fixture con el agente' }
    Sh "am start -f 0x20000000 -n $pkg/.MainActivity --es scenario native" | Out-Null
    $done = $false
    for ($i = 0; $i -lt 30 -and -not $done; $i++) {
        Start-Sleep -Milliseconds 500
        $done = ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") -match 'scenario-done native'
    }
    $res['escenario native terminado (scenario-done)'] = $done
    $err = ((& $adb -s $Serial logcat -d -s fixture:E) -join "`n") -match 'scenario-error'
    $res['loadLibrary sin scenario-error'] = (-not $err)
    Start-Sleep -Seconds 2  # el hilo inspector-scan reescanea cada 200 ms tras lib.load
    $d1 = @(Dump-Native $appPid)
    $res['dump 1: [native] cronet libcronet_fx.so'] = (@($d1 | Where-Object { $_ -match '^\[native\] cronet libcronet_fx\.so' }).Count -ge 1)
    # Review Focus 1: conexion nueva -> el aviso vuelve a llegar.
    $d2 = @(Dump-Native $appPid)
    if ($d2.Count -eq 0) { Start-Sleep -Seconds 2; $d2 = @(Dump-Native $appPid) }  # el cierre del cliente anterior puede tardar
    $res['dump 2 (conexion nueva): vuelve a mostrar [native] cronet libcronet_fx.so'] = (@($d2 | Where-Object { $_ -match '^\[native\] cronet libcronet_fx\.so' }).Count -ge 1)

    $res['Fixture sigue viva (mismo pid)'] = ((Sh "pidof $pkg").Trim() -split '\s+') -contains $appPid
    $res["wrap.$pkg vacio"] = ((Sh "getprop wrap.$pkg").Trim() -eq '')
    $all = (& $adb -s $Serial logcat -d) -join "`n"
    $fatal = ($all -match "Process: $([regex]::Escape($pkg)), PID: $appPid\b") -or ($all -match "Fatal signal .* pid $appPid \(")
    $res['Sin FATAL EXCEPTION ni Fatal signal del pid'] = (-not $fatal)
    foreach ($m in [regex]::Matches($all, 'inspector\s*:\s*nativas:[^\r\n]*')) { Write-Host "(agente) $($m.Value)" }
} catch {
    $res['sin errores del script'] = $false
    Write-Host $_
} finally {
    if ($Serial) {  # limpieza siempre: sin wrap ni fixture colgados aunque el script falle
        try { Sh "setprop wrap.$pkg ''; am force-stop $pkg" | Out-Null } catch { }
    }
    if ($leased -and -not $KeepDevice) { & "$PSScriptRoot\emu.ps1" down -Avd inspector_2 -Owner "e2e-native-$PID" | Out-Host }
}
Write-Host "`n===== RESUMEN e2e-native ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
