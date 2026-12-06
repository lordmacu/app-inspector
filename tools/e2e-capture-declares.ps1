# E2E tanda 2-A: `capture --declares` y candidates de `capture` con la fixture ofuscada (escenario `colision`).
#  uno.Firma y dos.Firma comparten nombre corto tras R8; solo dos declara mkSumStrings(String,String). Oraculo: el escenario
#  registra en el log javaClass.name de las dos.
#  (1) capture uno.<a>.mkSumStrings -> "no disponible" + candidates=[dos.<a>]. (2) classes/capture --declares mkSumStrings --in-app -> matched 1.
#  (3) --arm + escenario -> captures --method mkSumStrings da filas (#7: gancho capp.). (4) con el nombre ofuscado de Repo.leerBytes
#  (sacado del dry-run --returns [B): --declares lo lista (o se rechaza por mas de 64 al armar).
# Uso: tools\e2e-capture-declares.ps1 [-Serial <serie>] [-Build] [-KeepDevice] [-NoPrepare]   (solo emulador; nunca el Redmi sin -NoPrepare)
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice, [switch]$NoPrepare)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$insp = 'com.lordmacu.inspector'
$pkg = 'com.lordmacu.fixture'
$owner = "e2e-capdecl-$PID"
$res = [ordered]@{}
$leased = $false
$a11yPrev = $null
$script:Serial = $Serial

function Sh([string]$cmd) { return ((& $adb -s $script:Serial shell $cmd) -join "`n") }
function Ctl([string[]]$parts) { return ((& "$PSScriptRoot\ctl.ps1" @parts) -join "`n") }
function Show([string]$label, [string]$out) { Write-Host ("ctl $label -> " + $out.Substring(0, [Math]::Min(900, $out.Length))); return $out }
function Json([string]$s) { try { $s | ConvertFrom-Json } catch { $null } }
function LogText { return ((& $adb -s $script:Serial logcat -d -s fixture:I) -join "`n") }
function WaitLog([string]$pattern, [int]$secs) {
    $end = (Get-Date).AddSeconds($secs)
    while ((Get-Date) -lt $end) { if ((LogText) -match $pattern) { return $true }; Start-Sleep -Milliseconds 500 }
    return $false
}
function WaitA11y([int]$secs = 40) {
    for ($t = 0; $t -lt $secs; $t++) { if ((Ctl @('ui', $insp)) -match '"nodes"') { return $true }; Start-Sleep -Seconds 1 }
    return $false
}
function CtlJsonWait([string[]]$parts, [int]$secs = 45) {
    for ($t = 0; $t -lt $secs; $t++) {
        $o = Ctl $parts
        if ($o -match '^\s*\{') { return $o }
        Start-Sleep -Seconds 1
    }
    return (Ctl $parts)
}
function RunColision { & $adb -s $script:Serial logcat -c | Out-Null; Sh "am start -f 0x10008000 -n $pkg/.MainActivity --es scenario colision --ei n 20" | Out-Null; return (WaitLog 'colision listo' 120) }

try {
    if (-not $Serial) {
        $leased = $true
        $o = @(& "$PSScriptRoot\emu.ps1" up -Owner $owner)
        $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
        if (-not $Serial) { throw 'emu.ps1 up no devolvio un serial' }
        $script:Serial = $Serial
    }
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

    Sh "am force-stop $pkg" | Out-Null
    $r = Show 'app-launch' (Ctl @('app-launch', $pkg))
    $res['app-launch'] = ($r -match '"started":true')
    $res['escenario colision'] = (RunColision)
    $m = [regex]::Match((LogText), 'colision uno=(\S+) dos=(\S+)')
    $uno = $m.Groups[1].Value; $dos = $m.Groups[2].Value
    Write-Host "oraculo: uno=$uno dos=$dos"
    $res['oraculo: las dos clases tienen el mismo nombre corto'] = ($uno -and $dos -and ($uno.Split('.')[-1] -eq $dos.Split('.')[-1]) -and $uno -ne $dos)

    # (1) clase equivocada -> no disponible + candidates
    $j1 = Json (Show 'capture uno.<a>.mkSumStrings' (CtlJsonWait @('capture', $pkg, "$uno.mkSumStrings")))
    $cands = @($j1.candidates | ForEach-Object { $_.class })
    $res['(1) no disponible'] = ($null -ne $j1 -and $j1.state -match 'no disponible|se arm')
    $res['(1b) candidates trae dos.<a>'] = ($cands -contains $dos)
    $res['(1c) hint con --declares'] = ($null -ne $j1 -and "$($j1.hint)" -match '--declares mkSumStrings')

    # (2) classes / capture dry-run por declares
    $jc = Json (Show 'classes --declares mkSumStrings --in-app' (CtlJsonWait @('classes', $pkg, '--declares', 'mkSumStrings', '--in-app')))
    $res['(2) classes --declares lista solo dos.<a>'] = ($null -ne $jc -and @($jc.classes).Count -eq 1 -and (@($jc.classes.class) -contains ('L' + $dos.Replace('.', '/') + ';')))
    $jd = Json (Show 'capture --declares mkSumStrings --in-app (dry-run)' (CtlJsonWait @('capture', $pkg, '--declares', 'mkSumStrings', '--in-app')))
    $res['(2b) dry-run matched 1'] = ($null -ne $jd -and [int]$jd.matched -eq 1 -and -not $jd.armed)

    # (3) arm + escenario -> captures por nombre de metodo (#7)
    $ja = Json (Show 'capture --declares mkSumStrings --in-app --arm' (CtlJsonWait @('capture', $pkg, '--declares', 'mkSumStrings', '--in-app', '--arm')))
    $res['(3) --arm armed 1'] = ($null -ne $ja -and @($ja.armed).Count -eq 1)
    Start-Sleep -Seconds 3
    $res['escenario colision (2a vez)'] = (RunColision)
    $items = @()
    for ($t = 0; $t -lt 20; $t++) {
        $jm = Json (Ctl @('captures', $pkg, '--method', 'mkSumStrings'))
        $items = @($jm.captures)
        if ($items.Count -gt 0 -and $items[0]) { break }
        Start-Sleep -Seconds 1
    }
    $res['(3b) captures --method mkSumStrings da filas (#7, gancho capp.)'] = ($items.Count -gt 0 -and $items[0])

    # (4) nombre ofuscado de Repo.leerBytes: sale del dry-run --returns [B (firma (I)[B)
    $jr = Json (CtlJsonWait @('capture', $pkg, '--returns', '[B', '--in-app'))
    $leer = @($jr.methods | Where-Object { $_.sig -eq '(I)[B' } | Select-Object -First 1)[0]
    if ($leer) {
        $j4 = Json (Show "capture --declares $($leer.method) --in-app" (CtlJsonWait @('capture', $pkg, '--declares', $leer.method, '--in-app')))
        $res['(4) --declares <leerBytes ofuscado> incluye el Repo'] = ($null -ne $j4 -and (@($j4.methods | ForEach-Object { $_.class }) -contains $leer.class))
    } else { $res['(4) se encontro Repo.leerBytes en el dry-run --returns'] = $false }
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

Write-Host "`n===== RESUMEN e2e capture-declares ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Count -eq 0 -or ($res.Values -contains $false)) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
