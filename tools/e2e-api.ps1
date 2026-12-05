# E2E Task 5b (fase 9): API para la PC por el socket de consultas (get, methods, call, trace, net, allow-call) con la fixture (escenario api).
#  (1) Con "Permitir llamar" apagado: call -> err "Llamar métodos está apagado..." y no se manda nada al agente.
#  (2) allow-call on -> {"relaunch":true}; se relanza con traza: get Config.MODO -> "fx-api"; call Calculadora.sumar [2,3] -> 5;
#      methods Calculadora; call Falla.lanzar -> exception IllegalStateException fx-call-boom; Contador.INSTANCIA + incrementar.
#  (3) trace live --limit 5 -> 5 eventos y next; net live -> GET .../hello 200; events live.
#  (4) allow-call off -> call rechazado otra vez.
# Uso: tools\e2e-api.ps1 [-Serial <serie>] [-NoBuild] [-KeepDevice]   (sin -Serial presta el emulador con emu.ps1 up -Owner e2e-api-<pid>)
param([string]$Serial = '', [switch]$NoBuild, [switch]$KeepDevice)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$insp = 'com.lordmacu.inspector'
$pkg = 'com.lordmacu.fixture'
$A = 'com.lordmacu.fixture.api'
$owner = "e2e-api-$PID"
$res = [ordered]@{}
$leased = $false
$a11yPrev = $null
$script:Serial = $Serial

function Sh([string]$cmd) { return ((& $adb -s $script:Serial shell $cmd) -join "`n") }
function Ctl([string[]]$parts) { return ((& "$PSScriptRoot\ctl.ps1" @parts) -join "`n") }
function Show([string]$label, [string]$out) { Write-Host ("ctl $label -> " + $out.Substring(0, [Math]::Min(700, $out.Length))); return $out }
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
function Launch([bool]$trace) {
    Sh "am force-stop $pkg" | Out-Null
    & $adb -s $script:Serial logcat -c | Out-Null
    $la = @('app-launch', $pkg); if ($trace) { $la += '--trace' }
    $out = Show 'app-launch' (Ctl $la)
    $ok = ($out -match '"started":true')
    Sh "am start -f 0x20000000 -n $pkg/.MainActivity --es scenario api" | Out-Null
    return ($ok -and (WaitLog 'api-ready' 120))
}

try {
    if (-not $Serial) {
        $leased = $true
        $o = @(& "$PSScriptRoot\emu.ps1" up -Owner $owner)
        $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
        if (-not $Serial) { throw 'emu.ps1 up no devolvió un serial' }
        $script:Serial = $Serial
    }
    $env:ANDROID_SERIAL = $Serial
    Write-Host "Dispositivo: $Serial"
    $a11yPrev = (Sh 'settings get secure enabled_accessibility_services').Trim()
    if (-not $NoBuild) {
        & "$root\gradlew.bat" -p $root :app:assembleDebug :fixture:assembleRelease --console=plain | Out-Null
        $res['Compilar'] = ($LASTEXITCODE -eq 0)
    }
    & $adb -s $Serial install -r "$root\fixture\build\outputs\apk\release\fixture-release.apk" | Out-Null
    $res['Instalar la fixture'] = ($LASTEXITCODE -eq 0)
    Sh "am force-stop $insp" | Out-Null
    Sh "pm clear $insp" | Out-Null
    & "$PSScriptRoot\demo-tarea9.ps1" -Pkg $pkg -Serial $Serial -NoBuild | Out-Host
    $res['Preparar el Inspector (permisos, daemon, accesibilidad)'] = ($LASTEXITCODE -eq 0)
    $env:ANDROID_SERIAL = $Serial
    Sh "am start -W -n $insp/.MainActivity" | Out-Null
    $res['Servicio de accesibilidad atiende consultas'] = (WaitA11y 40)
    & "$PSScriptRoot\push-mapping.ps1" -Pkg $pkg -Mapping "$root\fixture\build\outputs\mapping\release\mapping.txt" -Serial $Serial | Out-Host

    # (1) apagado
    [void](Show 'allow-call off' (Ctl @('allow-call', $pkg, 'off')))
    $res['(1) lanzar con la API apagada'] = (Launch $false)
    $r = Show 'call (apagado)' (Ctl @('call', $pkg, "$A.Calculadora.sumar", '[2,3]'))
    $res['(1) call apagado -> err Llamar métodos está apagado'] = ($r -match '^err Llamar métodos está apagado para esta app: act')

    # (2) encendido
    $r = Show 'allow-call on' (Ctl @('allow-call', $pkg, 'on'))
    $res['(2) allow-call on -> relaunch true'] = ($r -match '"relaunch":true')
    $res['(2) relanzar con traza y la API encendida'] = (Launch $true)
    Start-Sleep -Seconds 3
    $r = Show 'get Config.MODO' (Ctl @('get', $pkg, "$A.Config.MODO"))
    $res['(2) get Config.MODO -> "fx-api"'] = ($r -match '"value":"fx-api"')
    $r = Show 'call sumar [2,3]' (Ctl @('call', $pkg, "$A.Calculadora.sumar", '[2,3]'))
    $res['(2) call Calculadora.sumar [2,3] -> 5'] = ($r -match '"status":"ok"' -and $r -match '"value":5\b')
    $r = Show 'call sumar [2,3] --sig (JJ)J' (Ctl @('call', $pkg, "$A.Calculadora.sumar", '[2,3]', '--sig', '(JJ)J'))
    $res['(2) call sumar con --sig (JJ)J -> 5'] = ($r -match '"value":5\b')
    $r = Show 'methods Calculadora' (Ctl @('methods', $pkg, "$A.Calculadora"))
    $res['(2) methods Calculadora lista sumar'] = ($r -match '"real":"sumar"' -and $r -match '"static":true')
    $r = Show 'call Falla.lanzar []' (Ctl @('call', $pkg, "$A.Falla.lanzar", '[]'))
    $res['(2) call Falla.lanzar -> exception IllegalStateException fx-call-boom'] = ($r -match '"status":"exception"' -and $r -match 'IllegalStateException' -and $r -match 'fx-call-boom')
    $r = Show 'get Contador.INSTANCIA.valor' (Ctl @('get', $pkg, "$A.Contador.INSTANCIA.valor"))
    $res['(2) get Contador.INSTANCIA.valor -> 10'] = ($r -match '"value":10\b')
    $r = Show 'get Contador.INSTANCIA' (Ctl @('get', $pkg, "$A.Contador.INSTANCIA"))
    $h = [regex]::Match($r, '"handle":(\d+)')
    $res['(2) get Contador.INSTANCIA -> handle'] = $h.Success
    if ($h.Success) {
        $r = Show 'call incrementar --on #h' (Ctl @('call', $pkg, "$A.Contador.incrementar", '[]', '--on', "#$($h.Groups[1].Value)"))
        $res['(2) call Contador.incrementar --on #handle -> 11'] = ($r -match '"value":11\b')
        $r = Show 'get #h.valor' (Ctl @('get', $pkg, "#$($h.Groups[1].Value).valor"))
        $res['(2) get #handle.valor -> 11'] = ($r -match '"value":11\b')
    }
    if ($h.Success) {
        $r = Show 'call describir {"ref":"#h"}' (Ctl @('call', $pkg, "$A.Calculadora.describir", ('[{"ref":"#' + $h.Groups[1].Value + '"}]')))
        $res['(2) call describir con {"ref":"#h"} (objeto vivo) -> valor=11'] = ($r -match 'valor=11')
    }
    $r = Show 'call checksum {"bytes"}' (Ctl @('call', $pkg, "$A.Calculadora.checksum", '[{"bytes":"AQL/"}]'))
    $res['(2) call checksum con {"bytes":base64} -> n=3 sum=258'] = ($r -match '"status":"ok"' -and $r -match 'n=3 sum=258')
    $r = Show 'call checksum {"hex"}' (Ctl @('call', $pkg, "$A.Calculadora.checksum", '[{"hex":"0102ff"}]'))
    $res['(2) call checksum con {"hex":...} -> n=3 sum=258'] = ($r -match '"status":"ok"' -and $r -match 'n=3 sum=258')
    $r = Show 'call sumarInts/unir' (Ctl @('call', $pkg, "$A.Calculadora.sumarInts", '[{"ints":[1,2,3]}]'))
    $res['(2) call sumarInts con {"ints":[1,2,3]} -> 6'] = ($r -match '"value":6,')
    $r = Show 'call unir' (Ctl @('call', $pkg, "$A.Calculadora.unir", '[{"strings":["a","b"]}]'))
    $res['(2) call unir con {"strings":[...]} -> a|b'] = ($r -match 'a\|b')
    $r = Show 'call checksum con tipo equivocado' (Ctl @('call', $pkg, "$A.Calculadora.checksum", '[{"ints":[1]}]'))
    $res['(2) arreglo de otro tipo -> err en español'] = ($r -match '^err Los argumentos no encajan con ninguna sobrecarga \(hay: checksum')
    $r = Show 'call con 5 args (no encaja)' (Ctl @('call', $pkg, "$A.Calculadora.sumar", '[1,2,3,4,5]'))
    $res['(2) argumentos que no encajan -> err en español'] = ($r -match '^err Ninguna sobrecarga acepta 5')

    # (3) traza, red, eventos
    $r = Show 'trace live --limit 5' (Ctl @('trace', $pkg, 'live', '--limit', '5'))
    $j = try { $r | ConvertFrom-Json } catch { $null }
    $res['(3) trace live --limit 5 -> 5 eventos y next'] = ($null -ne $j -and @($j.events).Count -eq 5 -and $j.next -gt 0)
    Start-Sleep -Seconds 3
    $r = Show 'net live' (Ctl @('net', $pkg, 'live'))
    $res['(3) net live -> GET .../hello 200'] = ($r -match '"method":"GET"' -and $r -match '/hello' -and $r -match '"status":200')
    $nid = [regex]::Match($r, '"id":(\d+)')
    if ($nid.Success) {
        $r = Show 'net-get' (Ctl @('net-get', $pkg, 'live', $nid.Groups[1].Value))
        $res['(3) net-get -> cuerpo hola-http1'] = ($r -match 'hola-http1')
    }
    $r = Show 'events live --limit 3' (Ctl @('events', $pkg, 'live', '--limit', '3'))
    $res['(3) events live responde JSON con next'] = ($r -match '"events":\[' -and $r -match '"next":')

    # (4) apagar de nuevo
    [void](Show 'allow-call off' (Ctl @('allow-call', $pkg, 'off')))
    $r = Show 'call (apagado otra vez)' (Ctl @('call', $pkg, "$A.Calculadora.sumar", '[2,3]'))
    $res['(4) allow-call off -> call rechazado'] = ($r -match '^err Llamar métodos está apagado')
}
catch { Write-Host "ERROR: $_"; $res['Sin errores del script'] = $false }
finally {
    try { [void](Ctl @('allow-call', $pkg, 'off')) } catch { }
    try {
        if ($null -ne $a11yPrev) {
            if ($a11yPrev -and $a11yPrev -ne 'null') { Sh "settings put secure enabled_accessibility_services '$a11yPrev'" | Out-Null }
            else { Sh 'settings delete secure enabled_accessibility_services' | Out-Null }
        }
    } catch { }
    if ($leased -and -not $KeepDevice) { try { & "$PSScriptRoot\emu.ps1" down -Owner $owner | Out-Host } catch { Write-Host "emu.ps1 down falló: $_" } }
}

Write-Host "`n===== RESUMEN e2e API ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Count -eq 0 -or ($res.Values -contains $false)) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
