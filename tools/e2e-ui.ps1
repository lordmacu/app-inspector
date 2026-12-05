# E2E Task R3 (ronda 3): UI — árbol con screenW/H reales, screenshot PNG y toque por id de nodo.
#  analysis (auto=false) -> AnalisisActivity con el botón boton_analisis estable (no se autotoca).
#  ui: screenW/H > 0 y el nodo boton_analisis existe.
#  screenshot (CLI de Node: inspector screenshot): guarda un PNG válido en el PC.
#  ui-tap --id <id del nodo boton_analisis>: dispara AlTocar -> analysis-done en logcat (el toque pegó en la vista correcta).
# Uso: tools\e2e-ui.ps1 [-Serial <serie>] (sin -Serial: turno con emu.ps1) [-Build] [-KeepDevice]
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
$owner = "e2e-ui-$PID"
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
    Start-Sleep -Seconds 20  # la traza empieza unos segundos tras arrancar
    # «Permitir intervenir» para la app (lo exige ui-tap / ui-input); desde la PC no pide confirmacion en el telefono.
    $iv = (& "$PSScriptRoot\ctl.ps1" iv $pkg allow on) -join "`n"
    Write-Host "iv allow on -> $iv"
    # Pantalla estable: AnalisisActivity con boton_analisis, sin autotoque (auto=false).
    Sh "am start -f 0x24000000 -n $pkg/.MainActivity --es scenario analysis --ez auto false" | Out-Null
    Start-Sleep -Seconds 6
    # --- ui: screenW/H reales y el nodo del boton ---
    $uiRaw = (& "$PSScriptRoot\ctl.ps1" ui $pkg) -join "`n"
    Write-Host "ui -> $($uiRaw.Substring(0, [Math]::Min(300, $uiRaw.Length)))"
    $ui = $null; try { $ui = $uiRaw | ConvertFrom-Json } catch { }
    $res['ui: screenW/H no nulos'] = ($ui -and $ui.screenW -gt 0 -and $ui.screenH -gt 0)
    $boton = $null
    if ($ui) { $boton = @($ui.nodes | Where-Object { $_.viewId -and ($_.viewId -like "*boton_analisis") })[0] }
    $res['ui: aparece el nodo boton_analisis'] = ($null -ne $boton)
    # --- screenshot (CLI de Node): guarda un PNG valido ---
    $pngName = "e2e-ui-shot-$PID.png"; $png = Join-Path $root $pngName
    if (Test-Path $png) { Remove-Item $png -Force }
    Push-Location $root
    try { $shotJson = (& node "$PSScriptRoot\inspector-cli\bin\inspector.js" --serial $Serial --no-verify-peer screenshot $pkg --out $pngName) -join "`n" } finally { Pop-Location }
    Write-Host "screenshot -> $shotJson"
    $pngOk = $false
    if (Test-Path $png) {
        $bytes = [IO.File]::ReadAllBytes($png)
        $pngOk = ($bytes.Length -gt 100 -and $bytes[0] -eq 0x89 -and $bytes[1] -eq 0x50 -and $bytes[2] -eq 0x4E -and $bytes[3] -eq 0x47)
    }
    $res['screenshot: PNG valido guardado en el PC'] = $pngOk
    Remove-Item $png -Force -ErrorAction SilentlyContinue
    # --- ui-tap por id del nodo: dispara AlTocar -> analysis-done ---
    & $adb -s $Serial logcat -c | Out-Null
    if ($boton) {
        $tapJson = (& "$PSScriptRoot\ctl.ps1" ui-tap $pkg --id $boton.id) -join "`n"
        Write-Host "ui-tap --id $($boton.id) -> $tapJson"
        $res['ui-tap: responde con el nodo tocado'] = ($tapJson -match "\`"id\`":$($boton.id)")
        $done = $false
        for ($i = 0; $i -lt 30 -and -not $done; $i++) {
            Start-Sleep -Milliseconds 500
            $done = ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") -match 'analysis-done'
        }
        $res['ui-tap por id: el toque pego en boton_analisis (analysis-done)'] = $done
        # El click real quedo grabado como toque con el listener AlTocar.
        $taps = (& "$PSScriptRoot\ctl.ps1" taps $pkg live) -join "`n"
        $res['taps: el toque sintetico quedo como kind=click de AlTocar'] = ($taps -match '"kind":"click"[^}]*AlTocar')
    } else {
        $res['ui-tap: responde con el nodo tocado'] = $false
        $res['ui-tap por id: el toque pego en boton_analisis (analysis-done)'] = $false
        $res['taps: el toque sintetico quedo como kind=click de AlTocar'] = $false
    }
} catch {
    $res['sin errores del script'] = $false
    Write-Host ("ERROR: " + ($_ | Out-String))
    Write-Host ("STACK: " + $_.ScriptStackTrace)
} finally {
    if ($leased -and -not $KeepDevice) { & "$PSScriptRoot\emu.ps1" down -Owner $owner | Out-Host }
}
Write-Host "`n===== RESUMEN e2e-ui ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
