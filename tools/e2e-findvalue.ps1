# E2E Task 4 (fase 6): "de donde salio este valor" (ctl find-value) con el escenario `analysis` de la fixture.
#  app-launch --trace + escenario analysis (auto) -> find-value live fx-origen-7731: origen = retorno de Origen.token y
#  recorrido Cadena.a/b/c; find-value live fx-red-5521: origen de red (GET /token) y luego Cadena.usar.
# Uso: tools\e2e-findvalue.ps1 [-Serial <serie>] (sin -Serial: turno con emu.ps1) [-Build] [-KeepDevice]
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
$owner = "e2e-findvalue-$PID"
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
    # Cadena.usar corre en el hilo principal (main.post): sin --main el agente no los traza
    $out = (& "$PSScriptRoot\ctl.ps1" app-launch $pkg --trace --main) -join "`n"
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
        $a = (& "$PSScriptRoot\ctl.ps1" find-value $pkg live fx-origen-7731) -join "`n"
        Write-Host "[intento $i] $($a.Substring(0, [Math]::Min(120, $a.Length)))"
        if ($a -match '"total":[1-9]') { break }
        Start-Sleep -Seconds 5
    }
    Write-Host "find-value fx-origen-7731 -> $a"
    $res['origen = retorno de Origen.token'] = ($a -match '"origin":\{[^}]*"label":"[^"]*Origen\.token')
    $res['recorrido con Cadena.a, b y c'] = ($a -match 'Cadena\.a' -and $a -match 'Cadena\.b' -and $a -match 'Cadena\.c')
    # Los intercambios HTTP de una sesion VIVA salen al cerrarla (el indexador vacia las conexiones al final): se cierra y se consulta por id.
    Sh "am force-stop $pkg" | Out-Null
    Start-Sleep -Seconds 8
    $sess = (& "$PSScriptRoot\ctl.ps1" sessions $pkg) -join "`n"
    $sid = ([regex]::Matches($sess, '"id":(\d+)') | Select-Object -First 1).Groups[1].Value
    $b = (& "$PSScriptRoot\ctl.ps1" find-value $pkg $sid fx-red-5521) -join "`n"
    Write-Host "find-value (sesion $sid) fx-red-5521 -> $b"
    # El servidor de la fixture corre en el mismo proceso: su argumento en la traza (TokenServer.gz) es anterior a la lectura TLS,
    # asi que la regla da outsideTrace; se exige que la respuesta de red y Cadena.usar esten en la cadena.
    $res['respuesta de red GET /token en la cadena (src 2)'] = ($b -match '"src":2[^}]*GET /token')
    $res['luego Cadena.usar'] = ($b -match 'Cadena\.usar')
} catch {
    $res['sin errores del script'] = $false
    Write-Host $_
} finally {
    if ($leased -and -not $KeepDevice) { & "$PSScriptRoot\emu.ps1" down -Owner $owner | Out-Host }
}
Write-Host "`n===== RESUMEN e2e-findvalue ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
