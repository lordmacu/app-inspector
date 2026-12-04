# E2E Task 15 (Estado en vivo, Fase 1): vigilar campos Java de punta a punta (ctl -> app Inspector -> agente) con la fixture ofuscada y su mapping.
#  (1) watch de Sesion.token, Sesion.contador, Config.modo y Tardia.valor (clase que solo carga el escenario) antes de lanzar -> applied relaunch.
#  (2) app-launch + escenario estado -> state live: token "tok-2" con 3 cambios, contador 10000 con changes 10000, modo, Tardia.valor 7, nombres reales.
#  (3) state-history Sesion.token (prev null, tok-0, tok-1) y state-search tok-1.
#  (4) corte y reconexion: app-reconnect al agente vivo + escenario con n=20 -> sesion nueva sin duplicar vigilancias; la vieja conserva su historia.
#  (5) state list: todas activas.
#  -Fase 2 (Task 19): contenedores estandar: frameworks on -> escenario estado-contenedores -> state.flow 4 cambios con escritor runContenedores, livedata.post lv-1, livedata lv-2, compose 5; referrers del objeto del flow; frameworks off en vivo -> sin cambios nuevos.
# Uso: tools\e2e-state.ps1 [-Serial <serie>] [-Build] [-KeepDevice] [-NoPrepare] [-Fase 1|2]   (sin -Serial presta el emulador con emu.ps1 up -Owner t15)
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice, [switch]$NoPrepare, [int]$Fase = 1)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$insp = 'com.lordmacu.inspector'
$pkg = 'com.lordmacu.fixture'
$E = 'com.lordmacu.fixture.estado'
$owner = if ($Fase -eq 2) { 't19' } else { 't15' }
$res = [ordered]@{}
$leased = $false
$a11yPrev = $null
$script:Serial = $Serial

function Sh([string]$cmd) { return ((& $adb -s $script:Serial shell $cmd) -join "`n") }
function Ctl([string[]]$parts) { return ((& "$PSScriptRoot\ctl.ps1" @parts) -join "`n") }
function Show([string]$label, [string]$out) { Write-Host ("ctl $label -> " + $out.Substring(0, [Math]::Min(600, $out.Length))); return $out }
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
# Objeto vigilado de un id en la respuesta de `state live` (el de mas cambios: Sesion.token tiene un objeto por Sesion).
function Obj($j, [string]$id) {
    $w = @($j.watches) | Where-Object { $_.id -eq $id } | Select-Object -First 1
    if ($null -eq $w) { return $null }
    return @($w.objects) | Sort-Object { [long]$_.lastTs } -Descending | Select-Object -First 1
}
# Fase 2: el objeto de un nombre cuyo valor es $v (Compose/lifecycle de la app tambien escriben StateFlow: se elige por valor).
function ObjVal($j, [string]$id, [string]$v) {
    $w = @($j.watches) | Where-Object { $_.id -eq $id } | Select-Object -First 1
    if ($null -eq $w) { return $null }
    return @($w.objects) | Where-Object { $_.value -eq $v } | Select-Object -First 1
}
# Fase 2: suma de cambios de TODOS los objetos de un nombre (un flow nuevo tras `off` tambien contaria).
function SumChanges($j, [string]$id) {
    $w = @($j.watches) | Where-Object { $_.id -eq $id } | Select-Object -First 1
    if ($null -eq $w) { return 0 }
    return [long](@($w.objects) | ForEach-Object { [long]$_.changes } | Measure-Object -Sum).Sum
}
function Live { return (Json (Ctl @('state', $pkg, 'live'))) }
# El agente instala las vigilancias ~1 s despues de lanzar (en un telefono real el escenario dura menos): se espera a que todas tengan watchId.
function WaitWatchesInstalled([int]$n, [int]$secs = 60) {
    for ($t = 0; $t -lt $secs; $t++) {
        $l = Json (Ctl @('state', $pkg, 'list'))
        if ($null -ne $l -and $l.live -and @($l.watches | Where-Object { $null -ne $_.watchId }).Count -ge $n) { return $true }
        Start-Sleep -Seconds 1
    }
    return $false
}
function StartScenario([string]$extra, [string]$sc = 'estado', [string]$done = 'estado listo') {
    & $adb -s $script:Serial logcat -c | Out-Null
    Sh "am start -f 0x10008000 -n $pkg/.MainActivity --es scenario $sc $extra" | Out-Null
    return (WaitLog $done 120)
}
# Fase 2: el agente responde al 0xA1 y al HOOKS_ADD; `state list` da el resumen (frameworksStatus) cuando responde. Las clases aun no cargadas quedan pendientes y arman al cargar.
function WaitFrameworks([int]$secs = 60) {
    for ($t = 0; $t -lt $secs; $t++) {
        $l = Json (Ctl @('state', $pkg, 'list'))
        if ($null -ne $l -and $l.live -and "$($l.frameworksStatus)" -match '^Contenedores:' -and "$($l.frameworksStatus)" -notmatch 'apagados') { return $true }
        Start-Sleep -Seconds 1
    }
    return $false
}

try {
    if (-not $Serial) {
        $leased = $true
        $o = @(& "$PSScriptRoot\emu.ps1" up -Owner $owner)
        $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
        if (-not $Serial) { throw 'emu.ps1 up no devolvio un serial' }
        $script:Serial = $Serial
    }
    $env:ANDROID_SERIAL = $Serial
    Write-Host "Dispositivo: $Serial"
    $a11yPrev = (Sh 'settings get secure enabled_accessibility_services').Trim()
    if ($Build) {
        & "$root\gradlew.bat" -p $root :app:assembleDebug :fixture:assembleRelease --console=plain | Out-Null
        $res['Compilar'] = ($LASTEXITCODE -eq 0)
    }
    & $adb -s $Serial install -r "$root\fixture\build\outputs\apk\release\fixture-release.apk" | Out-Null
    $res['Instalar la fixture'] = ($LASTEXITCODE -eq 0)
    if (-not $NoPrepare) {   # -NoPrepare: el Inspector ya esta instalado y con la app habilitada (la UI del Redmi falla al buscar la app)
        Sh "am force-stop $insp" | Out-Null
        Sh "pm clear $insp" | Out-Null
        & "$PSScriptRoot\demo-tarea9.ps1" -Pkg $pkg -Serial $Serial -NoBuild | Out-Host
        $res['Preparar el Inspector (permisos, daemon, accesibilidad)'] = ($LASTEXITCODE -eq 0)
    }
    $env:ANDROID_SERIAL = $Serial
    Sh "am start -W -n $insp/.MainActivity" | Out-Null
    $res['Servicio de accesibilidad atiende consultas'] = (WaitA11y 40)
    & "$PSScriptRoot\push-mapping.ps1" -Pkg $pkg -Mapping "$root\fixture\build\outputs\mapping\release\mapping.txt" -Serial $Serial | Out-Host

    if ($Fase -eq 2) {
        $ids = @()
        Sh "am force-stop $pkg" | Out-Null
        $r = Show 'state frameworks on' (Ctl @('state', $pkg, 'frameworks', 'on'))
        $res['(1) frameworks on antes de lanzar -> relaunch'] = ($r -match '"frameworks":true' -and $r -match '"applied":"relaunch"')
        $r = Show 'app-launch' (Ctl @('app-launch', $pkg))
        $res['(2) app-launch'] = ($r -match '"started":true')
        $res['(2) ganchos de contenedores instalados (resumen en state list)'] = (WaitFrameworks)
        $res['(2) escenario estado-contenedores'] = (StartScenario '' 'estado-contenedores' 'estado contenedores listo')
        $fl = $null
        for ($t = 0; $t -lt 20; $t++) {
            $live = Live; $fl = ObjVal $live 'state.flow' '4'; $cm = ObjVal $live 'state.compose' '5'
            if ($null -ne $fl -and [long]$fl.changes -ge 4 -and $null -ne $cm) { break }
            Start-Sleep -Seconds 1
        }
        $lp = ObjVal $live 'state.livedata.post' '"lv-1"'; $lv = ObjVal $live 'state.livedata' '"lv-2"'
        Write-Host ("live: flow=$($fl | ConvertTo-Json -Compress) post=$($lp | ConvertTo-Json -Compress) lv=$($lv | ConvertTo-Json -Compress) compose=$($cm | ConvertTo-Json -Compress)")
        $res['(3) state.flow vale 4 con 4 cambios'] = ($null -ne $fl -and $fl.value -eq '4' -and [long]$fl.changes -eq 4)
        $res['(3) escritor de state.flow incluye EstadoScenario.runContenedores (llamador real; con mapping puede venir como lista (ambiguo))'] = ($null -ne $fl -and "$($fl.writer)" -like "*$E.EstadoScenario.runContenedores*")
        $res['(3) state.livedata.post vale "lv-1"'] = ($null -ne $lp -and $lp.value -eq '"lv-1"')
        $res['(3) state.livedata vale "lv-2"'] = ($null -ne $lv -and $lv.value -eq '"lv-2"')
        $res['(3) state.compose vale 5'] = ($null -ne $cm -and $cm.value -eq '5')

        # (4) quien lo tiene: referrers del objeto del flow (memoria)
        $r = Show 'referrers del state.flow' (Ctl @('referrers', $pkg, "$($fl.obj)"))
        $res['(4) owner de state.flow devuelve referentes'] = ($r -notmatch '^err' -and $null -ne (Json $r) -and @((Json $r).refs).Count -ge 1)

        # (5) apagar en vivo y repetir el escenario: sin cambios nuevos
        $sum0 = SumChanges (Live) 'state.flow'
        $r = Show 'state frameworks off' (Ctl @('state', $pkg, 'frameworks', 'off'))
        $res['(5) frameworks off en vivo -> applied now'] = ($r -match '"frameworks":false' -and $r -match '"applied":"now"')
        $res['(5) escenario otra vez'] = (StartScenario '' 'estado-contenedores' 'estado contenedores listo')
        Start-Sleep -Seconds 2
        $live3 = Live; $sum1 = SumChanges $live3 'state.flow'
        Write-Host "state.flow cambios totales: antes=$sum0 despues=$sum1"
        $res['(5) cambios totales de state.flow (todos los objetos) no crecen tras off'] = ($sum0 -ge 4 -and $sum1 -eq $sum0)
    }
    else {
        # (1) vigilar antes de lanzar (nombres reales; el agente recibe los ofuscados)
        Sh "am force-stop $pkg" | Out-Null
        $ids = @("$E.Sesion.token", "$E.Sesion.contador", "$E.Config.modo", "$E.Tardia.valor")
        $applied = $true
        foreach ($id in $ids) { $r = Show "state watch $id" (Ctl @('state', $pkg, 'watch', $id)); if ($r -notmatch '"applied":"relaunch"') { $applied = $false } }
        $res['(1) watch de 4 campos -> applied relaunch'] = $applied

        # (2) lanzar y correr el escenario
        $r = Show 'app-launch' (Ctl @('app-launch', $pkg))
        $res['(2) app-launch'] = ($r -match '"started":true')
        $res['(2) vigilancias instaladas en el agente'] = (WaitWatchesInstalled 4)
        $res['(2) escenario estado'] = (StartScenario '')
        $c = $null
        for ($t = 0; $t -lt 25; $t++) {   # la ultima escritura de contador sale al cerrar su ventana de 1 s
            $live = Live; $c = Obj $live "$E.Sesion.contador"
            if ($null -ne $c -and [long]$c.changes -ge 10000) { break }
            Start-Sleep -Seconds 1
        }
        $sid1 = $live.sessionId
        $tok = Obj $live "$E.Sesion.token"; $modo = Obj $live "$E.Config.modo"; $tar = Obj $live "$E.Tardia.valor"
        Write-Host ("live: token=$($tok | ConvertTo-Json -Compress) contador=$($c | ConvertTo-Json -Compress)")
        $res['(2) token vale "tok-2" con 3 cambios'] = ($null -ne $tok -and $tok.value -eq '"tok-2"' -and [long]$tok.changes -eq 3)
        $res['(2) contador vale 10000 con changes == 10000'] = ($null -ne $c -and $c.value -eq '10000' -and [long]$c.changes -eq 10000)
        $res['(2) modo vale "fx-estado"'] = ($null -ne $modo -and $modo.value -eq '"fx-estado"')
        $res['(2) Tardia.valor (clase tardia) vale 7'] = ($null -ne $tar -and $tar.value -eq '7')
        $res['(2) ids con nombres reales'] = (@($ids | Where-Object { @($live.watches.id) -notcontains $_ }).Count -eq 0)

        # (3) historial y busqueda
        $h = Json (Show 'state-history token' (Ctl @('state-history', $pkg, 'live', "$E.Sesion.token")))
        $vals = @($h.rows | ForEach-Object { "$($_.prev)|$($_.value)" })
        $res['(3) historial de token: null->tok-0, tok-0->tok-1, tok-1->tok-2'] = (($vals -join ',') -eq '|"tok-0","tok-0"|"tok-1","tok-1"|"tok-2"') -and ($null -eq $h.rows[0].prev)
        $s = Json (Show 'state-search tok-1' (Ctl @('state-search', $pkg, 'live', 'tok-1')))
        $res['(3) search tok-1 -> first[0].id es Sesion.token'] = ($null -ne $s -and @($s.first).Count -ge 1 -and $s.first[0].id -eq "$E.Sesion.token")

        # (4) corte y reconexion: el proceso sigue vivo; se reconecta (sesion nueva) y se corre el escenario con n=20
        $apppid = (Sh "pidof $pkg").Trim().Split(' ')[0]
        $r = Show 'app-reconnect' (Ctl @('app-reconnect', $pkg, $apppid))
        $res['(4) app-reconnect'] = ($r -notmatch '^err')
        $res['(4) escenario estado n=20 tras reconectar'] = (StartScenario '--ei n 20')
        Start-Sleep -Seconds 2
        $live2 = Live
        $c2 = Obj $live2 "$E.Sesion.contador"; $t2 = Obj $live2 "$E.Sesion.token"
        $res['(4) sesion nueva'] = ($live2.sessionId -ne $sid1)
        $res['(4) sesion nueva: contador 20 cambios y token 3'] = ($null -ne $c2 -and [long]$c2.changes -eq 20 -and $null -ne $t2 -and [long]$t2.changes -eq 3)
        $old = Json (Ctl @('state', $pkg, "$sid1"))
        $oc = Obj $old "$E.Sesion.contador"
        $res['(4) la sesion vieja conserva sus 10000 cambios'] = ($null -ne $oc -and [long]$oc.changes -eq 10000)

        # (5) lista: una sola vigilancia por campo, todas activas
        $l = Json (Show 'state list' (Ctl @('state', $pkg, 'list')))
        $w = @($l.watches)
        $res['(5) state list: 4 vigilancias, un watchId distinto cada una'] = ($w.Count -eq 4 -and @($w.watchId | Sort-Object -Unique).Count -eq 4)
        $res['(5) todas activas'] = ($w.Count -gt 0 -and @($w | Where-Object { $_.status -ne 'activa' }).Count -eq 0)
    }
}
catch { Write-Host "ERROR: $_"; $res['Sin errores del script'] = $false }
finally {
    try { foreach ($id in $ids) { [void](Ctl @('state', $pkg, 'unwatch', $id)) } } catch { }
    try {
        if ($null -ne $a11yPrev) {
            if ($a11yPrev -and $a11yPrev -ne 'null') { Sh "settings put secure enabled_accessibility_services '$a11yPrev'" | Out-Null }
            else { Sh 'settings delete secure enabled_accessibility_services' | Out-Null }
        }
    } catch { }
    if ($leased -and -not $KeepDevice) { try { & "$PSScriptRoot\emu.ps1" down -Owner $owner | Out-Host } catch { Write-Host "emu.ps1 down fallo: $_" } }
}

Write-Host "`n===== RESUMEN e2e estado ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Count -eq 0 -or ($res.Values -contains $false)) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
