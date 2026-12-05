# E2E Task 8 (fase 7): intervenir desde la PC por el socket de consultas (ctl bp / rule / net-rule / iv) sobre la fixture
# (escenario intervene). Todo en un turno del emulador: emu.ps1 up -> pasos -> emu.ps1 down.
#  Paso A: permiso APAGADO -> bp set / rule devuelven "err La intervencion esta apagada..."; iv undo-all SIEMPRE responde.
#  Paso B: iv allow on (con la app abierta -> relaunch:true), app-launch, escenario intervene:
#      rule return Calculo.doble 99 -> {"id":..} y logcat doble=99; rule list; bp set Principal.tick --timeout 3 + bp wait ->
#      parked en el hilo main; bp frame; a los 3 s iv log muestra la reanudacion por tiempo (IV_RESUMED); bp resume;
#      net-rule GET */config -> logcat iv-net modo=pc; iv status; iv undo-all -> doble=42 / iv-net modo=real.
# Uso: tools\e2e-iv-pc.ps1 [-Serial <serie>] [-NoBuild] [-KeepDevice] [-NoPrepare]
#   -NoPrepare: sin pm clear ni demo-tarea9 (obligatorio fuera de un emulador: en el Redmi SERIAL nunca pm clear).
param([string]$Serial = '', [switch]$NoBuild, [switch]$KeepDevice, [switch]$NoPrepare)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$fx = 'com.lordmacu.fixture.iv'
$owner = "e2e-iv-pc-$PID"
$res = [ordered]@{}
$leased = $false

function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }
function Ctl([string]$a) {
    $parts = @($a -split ' ')
    $o = ((& "$PSScriptRoot\ctl.ps1" @parts) -join "`n")
    Write-Host "ctl $a -> $o"
    return $o
}
function Pct([string]$t) { -join ([Text.Encoding]::UTF8.GetBytes($t) | ForEach-Object { if (($_ -ge 48 -and $_ -le 57) -or ($_ -ge 65 -and $_ -le 90) -or ($_ -ge 97 -and $_ -le 122) -or $_ -eq 46 -or $_ -eq 45 -or $_ -eq 95) { [string][char]$_ } else { '%{0:X2}' -f $_ } }) }
function Log { return ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") }
function WaitLog([string]$pattern, [int]$tries) {
    for ($i = 0; $i -lt $tries; $i++) { if ((Log) -match $pattern) { return $true }; Start-Sleep -Milliseconds 500 }
    return $false
}
function WaitA11y([int]$secs = 40) {
    for ($t = 0; $t -lt $secs; $t++) { if ((Ctl "ui $insp") -match '"nodes"') { return $true }; Start-Sleep -Seconds 1 }
    return $false
}
function Launch {
    Sh "am force-stop $pkg" | Out-Null
    & $adb -s $Serial logcat -c | Out-Null
    $out = Ctl "app-launch $pkg"
    $ok = ($out -match '"started":true') -and [bool](WaitLog 'result=' 120)
    Sh "am start -f 0x20000000 -n $pkg/.MainActivity --es scenario intervene --ei seconds 240" | Out-Null
    return ($ok -and (WaitLog 'iv doble=42' 60))
}
# Espera a que el Inspector tenga la sesion viva con el agente (bp list responde sin "err sin sesion").
function WaitSession { for ($i = 0; $i -lt 40; $i++) { if ((Ctl "iv $pkg status") -match '^\{') { return $true }; Start-Sleep -Seconds 1 }; return $false }

try {
    if (-not $NoBuild) {
        & "$root\gradlew.bat" -p $root :app:assembleDebug :fixture:assembleRelease --console=plain | Out-Null
        $res['Compilar'] = ($LASTEXITCODE -eq 0)
    }
    if (-not $Serial) {  # con -Serial usa ese dispositivo (antes lo ignoraba y siempre prestaba un emulador)
        $o = @(& "$PSScriptRoot\emu.ps1" up -Owner $owner)
        $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
        if (-not $Serial) { throw "emu.ps1 up no devolvio un serial: $($o -join ' ')" }
        $leased = $true
    }
    # pm clear borra los datos del Inspector: fuera de un emulador solo con -NoPrepare
    if ($Serial -notmatch '^emulator-\d+$' -and -not $NoPrepare) { throw "$Serial no es un emulador: usa -NoPrepare (sin pm clear ni demo-tarea9)" }
    $env:ANDROID_SERIAL = $Serial
    Write-Host "Dispositivo: $Serial"
    & $adb -s $Serial install -r "$root\fixture\build\outputs\apk\release\fixture-release.apk" | Out-Null
    if (-not $NoPrepare) {
        Sh "am force-stop $insp" | Out-Null
        Sh "pm clear $insp" | Out-Null
        & "$PSScriptRoot\demo-tarea9.ps1" -Pkg $pkg -Serial $Serial -NoBuild | Out-Host
        $res['Preparar el Inspector'] = ($LASTEXITCODE -eq 0)
    }
    $env:ANDROID_SERIAL = $Serial
    Sh "am start -W -n $insp/.MainActivity" | Out-Null
    $res['Servicio de accesibilidad atiende consultas'] = (WaitA11y 40)

    # ---- A: permiso apagado ----
    $r = Ctl "iv $pkg allow off"
    $res['A iv allow off -> {"allowed":false,...}'] = ($r -match '"allowed":false')
    $res['A app-launch + escenario intervene'] = Launch
    $res['A sesion viva'] = WaitSession
    $r = Ctl "bp $pkg set $fx.Principal.tick --sig $(Pct '(I)V') --timeout 3"
    $res['A bp set con el permiso apagado -> err La intervencion esta apagada'] = ($r -match '^err La intervenci.* apagada')
    $r = Ctl "rule $pkg return $fx.Calculo.doble 99 --sig $(Pct '(I)I')"
    $res['A rule con el permiso apagado -> err'] = ($r -match '^err La intervenci.* apagada')
    $r = Ctl "iv $pkg undo-all"
    $res['A iv undo-all siempre responde {"undone":true}'] = ($r -match '"undone":true')
    $res['A logcat sigue en doble=42'] = ((Log) -notmatch 'doble=99')

    # ---- B: permiso encendido ----
    $r = Ctl "iv $pkg allow on"
    $res['B iv allow on con la app abierta -> relaunch:true'] = ($r -match '"allowed":true' -and $r -match '"relaunch":true')
    $res['B relanzar con el permiso'] = Launch
    $res['B sesion viva'] = WaitSession
    $r = Ctl "iv $pkg status"
    $res['B iv status allowed:true, pendingRelaunch:false'] = ($r -match '"allowed":true' -and $r -match '"pendingRelaunch":false')

    $r = Ctl "rule $pkg return $fx.Calculo.doble 99"
    if ($r -match '^err No encontr') { $r = Ctl "rule $pkg return $fx.Calculo.doble 99 --sig $(Pct '(I)I')" }
    $res['B rule return doble 99 -> {"id":n}'] = ($r -match '^\{"id":\d+\}')
    $res['B logcat doble=99'] = (WaitLog 'doble=99' 20)
    $r = Ctl "rule $pkg list"
    $res['B rule list muestra la regla'] = ($r -match '"kind":"return"' -and $r -match '"value":99')

    & $adb -s $Serial logcat -c | Out-Null
    $r = Ctl "bp $pkg set $fx.Principal.tick --sig $(Pct '(I)V') --timeout 8"
    if ($r -match '^err (No encontr|.*sobrecargas)') { $r = Ctl "bp $pkg set $fx.Principal.tick --timeout 3" }
    $res['B bp set Principal.tick -> {"id":n}'] = ($r -match '^\{"id":(\d+)\}')
    $bpId = if ($r -match '^\{"id":(\d+)\}') { $Matches[1] } else { '0' }
    $r = Ctl "bp $pkg wait --timeout 20"
    $res['B bp wait -> parked en el hilo main'] = ($r -match '"thread":"main"')
    $parkId = if ($r -match '"parkId":(\d+)') { $Matches[1] } else { '0' }
    $r = Ctl "bp $pkg list"
    $res['B bp list con breakpoints y parked'] = ($r -match '"breakpoints":\[\{' -and $r -match '"parked":\[\{')
    $r = Ctl "bp $pkg frame $parkId 0"
    $res['B bp frame -> locals'] = ($r -match '"locals":\[')
    Start-Sleep -Seconds 9
    $r = Ctl "iv $pkg log"
    Write-Host $r
    $res["B iv log tras el tiempo: reanudado (tiempo agotado)"] = ($r -match "tiempo agotado")
    $r = Ctl "bp $pkg clear $bpId"
    $res['B bp clear'] = ($r -match '"cleared"')

    $r = Ctl "bp $pkg set $fx.Principal.tick --sig $(Pct '(I)V') --timeout 30"
    $r = Ctl "bp $pkg wait --timeout 20"
    $parkId = if ($r -match '"parkId":(\d+)') { $Matches[1] } else { '0' }
    $r = Ctl "bp $pkg resume $parkId"
    $res['B bp resume'] = ($r -match '"resumed"')
    $r = Ctl "bp $pkg resume all"
    $res['B bp resume all'] = ($r -match '"resumed":"all"')

    $r = Ctl "net-rule $pkg GET $(Pct '*/config') --status 200 --body $(Pct '{"modo":"pc"}')"
    $res['B net-rule -> {"id":n}'] = ($r -match '^\{"id":\d+\}')
    $res['B logcat iv-net modo=pc'] = (WaitLog 'iv-net modo=pc' 30)
    $r = Ctl "net-rule $pkg list"
    $res['B net-rule list'] = ($r -match '"netRules":\[\{')

    $r = Ctl "iv $pkg undo-all"
    $res['B iv undo-all -> {"undone":true}'] = ($r -match '"undone":true')
    & $adb -s $Serial logcat -c | Out-Null
    $res['B tras undo-all: doble=42'] = (WaitLog 'iv doble=42' 20)
    $res['B tras undo-all: iv-net modo=real'] = (WaitLog 'iv-net modo=real' 30)
    $r = Ctl "iv $pkg status"
    $res['B iv status vacio tras undo-all'] = ($r -match '"breakpoints":\[\]' -and $r -match '"rules":\[\]' -and $r -match '"netRules":\[\]')
    $r = Ctl "iv $pkg allow off"
    $res['B iv allow off'] = ($r -match '"allowed":false')
}
catch { Write-Host "ERROR: $_"; $res["EXCEPCION: $_"] = $false }
finally {
    try { Sh "am force-stop $pkg" | Out-Null } catch { }
    try { Sh "su 0 setprop wrap.$pkg ''" | Out-Null } catch { }
    if ($leased -and -not $KeepDevice) { try { & "$PSScriptRoot\emu.ps1" down -Owner $owner | Out-Host } catch { Write-Host "emu.ps1 down fallo: $_" } }
}
Write-Host "`n===== RESUMEN e2e intervenir desde la PC ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if (@($res.Values | Where-Object { -not $_ }).Count -gt 0) { exit 1 }
