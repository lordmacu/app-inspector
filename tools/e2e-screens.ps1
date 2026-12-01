# E2E Tarea 3 (fase 3): ganchos fijos de pantalla e interfaz. Lanza la fixture con el agente (traza apagada), conecta con
# `dump --no-trace --pretty` y dispara el escenario `screens` (auto=true); verifica activity.resume de ViewsActivity y de
# ComposeActivity, dialog.show/dismiss, window.add/remove, ui.longclick del titulo y los dos ui.click: el del TextView `titulo` (sin listener -> null) y el del
# boton (listener = clase AbrirDetalle, con su nombre ofuscado segun el mapping.txt de la fixture).
# Uso: tools\e2e-screens.ps1 [-Serial <serie>]  (sin -Serial: presta inspector_2 con emu.ps1) [-Build] [-KeepDevice]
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

function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }

try {
    # Sin -Serial se pide el emulador inspector_2 (sin ventana) con `emu.ps1 up` y se suelta al final (finally).
    if (-not $Serial) {
        $o = @(& "$PSScriptRoot\emu.ps1" up -Avd inspector_2 -Owner "e2e-screens-$PID")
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

    # Nombre ofuscado de AbrirDetalle (el dump muestra el nombre simple de la clase).
    $mapping = "$root\fixture\build\outputs\mapping\release\mapping.txt"
    $abrir = ''
    if (Test-Path $mapping) {
        $m = Select-String -Path $mapping -Pattern '^com\.lordmacu\.fixture\.screens\.AbrirDetalle -> (\S+):$' | Select-Object -First 1
        if ($m) { $abrir = ($m.Matches[0].Groups[1].Value -split '\.')[-1] }
    }
    $res["mapping: AbrirDetalle -> '$abrir'"] = ($abrir -ne '')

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

    # Lanzar con el agente (traza apagada) y esperar a que la fixture termine de arrancar (modo wrap: lento).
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

    # dump en segundo plano; el escenario corre con el cliente ya conectado.
    $f = "$env:TEMP\e2e-screens-$Serial.txt"
    $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + "dump $appPid 20 --no-trace --pretty"
    $p = Start-Process -FilePath $adb -ArgumentList "-s $Serial shell `"su 0 sh -c '$inner'`"" -RedirectStandardOutput $f -NoNewWindow -PassThru
    Start-Sleep -Seconds 3
    # SINGLE_TOP: el Intent nuevo entra por onNewIntent y abre ViewsActivity (auto=true: Compose navega solo).
    Sh "am start -f 0x20000000 -n $pkg/.MainActivity --es scenario screens --ez auto true" | Out-Null
    $done = $false
    for ($i = 0; $i -lt 30 -and -not $done; $i++) {
        Start-Sleep -Milliseconds 500
        $done = ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") -match 'scenario-done'
    }
    $res['escenario screens terminado (scenario-done)'] = $done
    if (-not $p.WaitForExit(40000)) { $p.Kill() }
    $dump = [IO.File]::ReadAllText($f, [Text.Encoding]::UTF8)
    Write-Host "--- salida (--no-trace --pretty) ---`n$dump`n-----------------------"
    $hl = @($dump -split "`r?`n" | Where-Object { $_ -match '^\[(screen|ui)\] ' })
    function Has([string]$pattern) { return (@($hl | Where-Object { $_ -match $pattern }).Count -ge 1) }

    $res['activity.resume ViewsActivity@'] = Has '^\[screen\] activity\.resume ViewsActivity@[0-9a-f]+$'
    $res['activity.resume ComposeActivity@'] = Has '^\[screen\] activity\.resume ComposeActivity@[0-9a-f]+$'
    $res['activity.create ViewsActivity@'] = Has '^\[screen\] activity\.create ViewsActivity@'
    $res['activity.pause ViewsActivity@'] = Has '^\[screen\] activity\.pause ViewsActivity@'
    # mShowing antes de la llamada: el show real ve false y el dismiss real ve true.
    $res['dialog.show (mShowing=false)'] = Has '^\[screen\] dialog\.show \S+@[0-9a-f]+ false$'
    $res['dialog.dismiss (mShowing=true)'] = Has '^\[screen\] dialog\.dismiss \S+@[0-9a-f]+ true$'
    $res['window.remove'] = Has '^\[screen\] window\.remove \S+@[0-9a-f]+$'
    $res['window.add (vista, tipo int, titulo)'] = Has '^\[screen\] window\.add \S+@[0-9a-f]+ \d+ \S'
    # Review Focus 2: ruta de campos con intermedio null (TextView sin listener) -> null, nunca <?> ni excepcion.
    $res['ui.click del titulo (TextView) con listener null'] = Has '^\[ui\] ui\.click TextView@[0-9a-f]+ null -?\d+$'
    $res['ui.longclick del titulo (TextView) con listener null'] = Has '^\[ui\] ui\.longclick TextView@[0-9a-f]+ null -?\d+$'
    $res["ui.click del boton con listener $abrir@ (AbrirDetalle)"] = ($abrir -ne '') -and (Has "^\[ui\] ui\.click Button@[0-9a-f]+ $([regex]::Escape($abrir))@[0-9a-f]+ -?\d+$")
    $res['ningun valor ilegible (<?>) en screen/ui'] = (@($hl | Where-Object { $_ -match '<\?>' }).Count -eq 0)

    $alive = (Sh "pidof $pkg").Trim()
    $res['Fixture sigue viva (mismo pid)'] = (($alive -split '\s+') -contains $appPid)
    $res["wrap.$pkg vacio"] = ((Sh "getprop wrap.$pkg").Trim() -eq '')
    $all = (& $adb -s $Serial logcat -d) -join "`n"
    $fatal = ($all -match "Process: $([regex]::Escape($pkg)), PID: $appPid\b") -or ($all -match "Fatal signal .* pid $appPid \(")
    $res['Sin FATAL EXCEPTION ni Fatal signal del pid'] = (-not $fatal)
    foreach ($m in [regex]::Matches($all, 'inspector\s*:\s*gancho \d+ (activity|dialog|window|ui)\.[^\r\n]*')) { Write-Host "(agente) $($m.Value)" }
} catch {
    $res['sin errores del script'] = $false
    Write-Host $_
} finally {
    if ($leased -and -not $KeepDevice) { & "$PSScriptRoot\emu.ps1" down -Avd inspector_2 -Owner "e2e-screens-$PID" | Out-Host }
}
Write-Host "`n===== RESUMEN e2e-screens ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
