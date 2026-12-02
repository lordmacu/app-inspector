# E2E Task 6 (fase 6): "que corrio cuando toque esto" (ctl taps / tap) con los escenarios `analysis` y `screens` de la fixture.
#  analysis auto -> taps live: un toque kind=click (listener AlTocar); tap live 0: hilos main, fx-handler (Handler), pool (Executor), fx-hilo (Thread) con Origen.token, approximate=false.
#  screens auto (Compose) -> taps live lista kind=screen y tap <n> trae approximate=true.
# Uso: tools\e2e-taps.ps1 [-Serial <serie>] (sin -Serial: turno con emu.ps1) [-Build] [-KeepDevice]
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
$owner = "e2e-taps-$PID"
$res = [ordered]@{}
$leased = $false
function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }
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
    $res['inspectord reiniciado'] = ($LASTEXITCODE -eq 0)
    $uid = (Sh "su 0 stat -c %u /data/data/$insp").Trim()
    if ($uid -notmatch '^\d+$') { throw "uid inesperado: $uid" }
    $lines = @((Sh "su 0 cat $allow") -split "`r?`n" | Where-Object { $_.Trim() -ne '' -and $_ -notmatch 'No such file' })
    if ($lines -notcontains $pkg) { $lines += $pkg }
    $tmp = "$env:TEMP\enabled-apps-$Serial.txt"
    [IO.File]::WriteAllText($tmp, (($lines -join "`n") + "`n"))
    & $adb -s $Serial push $tmp /data/local/tmp/enabled-apps.txt | Out-Null
    Sh "su 0 mkdir -p /data/data/$insp/files; su 0 cp /data/local/tmp/enabled-apps.txt $allow; su 0 chown ${uid}:${uid} /data/data/$insp/files $allow; su 0 restorecon -R /data/data/$insp/files" | Out-Null
    # El emulador es compartido: otra rama pudo dejar la base de la fixture en un esquema mas nuevo (SessionStoreTooNewException).
    # Se mata el Inspector (el sistema re-enlaza su servicio de accesibilidad), se borra SOLO la base de la fixture y se espera.
    Sh "su 0 sh -c 'kill `$(pidof $insp)'; su 0 rm -f /data/data/$insp/databases/$pkg.db /data/data/$insp/databases/$pkg.db-wal /data/data/$insp/databases/$pkg.db-shm" | Out-Null
    Start-Sleep -Seconds 10
    Sh "am force-stop $pkg" | Out-Null
    & $adb -s $Serial logcat -c | Out-Null
    $out = (& "$PSScriptRoot\ctl.ps1" app-launch $pkg --trace) -join "`n"
    Write-Host "ctl app-launch -> $out"
    $up = $false
    for ($i = 0; $i -lt 180 -and -not $up; $i++) {
        Start-Sleep -Milliseconds 500
        $up = ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") -match 'result='
    }
    $res['la fixture arranco (result=)'] = $up
    Start-Sleep -Seconds 20  # la traza y los ganchos de red empiezan al conectar el servicio, unos segundos tras arrancar
    Sh "am start -f 0x24000000 -n $pkg/.MainActivity --es scenario analysis --ez auto true" | Out-Null
    $done = $false
    for ($i = 0; $i -lt 60 -and -not $done; $i++) {
        Start-Sleep -Milliseconds 500
        $done = ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") -match 'analysis-done'
    }
    $res['escenario analysis terminado (analysis-done)'] = $done
    Start-Sleep -Seconds 8
    $a = ''
    for ($i = 0; $i -lt 12; $i++) {
        $a = (& "$PSScriptRoot\ctl.ps1" taps $pkg live) -join "`n"
        Write-Host "[intento $i] $($a.Substring(0, [Math]::Min(200, $a.Length)))"
        if ($a -match '"kind":"click"') { break }
        Start-Sleep -Seconds 5
    }
    Write-Host "taps -> $a"
    $res['taps: un toque kind=click con listener AlTocar'] = ($a -match '"kind":"click"[^}]*"listener":"com\.lordmacu\.fixture\.analisis\.AlTocar"')
    $idx = ([regex]::Match($a, '"index":(\d+),"kind":"click"')).Groups[1].Value
    if ($idx -eq '') { $idx = '0' }
    $t = (& "$PSScriptRoot\ctl.ps1" tap $pkg live $idx) -join "`n"
    Write-Host "tap $idx -> $t"
    $res['tap: approximate=false'] = ($t -match '"approximate":false')
    $res['tap: hilo principal (main)'] = ($t -match '"name":"main","via":null')
    $res['tap: fx-handler via Handler'] = ($t -match '"name":"fx-handler","via":"Handler"')
    $res['tap: hilo del pool via Executor'] = ($t -match '"via":"Executor"')
    $res['tap: fx-hilo via Thread'] = ($t -match '"name":"fx-hilo","via":"Thread"')
    $res['tap: Origen.token en los 3 hilos disparados (>= 3 veces; main no lo llama)'] = (([regex]::Matches($t, 'Origen\.token')).Count -ge 3)
    # Compose: escenario screens (inicio -> detalle/{id}), kind=screen y ancla aproximada.
    Sh "am start -f 0x24000000 -n $pkg/.MainActivity --es scenario screens --ez auto true" | Out-Null
    $done = $false
    for ($i = 0; $i -lt 60 -and -not $done; $i++) {
        Start-Sleep -Milliseconds 500
        $done = ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") -match 'scenario-done'
    }
    $res['escenario screens terminado'] = $done
    Start-Sleep -Seconds 6
    $b = (& "$PSScriptRoot\ctl.ps1" taps $pkg live) -join "`n"
    Write-Host "taps (screens) -> $b"
    $res['taps: entradas kind=screen'] = ($b -match '"kind":"screen"')
    $sidx = ([regex]::Match($b, '"index":(\d+),"kind":"screen"')).Groups[1].Value
    if ($sidx -ne '') {
        $u = (& "$PSScriptRoot\ctl.ps1" tap $pkg live $sidx) -join "`n"
        Write-Host "tap $sidx -> $u"
        $res['tap screen: approximate=true'] = ($u -match '"approximate":true')
    } else { $res['tap screen: approximate=true'] = $false }
} catch {
    $res['sin errores del script'] = $false
    Write-Host $_
} finally {
    if ($leased -and -not $KeepDevice) { & "$PSScriptRoot\emu.ps1" down -Owner $owner | Out-Host }
}
Write-Host "`n===== RESUMEN e2e-taps ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
