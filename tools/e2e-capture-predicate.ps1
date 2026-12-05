# E2E B5: inspector_capture por predicado (capture <pkg> --returns [B --in-app [--arm]) de punta a punta con la fixture ofuscada.
#  (1) dry-run lista un metodo (I)[B (Repo.leerBytes ofuscado) y no arma nada. (2) --arm lo arma (matched<=64, gancho capp.).
#  (3) tras rerun de estado-retorno, captures muestra capturas y capture-get trae el byte[] completo (4 bytes LE de algun i).
# Uso: tools\e2e-capture-predicate.ps1 [-Serial <serie>] [-Build] [-KeepDevice] [-NoPrepare]   (solo emulador)
#   sin -Serial presta el emulador con emu.ps1; en el Redmi (SERIAL) usar -Serial SERIAL -NoPrepare (nunca pm clear).
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice, [switch]$NoPrepare)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$insp = 'com.lordmacu.inspector'
$pkg = 'com.lordmacu.fixture'
$owner = "e2e-cappred-$PID"
$res = [ordered]@{}
$leased = $false
$a11yPrev = $null
$script:Serial = $Serial

function Sh([string]$cmd) { return ((& $adb -s $script:Serial shell $cmd) -join "`n") }
function Ctl([string[]]$parts) { return ((& "$PSScriptRoot\ctl.ps1" @parts) -join "`n") }
function Show([string]$label, [string]$out) { Write-Host ("ctl $label -> " + $out.Substring(0, [Math]::Min(900, $out.Length))); return $out }
function Json([string]$s) { try { $s | ConvertFrom-Json } catch { $null } }
function WaitLog([string]$pattern, [int]$secs) {
    $end = (Get-Date).AddSeconds($secs)
    while ((Get-Date) -lt $end) {
        if ((((& $adb -s $script:Serial logcat -d -s fixture:I) -join "`n")) -match $pattern) { return $true }
        Start-Sleep -Milliseconds 500
    }
    return $false
}
function WaitA11y([int]$secs = 40) {
    for ($t = 0; $t -lt $secs; $t++) { if ((Ctl @('ui', $insp)) -match '"nodes"') { return $true }; Start-Sleep -Seconds 1 }
    return $false
}
# Todos los metodos (de todas las clases) cuya firma JNI case un patron regex.
function MethodSigs($j) { return @($j.classes | ForEach-Object { $_.methods } | ForEach-Object { $_.sig }) }
# En fisico (release) la sesion tarda en quedar viva ("grabando"); se reintenta la consulta hasta que responde JSON (no 'err ... grabando').
function CtlJsonWait([string[]]$parts, [int]$secs = 45) {
    for ($t = 0; $t -lt $secs; $t++) {
        $o = Ctl $parts
        if ($o -match '^\s*\{') { return $o }
        Start-Sleep -Seconds 1
    }
    return (Ctl $parts)
}

try {
    if (-not $Serial) {
        $leased = $true
        $o = @(& "$PSScriptRoot\emu.ps1" up -Owner $owner)
        $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
        if (-not $Serial) { throw 'emu.ps1 up no devolvio un serial' }
        $script:Serial = $Serial
    }
    # pm clear borra los datos del Inspector: fuera de un emulador solo con -NoPrepare
    if ($Serial -and $Serial -notmatch '^emulator-\d+$' -and -not $NoPrepare) { throw "$Serial no es un emulador: usa -NoPrepare (sin pm clear ni demo-tarea9)" }
    $env:ANDROID_SERIAL = $Serial
    Write-Host "Dispositivo: $Serial"
    $a11yPrev = (Sh 'settings get secure enabled_accessibility_services').Trim()
    if ($Build) {
        & "$root\gradlew.bat" -p $root :app:assembleDebug :fixture:assembleRelease --console=plain | Out-Null
        $res['Compilar'] = ($LASTEXITCODE -eq 0)
    }
    & $adb -s $Serial install -r "$root\fixture\build\outputs\apk\release\fixture-release.apk" | Out-Null
    $res['Instalar la fixture'] = ($LASTEXITCODE -eq 0)
    if (-not $NoPrepare) {
        Sh "am force-stop $insp" | Out-Null
        Sh "pm clear $insp" | Out-Null
        & "$PSScriptRoot\demo-tarea9.ps1" -Pkg $pkg -Serial $Serial -NoBuild | Out-Host
        $res['Preparar el Inspector (permisos, daemon, accesibilidad)'] = ($LASTEXITCODE -eq 0)
    }
    Sh "am start -W -n $insp/.MainActivity" | Out-Null
    $res['Servicio de accesibilidad atiende consultas'] = (WaitA11y 40)

    # Lanzar la fixture y correr el escenario que carga Repo (byte[]) + MainActivity.
    Sh "am force-stop $pkg" | Out-Null
    $r = Show 'app-launch' (Ctl @('app-launch', $pkg))
    $res['app-launch'] = ($r -match '"started":true')
    & $adb -s $script:Serial logcat -c | Out-Null
    Sh "am start -f 0x10008000 -n $pkg/.MainActivity --es scenario estado-retorno --ei n 20" | Out-Null
    $res['escenario estado-retorno (carga Repo + MainActivity)'] = (WaitLog 'estado retorno listo' 120)

    # (1) dry-run
    $jd = Json (Show 'capture --returns [B --in-app (dry-run)' (CtlJsonWait @('capture', $pkg, '--returns', '[B', '--in-app')))
    $sigs = @($jd.methods | ForEach-Object { $_.sig })
    $res['(1) dry-run lista un metodo (I)[B'] = ($null -ne $jd -and [int]$jd.matched -ge 1 -and ($sigs -contains '(I)[B'))
    $res['(1b) dry-run no arma nada'] = ($null -ne $jd -and -not $jd.armed -and -not $jd.applied)
    # (2) arm
    $ja = Json (Show 'capture --returns [B --in-app --arm' (CtlJsonWait @('capture', $pkg, '--returns', '[B', '--in-app', '--arm')))
    if ($null -ne $ja) { Write-Host "matched=$($ja.matched) armed=$(@($ja.armed).Count)" }
    $res['(2) --arm: matched<=64, armed>=1'] = ($null -ne $ja -and [int]$ja.matched -ge 1 -and [int]$ja.matched -le 64 -and @($ja.armed).Count -ge 1)
    $armedTxt = ($ja | ConvertTo-Json -Depth 6 -Compress)
    if ($armedTxt -match 'capp\.') { $res['(2b) gancho capp.'] = $true } else { Write-Host 'aviso: no se ve el prefijo capp. en la respuesta' }
    Start-Sleep -Seconds 3
    # (3) rerun
    & $adb -s $script:Serial logcat -c | Out-Null
    Sh "am start -f 0x10008000 -n $pkg/.MainActivity --es scenario estado-retorno --ei n 20" | Out-Null
    $res['escenario estado-retorno (2a vez)'] = (WaitLog 'estado retorno listo' 120)
    $jc = $null; $items = @()
    for ($t = 0; $t -lt 20; $t++) {
        $jc = Json (Ctl @('captures', $pkg))
        $items = @($jc.captures)
        if ($items.Count -gt 0 -and $items[0]) { break }
        Start-Sleep -Seconds 1
    }
    Show 'captures' ($jc | ConvertTo-Json -Depth 6 -Compress) | Out-Null
    $res['(3) captures muestra capturas'] = ($items.Count -gt 0 -and $items[0])
    $okb = $false
    if ($items.Count -gt 0 -and $items[0]) {
        $ret = @($items | Where-Object { $_.phase -eq 'return' })
        $id = if ($ret.Count -gt 0) { $ret[0].id } else { $items[0].id }
        $graw = Show "capture-get $id" (Ctl @('capture-get', $pkg, "$id"))
        if ($graw -match 'capp\.') { Write-Host 'nombre capp. visible' }
        foreach ($m in [regex]::Matches($graw, '"bytes"\s*:\s*"([A-Za-z0-9+/=]+)"')) {
            $b = [Convert]::FromBase64String($m.Groups[1].Value)
            if ($b.Length -eq 4) { $i = [BitConverter]::ToInt32($b, 0); if ($i -ge 0 -and $i -lt 20) { $okb = $true } }
        }
    }
    $res['(4) capture-get trae el byte[] completo (4 bytes LE de i en 0..19)'] = $okb
}
catch { Write-Host "ERROR: $_"; $res['Sin errores del script'] = $false }
finally {
    try {
        if ($null -ne $a11yPrev) {
            if ($a11yPrev -and $a11yPrev -ne 'null') { Sh "settings put secure enabled_accessibility_services '$a11yPrev'" | Out-Null }
            else { Sh 'settings delete secure enabled_accessibility_services' | Out-Null }
        }
    } catch { }
    if ($leased -and -not $KeepDevice) { try { & "$PSScriptRoot\emu.ps1" down -Owner $owner | Out-Host } catch { Write-Host "emu.ps1 down fallo: $_" } }
}

Write-Host "`n===== RESUMEN e2e capture-predicate ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Count -eq 0 -or ($res.Values -contains $false)) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
