# E2E Task 4 (backlog #8): capture con pila Java de punta a punta (ctl -> app Inspector -> agente JVMTI) con la fixture ofuscada.
#  (1) capture <fixture> com.lordmacu.fixture.estado.Repo.leerBytes (nombre real; el Inspector lo traduce por mapping), escenario estado-retorno.
#  (2) capture-get trae "stack" cuyo 1er marco (el llamador) contiene RetornoScenario, y "copies" no trae la copia stack.
#  (3) con --no-stack (tras relanzar) capture-get NO trae "stack".
# Uso: tools\e2e-capture-stack.ps1 [-Serial <serie>] [-Build] [-KeepDevice] [-NoPrepare]   (solo emulador)
#   sin -Serial presta el emulador con emu.ps1; nunca pm clear en el Redmi.
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice, [switch]$NoPrepare)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$insp = 'com.lordmacu.inspector'
$pkg = 'com.lordmacu.fixture'
$method = 'com.lordmacu.fixture.estado.Repo.leerBytes'
$owner = "e2e-capstack-$PID"
$res = [ordered]@{}
$leased = $false
$a11yPrev = $null
$script:lastSid = 0
$script:Serial = $Serial

function Sh([string]$cmd) { return ((& $adb -s $script:Serial shell $cmd) -join "`n") }
function Ctl([string[]]$parts) { return ((& "$PSScriptRoot\ctl.ps1" @parts) -join "`n") }
function Show([string]$label, [string]$out) { Write-Host ("ctl $label -> " + $out.Substring(0, [Math]::Min(1400, $out.Length))); return $out }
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
# La sesion tarda en quedar viva: se reintenta hasta que responde JSON (no 'err ...').
function CtlJsonWait([string[]]$parts, [int]$secs = 45) {
    for ($t = 0; $t -lt $secs; $t++) {
        $o = Ctl $parts
        if ($o -match '^\s*\{') { return $o }
        Start-Sleep -Seconds 1
    }
    return (Ctl $parts)
}
# Lanza la fixture (sesion nueva) y corre estado-retorno; devuelve true si el escenario termino.
function RunScenario([string[]]$capArgs) {
    Sh "am force-stop $pkg" | Out-Null
    $r = Show 'app-launch' (Ctl @('app-launch', $pkg))
    if ($r -notmatch '"started":true') { return $false }
    # started:true sale antes de que la sesion exista y el agente arme el gancho. `captures` puede devolver la ultima sesion
    # GUARDADA, asi que se sondea con `capture` (repite la config ya guardada; su sessionId es solo el de la sesion VIVA grabando)
    # hasta ver un id distinto del de la sesion previa; ese id se usa explicito en las aserciones.
    $new = $false
    for ($t = 0; $t -lt 90 -and -not $new; $t++) {
        $m = [regex]::Match((Ctl $capArgs), '"sessionId":(\d+)')
        if ($m.Success -and [long]$m.Groups[1].Value -ne $script:lastSid) { $script:lastSid = [long]$m.Groups[1].Value; $new = $true } else { Start-Sleep -Seconds 1 }
    }
    if (-not $new) { Write-Host 'no aparecio una sesion nueva'; return $false }
    Start-Sleep -Seconds 2
    & $adb -s $script:Serial logcat -c | Out-Null
    Sh "am start -f 0x10008000 -n $pkg/.MainActivity --es scenario estado-retorno --ei n 20" | Out-Null
    return (WaitLog 'estado retorno listo' 120)
}
# capture-get de la captura mas nueva de fase 'return' (o la primera): devuelve el JSON crudo.
function LatestGet() {
    $sid = "$($script:lastSid)"
    $items = @()
    for ($t = 0; $t -lt 20; $t++) {
        $jc = Json (Ctl @('captures', $pkg, '--session', $sid))
        $items = @($jc.captures)
        if ($items.Count -gt 0 -and $items[0]) { break }
        Start-Sleep -Seconds 1
    }
    if ($items.Count -eq 0 -or -not $items[0]) { return $null }
    $ret = @($items | Where-Object { $_.phase -eq 'return' })
    $id = if ($ret.Count -gt 0) { $ret[0].id } else { $items[0].id }
    return (Show "capture-get $id" (Ctl @('capture-get', $pkg, "$id", '--session', $sid)))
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

    # El mapping de R8 permite nombrar Repo.leerBytes y RetornoScenario con su nombre real (la fixture va ofuscada).
    & "$PSScriptRoot\push-mapping.ps1" -Pkg $pkg -Mapping "$root\fixture\build\outputs\mapping\release\mapping.txt" -Serial $Serial | Out-Host

    # (1) guardar la captura ANTES de lanzar (se arma al arrancar la sesion), lanzar y correr el escenario.
    Sh "am force-stop $pkg" | Out-Null
    $jset = Json (Show "capture $method" (Ctl @('capture', $pkg, $method)))
    $res['(1) capture guardado'] = ($null -ne $jset -and $jset.method -eq $method)
    $res['escenario estado-retorno'] = (RunScenario @('capture', $pkg, $method))

    # (2) capture-get con pila
    $graw = LatestGet
    $g = if ($graw) { Json $graw } else { $null }
    $stack = if ($null -ne $g) { @($g.stack) } else { @() }
    if ($stack.Count -gt 0) { Write-Host ("stack[0] = " + $stack[0]) }
    $res['(2) capture-get trae stack (>=1 marco)'] = ($stack.Count -ge 1 -and $stack[0])
    $res['(2b) 1er marco contiene RetornoScenario (el llamador)'] = ($stack.Count -ge 1 -and ("$($stack[0])" -match 'RetornoScenario'))
    $res['(2c) copies no trae la copia stack'] = ($null -ne $g -and -not (@($g.copies | Where-Object { $_.step -eq 'stack' })).Count)

    # (3) --no-stack: se guarda y se aplica al relanzar (la clave ya existia) -> capture-get sin stack
    $jn = Json (Show "capture $method --no-stack" (Ctl @('capture', $pkg, $method, '--no-stack')))
    $res['(3) capture --no-stack aceptado'] = ($null -ne $jn -and $jn.method -eq $method)
    $ok = RunScenario @('capture', $pkg, $method, '--no-stack')
    $res['escenario estado-retorno (tras relanzar)'] = $ok
    $graw2 = LatestGet
    $g2 = if ($graw2) { Json $graw2 } else { $null }
    $res['(3b) con --no-stack capture-get no trae stack (y si trae captura)'] = ($null -ne $g2 -and $null -eq $g2.stack -and @($g2.copies).Count -ge 1)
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

Write-Host "`n===== RESUMEN e2e capture-stack ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Count -eq 0 -or ($res.Values -contains $false)) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
