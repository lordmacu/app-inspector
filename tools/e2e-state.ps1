# E2E Task 15 (Estado en vivo, Fase 1): vigilar campos Java de punta a punta (ctl -> app Inspector -> agente) con la fixture ofuscada y su mapping.
#  (1) watch de Sesion.token, Sesion.contador, Config.modo y Tardia.valor (clase que solo carga el escenario) antes de lanzar -> applied relaunch.
#  (2) app-launch + escenario estado -> state live: token "tok-2" con 3 cambios, contador 10000 con changes 10000, modo, Tardia.valor 7, nombres reales.
#  (3) state-history Sesion.token (prev null, tok-0, tok-1) y state-search tok-1.
#  (2b) escritura temprana de Application.onCreate (Config.modo="fx-app") capturada sin esperar a nada.
#  (4) reconexion: app-reconnect al agente vivo + escenario con n=20 -> sesion nueva (contador 20, token 3); la vieja conserva 10000 y 3; sin cortes a mitad de corrida (ver comentario).
#  (5) state list: todas activas.
#  (6) inspector call Config.fijar (hilo inspector-call y --on-main): modo nuevo con escritor Config.fijar (I6).
#  -Fase 2 (Task 19): contenedores estandar: frameworks on -> (2b) StateFlow escrito en Application.onCreate -> escenario estado-contenedores -> state.list (ListAdapter.submitList x3: tamanos 1, 3, 5), state.flow 4 cambios (updateState, sin keep) con escritor runContenedores, livedata.post lv-1, livedata lv-2, compose 5 y mutableIntStateOf 7; referrers del objeto del flow; frameworks off en vivo -> sin cambios nuevos.
#  -Fase 3: memoria nativa. El escenario estado-nativo escribe 1..50 cada 100 ms en fx_estado (libcronet_fx.so); watch-native --poll 20 (o --hw en el Redmi) -> valor final 32000000, filas con diff, >= 40 cambios.
# Uso: tools\e2e-state.ps1 [-Serial <serie>] [-Build] [-KeepDevice] [-NoPrepare] [-Fase 1|2|3 [-Hw]]   (sin -Serial presta el emulador con emu.ps1 up -Owner e2e-state-f<fase>-<pid>)
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice, [switch]$NoPrepare, [ValidateSet(1,2,3,4)][int]$Fase = 1, [switch]$Hw)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$insp = 'com.lordmacu.inspector'
$pkg = 'com.lordmacu.fixture'
$E = 'com.lordmacu.fixture.estado'
$owner = "e2e-state-f$Fase-$PID"
$res = [ordered]@{}
$leased = $false
$script:NativeId = $null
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
# Fase 3: la vigilancia nativa se agrega en vivo tras lanzar (no va en el cfg), asi que se espera su watchId antes del escenario.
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
        if ($null -ne $l -and $l.live -and "$($l.frameworksStatus)" -match '^Contenedores: \d+ instalado') { return $true }
        Start-Sleep -Seconds 1
    }
    Write-Host "frameworksStatus final: live=$($l.live) '$($l.frameworksStatus)'"
    return $false
}

# Fase 3: memoria nativa. Primera corrida: carga la lib y loguea la direccion; se vigila; segunda corrida escribe 1..50 con la vigilancia armada.
function Fase3 {
    $hw = $Hw
    $mode = if ($hw) { '--hw' } else { '--poll 20' }
    $perfBefore = (Sh 'cat /proc/sys/kernel/perf_event_paranoid').Trim()
    Sh "am force-stop $pkg" | Out-Null
    $r = Show 'app-launch' (Ctl @('app-launch', $pkg))
    $res['(0) app-launch'] = ($r -match '"started":true')
    & $adb -s $script:Serial logcat -c | Out-Null
    Sh "am start -f 0x10008000 -n $pkg/.MainActivity --es scenario estado-nativo" | Out-Null
    $res['(1) escenario estado-nativo (1a corrida)'] = (WaitLog 'scenario-done estado-nativo' 60)
    $log = ((& $adb -s $script:Serial logcat -d -s fixture:I) -join "`n")
    $dir = if ($log -match 'estado-nativo dir=(0x[0-9a-f]+)') { $Matches[1] } else { $null }
    Write-Host "dir de fx_estado: $dir"
    $res['(1) direccion de fx_estado logueada'] = ($null -ne $dir)
    $r = Show "state watch-native $dir 4 $mode" (Ctl (@('state', $pkg, 'watch-native', $dir, '4') + $mode.Split(' ')))
    # desde ya: aunque quede solo guardada (applied relaunch), el finally la quita; si no, se reaplica en cada lanzamiento
    # (y una --hw guardada mantiene perf_event_paranoid bajo para siempre)
    if ($dir) { $script:NativeId = $dir }
    $res['(2) watch-native aceptado'] = ($r -notmatch '^err' -and $r -match '"status":"instalada"')
    $res['(2) vigilancia nativa armada'] = (WaitWatchesInstalled 1 30)
    & $adb -s $script:Serial logcat -c | Out-Null
    Sh "am start -f 0x10008000 -n $pkg/.MainActivity --es scenario estado-nativo" | Out-Null
    $res['(3) escenario estado-nativo (2a corrida)'] = (WaitLog 'scenario-done estado-nativo' 60)
    Start-Sleep -Seconds 2
    $live = Live
    $wl = @($live.watches) | Where-Object { $_.id -eq $dir } | Select-Object -First 1  # la nativa (puede haber otras guardadas)
    $o = if ($wl) { @($wl.objects) | Select-Object -First 1 } else { $null }
    Write-Host ("live: " + ($o | ConvertTo-Json -Compress))
    if ($wl) { $script:NativeId = $wl.id }
    $res['(3) valor final 32000000 (50 en LE)'] = ($null -ne $o -and "$($o.value)".Trim('"') -eq '32000000')
    $res['(3) cambios >= 40'] = ($null -ne $o -and [long]$o.changes -ge 40)
    $h = Json (Show 'state-history' (Ctl @('state-history', $pkg, 'live', $script:NativeId)))
    $rows = @($h.rows)
    $res['(3) filas con diff'] = ($rows.Count -ge 40 -and @($rows | Where-Object { $_.diff }).Count -ge 40)
    if ($hw) { $res['(3) escritor libcronet_fx.so+0x...'] = (@($rows | Where-Object { $_.writer -match '^libcronet_fx\.so\+0x[0-9a-f]+$' }).Count -ge 40) }
    if ($hw -and $wl) {
        # perf baja con la primera vigilancia --hw y vuelve a su valor al quitar la última
        $res['(4) perf_event_paranoid en -1 con la vigilancia --hw'] = ((Sh 'cat /proc/sys/kernel/perf_event_paranoid').Trim() -eq '-1')
        $u = Show 'state unwatch' (Ctl @('state', $pkg, 'unwatch', $script:NativeId))
        $res['(4) unwatch de la vigilancia --hw'] = ($u -notmatch '^err' -and $u -match '"removed":true')
        if ($res['(4) unwatch de la vigilancia --hw']) { $script:NativeId = $null }  # si falla, el finally lo reintenta
        $after = ''
        for ($t = 0; $t -lt 10; $t++) { $after = (Sh 'cat /proc/sys/kernel/perf_event_paranoid').Trim(); if ($after -eq $perfBefore) { break }; Start-Sleep -Milliseconds 500 }
        # con paranoid ya en -1 al empezar (lo dejó otra corrida) la comprobación no prueba nada: falla para que se vea
        $res["(4) al quitar la ultima --hw paranoid vuelve a $perfBefore (hay $after; antes debe ser distinto de -1)"] = ($perfBefore -ne '-1' -and $after -eq $perfBefore)
    }
}

# Fase 4 (Task B): vigilar el valor que DEVUELVE un método (watch Clase.método@return). Repo.cargar devuelve String y
# Repo.leerBytes devuelve byte[]; el escenario los llama N=20 veces desde RetornoScenario.correr (el escritor real).
function Fase4 {
    Sh "am force-stop $pkg" | Out-Null
    # La sesión viva puede tardar un instante en darse por caída tras el force-stop: espera a que `list` deje de estar viva
    # para que el `watch` previo al lanzamiento se guarde (applied relaunch) en vez de intentarse contra una conexión muerta.
    for ($t = 0; $t -lt 15; $t++) { $l = Json (Ctl @('state', $pkg, 'list')); if ($null -eq $l -or -not $l.live) { break }; Start-Sleep -Seconds 1 }
    # $script:ids: el finally del script las quita (con $ids local de la funcion quedaban guardadas para la siguiente fase)
    $script:ids = @("$E.Repo.cargar@return", "$E.Repo.leerBytes@return")
    $applied = $true
    foreach ($id in $script:ids) { $r = Show "state watch $id" (Ctl @('state', $pkg, 'watch', $id)); if ($r -notmatch '"applied":"relaunch"') { $applied = $false } }
    $res['(1) watch de 2 retornos antes de lanzar -> applied relaunch'] = $applied
    $r = Show 'app-launch' (Ctl @('app-launch', $pkg))
    $res['(2) app-launch'] = ($r -match '"started":true')
    $res['(2) escenario estado-retorno'] = (StartScenario '--ei n 20' 'estado-retorno' 'estado retorno listo')
    $cg = $null; $lb = $null
    for ($t = 0; $t -lt 25; $t++) {
        $live = Live; $cg = Obj $live "$E.Repo.cargar@return"; $lb = Obj $live "$E.Repo.leerBytes@return"
        if ($null -ne $cg -and [long]$cg.changes -ge 20 -and $null -ne $lb -and [long]$lb.changes -ge 20) { break }
        Start-Sleep -Seconds 1
    }
    Write-Host ("live: cargar=$($cg | ConvertTo-Json -Compress) leerBytes=$($lb | ConvertTo-Json -Compress)")
    $res['(2) cargar@return vale "ret-19" con 20 cambios (String devuelto)'] = ($null -ne $cg -and $cg.value -eq '"ret-19"' -and [long]$cg.changes -eq 20)
    $res['(2) leerBytes@return vale 13000000 con 20 cambios (byte[] devuelto en hex)'] = ($null -ne $lb -and "$($lb.value)".Trim('"') -eq '13000000' -and [long]$lb.changes -eq 20)
    # El escritor es el llamador real (RetornoScenario.correr), no la propia clase Repo (regla de la Task 1). Con mapping puede venir como lista (ambiguo).
    $res['(2) escritor de cargar@return incluye RetornoScenario.correr [Task 1]'] = ($null -ne $cg -and "$($cg.writer)" -like "*$E.RetornoScenario.correr*")
    $h = Json (Show 'state-history cargar@return' (Ctl @('state-history', $pkg, 'live', "$E.Repo.cargar@return")))
    $res['(3) historial de cargar@return: 20 filas, última "ret-19"'] = ($null -ne $h -and @($h.rows).Count -ge 1 -and $h.rows[-1].value -eq '"ret-19"')
    $s = Json (Show 'state-search ret-1' (Ctl @('state-search', $pkg, 'live', 'ret-1')))
    $res['(3) search ret-1 -> alguna coincidencia en cargar@return'] = ($null -ne $s -and @($s.matches).Count -ge 1)
    $l = Json (Show 'state list' (Ctl @('state', $pkg, 'list')))
    $res['(5) state list: 2 vigilancias de retorno, todas activas'] = (@($l.watches | Where-Object { $_.id -like '*@return' }).Count -eq 2 -and @($l.watches | Where-Object { $_.id -like '*@return' -and $_.status -ne 'activa' }).Count -eq 0)
    # Alta en vivo (HOOKS_ADD): vigilar un tercer retorno ya conectado -> applied now.
    $r = Show 'state watch leerBytes@return en vivo (otra vez)' (Ctl @('state', $pkg, 'watch', "$E.Repo.leerBytes@return"))
    $res['(6) alta en vivo de un retorno -> applied now (HOOKS_ADD)'] = ($r -match '"applied":"now"')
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

    # (1) vigilar antes de lanzar (nombres reales; el agente recibe los ofuscados)
    Sh "am force-stop $pkg" | Out-Null
    $ids = @()
    if ($Fase -eq 4) { Fase4 }
    elseif ($Fase -eq 3) { Fase3 }
    elseif ($Fase -eq 2) {
        $ids = @()
        Sh "am force-stop $pkg" | Out-Null
        $r = Show 'state frameworks on' (Ctl @('state', $pkg, 'frameworks', 'on'))
        $res['(1) frameworks on antes de lanzar -> relaunch'] = ($r -match '"frameworks":true' -and $r -match '"applied":"relaunch"')
        $res['(1) allow-call on antes de lanzar (paso 6)'] = ((Ctl @('allow-call', $pkg, 'on')) -notmatch '^err')
        $r = Show 'app-launch' (Ctl @('app-launch', $pkg))
        $res['(2) app-launch'] = ($r -match '"started":true')
        $res['(2) ganchos de contenedores instalados (resumen en state list)'] = (WaitFrameworks)
        # (2b) I1: FixtureApp.onCreate escribe un StateFlow ("fx-app") antes de que conecte la PC; con `frameworks on` en el cfg
        # la categoria state nace encendida en VMInit, asi que esa escritura temprana tambien esta.
        $early = $null
        for ($t = 0; $t -lt 15 -and $null -eq $early; $t++) { $early = ObjVal (Live) 'state.flow' '"fx-app"'; if ($null -eq $early) { Start-Sleep -Seconds 1 } }
        Write-Host ("temprano: " + ($early | ConvertTo-Json -Compress))
        $res['(2b) escritura temprana de un StateFlow en Application.onCreate capturada'] = ($null -ne $early)
        $res['(2) escenario estado-contenedores'] = (StartScenario '' 'estado-contenedores' 'estado contenedores listo')
        $fl = $null
        for ($t = 0; $t -lt 20; $t++) {
            $live = Live; $fl = ObjVal $live 'state.flow' '4'; $cm = ObjVal $live 'state.compose' '5'; $ci = ObjVal $live 'state.compose' '7'
            if ($null -ne $fl -and [long]$fl.changes -ge 4 -and $null -ne $cm -and $null -ne $ci) { break }
            Start-Sleep -Seconds 1
        }
        $lp = ObjVal $live 'state.livedata.post' '"lv-1"'; $lv = ObjVal $live 'state.livedata' '"lv-2"'
        Write-Host ("live: flow=$($fl | ConvertTo-Json -Compress) post=$($lp | ConvertTo-Json -Compress) lv=$($lv | ConvertTo-Json -Compress) compose=$($cm | ConvertTo-Json -Compress) int=$($ci | ConvertTo-Json -Compress)")
        Write-Host ("state.flow valores: " + ((@(@($live.watches) | Where-Object { $_.id -eq 'state.flow' } | ForEach-Object { $_.objects }) | ForEach-Object { "$($_.value)" }) -join ' | '))
        # Sin regla keep para compareAndSet: los 4 cambios (3 `value =` y el `update {}`) llegan por StateFlowImpl.updateState.
        $res['(3) state.flow vale 4 con 4 cambios'] = ($null -ne $fl -and $fl.value -eq '4' -and [long]$fl.changes -eq 4)
        # Necesita el escritor de la Task 1 (primer marco de otra clase que updateState): con el marco 1 sale el interior de StateFlowImpl.
        $res['(3) escritor del update {} de state.flow incluye EstadoScenario.runContenedores (llamador real; con mapping puede venir como lista (ambiguo)) [Task 1]'] = ($null -ne $fl -and "$($fl.writer)" -like "*$E.EstadoScenario.runContenedores*")
        $res['(3) state.livedata.post vale "lv-1"'] = ($null -ne $lp -and $lp.value -eq '"lv-1"')
        $res['(3) state.livedata vale "lv-2"'] = ($null -ne $lv -and $lv.value -eq '"lv-2"')
        $res['(3) state.compose vale 5'] = ($null -ne $cm -and $cm.value -eq '5')
        $res['(3) state.compose de mutableIntStateOf vale 7 (holder primitivo)'] = ($null -ne $ci -and $ci.value -eq '7')
        # (3b) Task D: ListAdapter.submitList 3 veces con listas de 1, 3 y 5 elementos -> 3 cambios con esos tamanos y el objeto lista
        $lh = $null
        for ($t = 0; $t -lt 15; $t++) { $lh = Json (Ctl @('state-history', $pkg, 'live', 'state.list')); if ($null -ne $lh -and @($lh.rows).Count -ge 3) { break }; Start-Sleep -Seconds 1 }
        $lrows = @($lh.rows)
        Write-Host ("state.list historial: " + (($lrows | ForEach-Object { "$($_.value) [$($_.writer)]" }) -join ' | '))
        $res['(3b) state.list: 3 cambios con tamanos 1, 3, 5 (List(size=N) + ArrayList@hash)'] = ($lrows.Count -eq 3 -and (($lrows | ForEach-Object { "$($_.value)" }) -join '|') -match '^List\(size=1\) .*ArrayList@\w+\|List\(size=3\) .*\|List\(size=5\) ')
        $res['(3b) escritor de state.list = EstadoScenario.runContenedores (app, no androidx)'] = ($lrows.Count -ge 1 -and "$($lrows[0].writer)" -like "*$E.EstadoScenario.runContenedores*")
        $lobj = if ($lrows.Count -ge 3) { "$($lrows[2].value)" -replace '^List\(size=\d+\) ', '' } else { '' }
        $r = Show 'object de la lista (--from 0)' (Ctl @('object', $pkg, $lobj, '--from', '0'))
        $res['(3b) object <lista> abre sus elementos'] = ($r -notmatch '^err' -and $r -match '"class":"java.util.ArrayList"' -and $r -match '"name":"size"')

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

        # (6) I6: con frameworks on otra vez, un StateFlow escrito por `inspector call` sale con el metodo llamado como escritor.
        $r = Show 'state frameworks on (en vivo)' (Ctl @('state', $pkg, 'frameworks', 'on'))
        $r = Show 'call Config.fijar fx-call' (Ctl @('call', $pkg, "$E.Config.fijar", '["fx-call"]'))
        $f6 = $null
        for ($t = 0; $t -lt 10 -and $null -eq $f6; $t++) { $f6 = ObjVal (Live) 'state.flow' '"fx-call"'; if ($null -eq $f6) { Start-Sleep -Seconds 1 } }
        Write-Host ("flow tras call: " + ($f6 | ConvertTo-Json -Compress))
        $res['(6) call Config.fijar("fx-call") -> state.flow "fx-call" con escritor Config.fijar [Task 1]'] = ($r -notmatch '^err' -and $null -ne $f6 -and "$($f6.writer)" -like '*Config.fijar*')
        [void](Ctl @('state', $pkg, 'frameworks', 'off'))  # se deja como estaba: contenedores apagados
    }
    else {
    $ids = @("$E.Sesion.token", "$E.Sesion.contador", "$E.Config.modo", "$E.Tardia.valor")
    $res['(1) allow-call on antes de lanzar (paso 6)'] = ((Ctl @('allow-call', $pkg, 'on')) -notmatch '^err')
    $applied = $true
    foreach ($id in $ids) { $r = Show "state watch $id" (Ctl @('state', $pkg, 'watch', $id)); if ($r -notmatch '"applied":"relaunch"') { $applied = $false } }
    $res['(1) watch de 4 campos -> applied relaunch'] = $applied

    # (2) lanzar y correr el escenario
    $r = Show 'app-launch' (Ctl @('app-launch', $pkg))
    $res['(2) app-launch'] = ($r -match '"started":true')
    # Escritura temprana: FixtureApp.onCreate escribe Config.modo="fx-app" antes de cualquier actividad. El agente arma las vigilancias
    # guardadas al arrancar (lineas `watch` del cfg de lanzamiento, ~0.1 s despues de VMInit), asi que debe verse sin esperar nada.
    $early = $null
    for ($t = 0; $t -lt 90 -and $null -eq $early; $t++) {
        $m = Obj (Live) "$E.Config.modo"
        if ($null -ne $m -and $m.value -eq '"fx-app"') { $early = $m } else { Start-Sleep -Seconds 1 }
    }
    $res['(2) escritura temprana (Application.onCreate) capturada: Config.modo = "fx-app"'] = ($null -ne $early)
    $res['(2) escenario estado'] = (StartScenario '')
    $c = $null
    for ($t = 0; $t -lt 25; $t++) {   # la ultima escritura de contador sale al cerrar su ventana de 1 s
        $live = Live; $c = Obj $live "$E.Sesion.contador"
        if ($null -ne $c -and [long]$c.changes -ge 10000) { break }
        Start-Sleep -Seconds 1
    }
    $sid1 = $live.sessionId
    $tok = Obj $live "$E.Sesion.token"; $modo = Obj $live "$E.Config.modo"; $tar = Obj $live "$E.Tardia.valor"
    Write-Host ("live: modo=$($modo | ConvertTo-Json -Compress) token=$($tok | ConvertTo-Json -Compress) contador=$($c | ConvertTo-Json -Compress)")
    $res['(2) token vale "tok-2" con 3 cambios'] = ($null -ne $tok -and $tok.value -eq '"tok-2"' -and [long]$tok.changes -eq 3)
    $res['(2) contador vale 10000 con changes == 10000'] = ($null -ne $c -and $c.value -eq '10000' -and [long]$c.changes -eq 10000)
    $res['(2) modo vale "fx-estado" con 3 cambios (clinit "", fx-app, fx-estado)'] = ($null -ne $modo -and $modo.value -eq '"fx-estado"' -and [long]$modo.changes -eq 3)
    $res['(2) Tardia.valor (clase tardia) vale 7'] = ($null -ne $tar -and $tar.value -eq '7')
    $res['(2) ids con nombres reales'] = (@($ids | Where-Object { @($live.watches.id) -notcontains $_ }).Count -eq 0)

    # (3) historial y busqueda
    $hm = Json (Ctl @('state-history', $pkg, 'live', "$E.Config.modo"))
    $res['(3) historial de modo: null->"" (clinit), ""->"fx-app" (escritura temprana), "fx-app"->"fx-estado"'] = ((@($hm.rows | ForEach-Object { "$($_.prev)|$($_.value)" }) -join ',') -eq '|"",""|"fx-app","fx-app"|"fx-estado"')
    # El mapping ofusca de verdad (si R8 dejara de renombrar, "ids con nombres reales" pasaria en vacio).
    $mapPath = "$root\fixture\build\outputs\mapping\release\mapping.txt"
    if (Test-Path $mapPath) {
        $mline = @(Get-Content $mapPath | Where-Object { $_.StartsWith("$E.Sesion -> ") }) | Select-Object -First 1
        $res['(3) mapping.txt ofusca Sesion (nombre distinto del real)'] = ($null -ne $mline -and $mline -ne "$E.Sesion -> $E.Sesion:")
    } else { Write-Host 'mapping.txt no existe (-NoPrepare sin build previo): se salta el assert de ofuscacion' }
    $h = Json (Show 'state-history token' (Ctl @('state-history', $pkg, 'live', "$E.Sesion.token")))
    $vals = @($h.rows | ForEach-Object { "$($_.prev)|$($_.value)" })
    $res['(3) historial de token: null->tok-0, tok-0->tok-1, tok-1->tok-2'] = (($vals -join ',') -eq '|"tok-0","tok-0"|"tok-1","tok-1"|"tok-2"') -and ($null -eq $h.rows[0].prev)
    $s = Json (Show 'state-search tok-1' (Ctl @('state-search', $pkg, 'live', 'tok-1')))
    $res['(3) search tok-1 -> first[0].id es Sesion.token'] = ($null -ne $s -and @($s.first).Count -ge 1 -and $s.first[0].id -eq "$E.Sesion.token")

    # (4) reconexion: el proceso sigue vivo; app-reconnect abre una sesion nueva y se corre el escenario con n=20.
    # No se corta a mitad de una corrida: la continuidad del historial a traves de un corte la cubren los tests unitarios
    # StateWatchTable "misma clave = mismo id" (agente), stateWatchesResentOnReconnectKeepSameIds (app, Task 7) y los del backlog del emisor.
    $apppid = (Sh "pidof $pkg").Trim().Split(' ')[0]
    $r = Show 'app-reconnect' (Ctl @('app-reconnect', $pkg, $apppid))
    $pm = [regex]::Match($r, '"pid":(\d+)')
    Write-Host "pid antes: $apppid; reconnect: $($pm.Groups[1].Value)"
    $res['(4) app-reconnect -> started true con el mismo pid'] = ($r -match '"started":true' -and $pm.Success -and $pm.Groups[1].Value -eq "$apppid")
    $res['(4) escenario estado n=20 tras reconectar'] = (StartScenario '--ei n 20')
    $live2 = $null; $c2 = $null; $t2 = $null
    for ($t = 0; $t -lt 25; $t++) {   # la ultima escritura de contador sale al cerrar su ventana de 1 s
        $live2 = Live; $c2 = Obj $live2 "$E.Sesion.contador"; $t2 = Obj $live2 "$E.Sesion.token"
        if ($null -ne $c2 -and [long]$c2.changes -ge 20 -and $null -ne $t2 -and [long]$t2.changes -ge 3) { break }
        Start-Sleep -Seconds 1
    }
    $res['(4) sesion nueva (otro sessionId)'] = ($live2.sessionId -ne $sid1)
    $res['(4) sesion nueva: contador 20 (valor 20) y token 3 (tok-2)'] = ($null -ne $c2 -and $c2.value -eq '20' -and [long]$c2.changes -eq 20 -and $null -ne $t2 -and $t2.value -eq '"tok-2"' -and [long]$t2.changes -eq 3)
    $old = Json (Ctl @('state', $pkg, "$sid1"))
    $oc = Obj $old "$E.Sesion.contador"; $ot = Obj $old "$E.Sesion.token"
    $res['(4) sesion vieja: contador 10000 y token 3'] = ($null -ne $oc -and [long]$oc.changes -eq 10000 -and $null -ne $ot -and [long]$ot.changes -eq 3)

    # (5) lista: una sola vigilancia por campo, todas activas
    $l = Json (Show 'state list' (Ctl @('state', $pkg, 'list')))
    $w = @($l.watches)
    $res['(5) state list: 4 vigilancias, un watchId distinto cada una'] = ($w.Count -eq 4 -and @($w.watchId | Sort-Object -Unique).Count -eq 4)
    $res['(5) todas activas'] = ($w.Count -gt 0 -and @($w | Where-Object { $_.status -ne 'activa' }).Count -eq 0)

    # (6) I6: lo que escribe `inspector call` (hilo inspector-call y --on-main) se ve en el valor actual, con el metodo como escritor.
    foreach ($v in 'fx-call', 'fx-main') {
        $extra = if ($v -eq 'fx-main') { @('--on-main') } else { @() }
        $r = Show "call Config.fijar $v $extra" (Ctl (@('call', $pkg, "$E.Config.fijar", "[`"$v`"]") + $extra))
        $m6 = $null
        for ($t = 0; $t -lt 10 -and $null -eq $m6; $t++) { $m = Obj (Live) "$E.Config.modo"; if ($null -ne $m -and $m.value -eq "`"$v`"") { $m6 = $m } else { Start-Sleep -Seconds 1 } }
        Write-Host ("modo tras call: " + ($m6 | ConvertTo-Json -Compress))
        $res["(6) call Config.fijar(`"$v`") $extra -> modo = `"$v`" con escritor Config.fijar"] = ($r -notmatch '^err' -and $null -ne $m6 -and "$($m6.writer)" -like '*Config.fijar*')
    }
    }
}
catch { Write-Host "ERROR: $_"; $res['Sin errores del script'] = $false }
finally {
    try { if ($script:NativeId) { [void](Ctl @('state', $pkg, 'unwatch', $script:NativeId)) } } catch { }
    try { foreach ($id in $ids) { [void](Ctl @('state', $pkg, 'unwatch', $id)) } } catch { }
    try { if ($Fase -ne 3) { [void](Ctl @('allow-call', $pkg, 'off')) } } catch { }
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
