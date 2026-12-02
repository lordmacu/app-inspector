# Demo de la fase 3 (pantallas, interfaz y mapping): lanza una app con el Inspector y muestra en texto la linea de tiempo
# de pantallas (`ctl screen`), el arbol de interfaz (`ctl ui`), un toque real y los ganchos dinamicos. Resume OK/FAIL/AVISO.
#
# Uso: tools\demo-fase3.ps1 -Pkg <paquete> [-Serial <serie>] [-Mapping <mapping.txt>] [-KeepDevice] [-Build]
#   -Pkg       com.lordmacu.fixture (por defecto): escenario `screens` y valores conocidos (con y sin mapping, toque real,
#              ganchos dinamicos). Cualquier otro paquete (p. ej. com.arkiv.player.light): solo muestra lo que se ve.
#   -Serial    dispositivo ya encendido. Sin -Serial se pide el emulador kino_phone (con ventana) con `emu.ps1 up`
#              y al final se suelta el prestamo (`emu.ps1 down`) salvo que se pase -KeepDevice.
#   -Mapping   mapping.txt de R8 (por defecto, el de la fixture; en otras apps solo se sube si se pasa).
#   -Build     compila antes :app:assembleDebug y :fixture:assembleRelease en una sola invocacion de Gradle.
param(
    [string]$Pkg = 'com.lordmacu.fixture',
    [string]$Serial = '',
    [string]$Mapping = '',
    [switch]$KeepDevice,
    [switch]$Build
)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$insp = 'com.lordmacu.inspector'
$fixture = 'com.lordmacu.fixture'
$isFixture = ($Pkg -eq $fixture)
$shots = 'C:\dev\app-inspector\.superpowers\sdd\2026-12-01-fase3-pantallas-ui'
$res = [ordered]@{}
$warn = [ordered]@{}   # valor $true = visto, $false = AVISO
$p = $null
$prevSerial = $env:ANDROID_SERIAL   # se restaura al final: no dejar la consola apuntando a un emulador apagado
$leased = $false
$owner = "demo-fase3-$PID"

if ($Pkg -notmatch '^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$') { Write-Host "Paquete invalido: $Pkg"; exit 1 }
if (-not $Mapping -and $isFixture) { $Mapping = "$root\fixture\build\outputs\mapping\release\mapping.txt" }

function Sh([string]$cmd) { return ((& $adb -s $script:Serial shell $cmd) -join "`n") }
function Ctl([string]$a) { $parts = @($a -split ' '); return ((& "$PSScriptRoot\ctl.ps1" @parts) -join "`n") }
function Json([string]$a) {
    $raw = Ctl $a
    try { return $raw | ConvertFrom-Json } catch { Write-Host "(ctl $a no devolvio JSON: $($raw.Substring(0, [Math]::Min(300, $raw.Length))))"; return $null }
}
function WaitLog([string]$pattern, [int]$secs, [string]$tag = 'fixture:I') {
    $end = (Get-Date).AddSeconds($secs)   # plazo absoluto
    while ((Get-Date) -lt $end) {
        if (((& $adb -s $script:Serial logcat -d -s $tag) -join "`n") -match $pattern) { return $true }
        Start-Sleep -Milliseconds 700
    }
    return $false
}
function Shot([string]$name) { cmd /c "`"$adb`" -s $script:Serial exec-out screencap -p > `"$shots\$name`"" }
# Busca en la jerarquia (uiautomator) un nodo por content-desc o texto; devuelve su centro "x y" o ''.
function FindNode([string]$pattern) {
    try {
        Sh 'uiautomator dump /data/local/tmp/d3.xml' | Out-Null
        [xml]$x = Sh 'cat /data/local/tmp/d3.xml'
        foreach ($n in $x.SelectNodes('//node')) {
            if (($n.'content-desc' -match $pattern -or $n.text -match $pattern) -and $n.bounds -match '\[(\d+),(\d+)\]\[(\d+),(\d+)\]') {
                return "$([int](([int]$Matches[1] + [int]$Matches[3]) / 2)) $([int](([int]$Matches[2] + [int]$Matches[4]) / 2))"
            }
        }
    } catch { }
    return ''
}
function TapNode([string]$pattern) { $c = FindNode $pattern; if ($c) { Sh "input tap $c" | Out-Null; return $true }; return $false }
function ScreenNames($j) { return @(@($j.spans) + @($j.current) | Where-Object { $_ } | ForEach-Object { "$($_.kind):$($_.realName)" }) }
function Has($names, [string]$pattern) { return @($names | Where-Object { $_ -match $pattern }).Count -ge 1 }
# Relanza la app con el Inspector (sin cfg: lo manda el daemon) y, en la fixture, dispara el escenario screens.
function Launch([bool]$auto) {
    Sh "am force-stop $Pkg" | Out-Null
    & $adb -s $script:Serial logcat -c | Out-Null
    $out = Ctl "app-launch $Pkg"
    Write-Host "ctl app-launch -> $out"
    if ($isFixture) {
        $up = WaitLog 'result=' 120
        Write-Host "La fixture arranco: $up"
        Sh "am start -f 0x20000000 -n $Pkg/.MainActivity --es scenario screens --ez auto $($auto.ToString().ToLower())" | Out-Null
        $done = WaitLog 'scenario-done' 40
        Start-Sleep -Seconds 3
        return ($out -match '"started":true') -and $up -and $done
    }
    return ($out -match '"started":true')
}

try {
    # ---- dispositivo ----
    if (-not $Serial) {
        $leased = $true   # antes de pedirlo: el finally siempre suelta el prestamo y el turno con este mismo Owner
        for ($t = 0; $t -lt 3 -and -not $Serial; $t++) {
            try {
                $o = @(& "$PSScriptRoot\emu.ps1" up -Avd kino_phone -Owner $owner)
                $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
            } catch { Write-Host "emu.ps1 up fallo ($_): reintentando"; Start-Sleep -Seconds 15 }
        }
        if (-not $Serial) { throw 'emu.ps1 up no devolvio un serial' }
    }
    $env:ANDROID_SERIAL = $Serial
    Write-Host "Dispositivo: $Serial"
    # Recien arrancado, 'package' puede tardar en existir aunque boot_completed ya sea 1.
    $end = (Get-Date).AddSeconds(180)
    while ((Get-Date) -lt $end) { try { if ((Sh 'pm path android') -match 'package:') { break } } catch { }; Start-Sleep -Seconds 3 }

    # ---- compilar / instalar ----
    if ($Build) {
        & "$root\gradlew.bat" -p $root :app:assembleDebug :fixture:assembleRelease --console=plain | Out-Null
        $res['Compilar Inspector y fixture'] = ($LASTEXITCODE -eq 0)
    }
    $fxApk = "$root\fixture\build\outputs\apk\release\fixture-release.apk"
    if ($isFixture) {
        if (-not (Test-Path $fxApk)) { throw "No existe $fxApk (usa -Build)" }
        & $adb -s $Serial install -r $fxApk | Out-Null
        $res['Instalar la fixture'] = ($LASTEXITCODE -eq 0)
    }
    # demo-tarea9: instala el Inspector, concede permisos, reinicia inspectord, habilita $Pkg y activa la accesibilidad.
    & "$PSScriptRoot\demo-tarea9.ps1" -Pkg $Pkg -Serial $Serial -NoBuild | Out-Host
    $res['Preparar el Inspector (demo-tarea9: permisos, daemon, accesibilidad)'] = ($LASTEXITCODE -eq 0)
    $env:ANDROID_SERIAL = $Serial
    # Tras instalar con el servicio activo, dos instancias del servicio de accesibilidad se pisan: la vieja atiende @inspector.app
    # unos segundos y al morir no queda nadie (la nueva no pudo abrir el nombre). Se hace un ciclo limpio: se mata el
    # Inspector, se espera a que muera y se reactiva el servicio una sola vez; luego se comprueba dos veces, con pausa.
    $a11y = "$insp/$insp.service.ForegroundWatcher"
    $stable = $false
    for ($t = 0; $t -lt 3 -and -not $stable; $t++) {
        Sh "am force-stop $insp" | Out-Null
        Start-Sleep -Seconds 6
        Sh "settings put secure enabled_accessibility_services $a11y" | Out-Null
        Sh 'settings put secure accessibility_enabled 1' | Out-Null
        Start-Sleep -Seconds 10
        $stable = ((Ctl "ui $Pkg") -notmatch 'apagado')
        if ($stable) { Start-Sleep -Seconds 15; $stable = ((Ctl "ui $Pkg") -notmatch 'apagado') }
        if (-not $stable) { Write-Host "El servicio de accesibilidad no atiende @inspector.app (intento $($t + 1)): se repite el ciclo" }
    }
    $res['Servicio de accesibilidad atiende consultas (@inspector.app)'] = $stable

    if ($isFixture) {
        # ---- 1) sin mapping ----
        Write-Host "`n===== 1) Fixture SIN mapping ====="
        Sh "su 0 rm -rf /data/data/$insp/files/mappings/$Pkg" | Out-Null
        $res['Lanzar con el Inspector (app-launch started:true, escenario terminado)'] = Launch $true
        $j = Json "screen $Pkg"
        Write-Host (($j | ConvertTo-Json -Depth 6 -Compress))
        $n = ScreenNames $j
        $res['Sin mapping: la linea de tiempo tiene ViewsActivity'] = Has $n '^activity:.*ViewsActivity$'
        $res['Sin mapping: la linea de tiempo tiene ComposeActivity'] = Has $n '^activity:.*ComposeActivity$'
        $res['Sin mapping: hay un tramo de dialogo'] = Has $n '^dialog:'

        # ---- 2) con mapping ----
        Write-Host "`n===== 2) Fixture CON mapping ($Mapping) ====="
        & "$PSScriptRoot\push-mapping.ps1" -Pkg $Pkg -Mapping $Mapping -Serial $Serial | Out-Host
        $res['push-mapping -> ok <n> clases'] = ($LASTEXITCODE -eq 0)
        $res['Con mapping: lanzar de nuevo (app-launch, escenario terminado)'] = Launch $true
        $j = Json "screen $Pkg"
        Write-Host (($j | ConvertTo-Json -Depth 6 -Compress))
        $n = ScreenNames $j
        $res['Con mapping: ListaFragment con su nombre real'] = Has $n '^fragment:.*ListaFragment$'
        $res['Con mapping: DetalleFragment con su nombre real'] = Has $n '^fragment:.*DetalleFragment$'
        $res['Con mapping: AvisoDialog con su nombre real'] = Has $n '^dialog:.*AvisoDialog$'
        $res['Con mapping: ComposeActivity'] = Has $n '^activity:.*ComposeActivity$'
        $res['Con mapping: ruta inicio'] = Has $n '^nav:inicio$'
        $res['Con mapping: ruta detalle/{id}'] = Has $n '^nav:detalle/\{id\}$'
        if (@($j.taps).Count -gt 0) { $res["Toques vistos en taps ($(@($j.taps).Count), los de Views)"] = $true }
        else { $warn['Sin toques en taps tras el escenario automatico (los clics programaticos pueden llegar sin evento)'] = $false }

        # ---- 3) arbol de interfaz y toque real ----
        Write-Host "`n===== 3) Interfaz y toque real ====="
        Sh "am start -f 0x20000000 -n $Pkg/.MainActivity --es scenario screens --ez auto false" | Out-Null
        Start-Sleep -Seconds 4
        $ui = Json "ui $Pkg"
        $btn = @($ui.nodes | Where-Object { $_.viewId -like '*ir_detalle' }) | Select-Object -First 1
        Write-Host "ui: $(@($ui.nodes).Count) nodos; boton: $($btn | ConvertTo-Json -Compress)"
        $res['ctl ui contiene ir_detalle'] = ($null -ne $btn)
        if ($btn) {
            $x = [int](($btn.l + $btn.r) / 2); $y = [int](($btn.t + $btn.b) / 2)
            Sh "input tap $x $y" | Out-Null; Start-Sleep -Seconds 3
            $j = Json "screen $Pkg"
            Write-Host "tras el toque en ($x,$y): current = $(@($j.current | ForEach-Object { "$($_.kind):$($_.name)" }) -join ', ')"
            $res['Toque real en "Ir a detalle" -> screen.current = detalle/{id}'] = (Has (ScreenNames @{ spans = @(); current = $j.current }) '^nav:detalle/\{id\}$')
            Sh 'input keyevent 4' | Out-Null; Start-Sleep -Seconds 3
            $j = Json "screen $Pkg"
            $res['input keyevent 4 (atras) -> vuelve a inicio'] = (Has (ScreenNames @{ spans = @(); current = $j.current }) '^nav:inicio$') -and -not (Has (ScreenNames @{ spans = @(); current = $j.current }) '^nav:detalle')
            $warn['Los toques de Compose no emiten TYPE_VIEW_CLICKED: no salen en taps (solo los clics de Views, con "tras clic en <listener>")'] = $false
        }

        # ---- capturas de la burbuja (Pantallas e Interfaz): uiautomator reengancha el servicio de accesibilidad, por eso va al final ----
        $wm = (Sh 'wm size') -split "`n" | Select-Object -Last 1
        $dn = (Sh 'wm density') -split "`n" | Select-Object -Last 1
        if ($wm -match '(\d+)x(\d+)' -and $dn -match '(\d+)') {
            $w = [int]$Matches[1]; $h = [int]$Matches[2]
            $wm -match '(\d+)x(\d+)' | Out-Null; $w = [int]$Matches[1]; $h = [int]$Matches[2]
            $dn -match '(\d+)' | Out-Null; $d = [int]$Matches[1] / 160.0
            Sh 'input keyevent 3' | Out-Null; Start-Sleep -Seconds 1
            Sh "am start -f 0x20000000 -n $Pkg/.MainActivity --es scenario screens --ez auto false" | Out-Null; Start-Sleep -Seconds 4
            Sh ("input tap {0} {1}" -f ($w - [int](28 * $d)), ([int]($h / 3) + [int](28 * $d))) | Out-Null   # burbuja: borde derecho, h/3
            Start-Sleep -Seconds 2
            if (TapNode 'Abrir la pestaña Pantallas') {
                Start-Sleep -Seconds 3; Shot 'demo3-pantallas.png'
                if (TapNode 'Abrir la pestaña Interfaz') { Start-Sleep -Seconds 3; Shot 'demo3-interfaz.png' }
                else { $warn['No se encontro la pestaña Interfaz para la captura'] = $false }
                TapNode '^Cerrar$' | Out-Null; Start-Sleep -Seconds 1
            } else {
                Shot 'demo3-burbuja.png'
                $warn['No se abrio el panel de la burbuja (¿cambio de posicion?): captura demo3-burbuja.png; mirala a mano'] = $false
            }
        } else { $warn['No se pudo leer wm size/density: sin capturas'] = $false }

        # ---- 4) ganchos dinamicos y listener del clic de View ----
        Write-Host "`n===== 4) Ganchos dinamicos (dump --mapping) ====="
        $abrir = ''
        $m = Select-String -Path $Mapping -Pattern '^com\.lordmacu\.fixture\.screens\.AbrirDetalle -> (\S+):$' | Select-Object -First 1
        if ($m) { $abrir = ($m.Matches[0].Groups[1].Value -split '\.')[-1] }
        & $adb -s $Serial push $Mapping /data/local/tmp/fx-mapping.txt | Out-Null
        Sh "am force-stop $Pkg" | Out-Null
        & $adb -s $Serial logcat -c | Out-Null
        $out = Ctl "launch $Pkg"
        Write-Host "ctl launch -> $out"
        $dpid = if ($out -match '(?m)^ok (\d+)') { $Matches[1] } else { '' }
        $res['Ganchos: ctl launch -> ok <pid>'] = ($dpid -ne '')
        if ($dpid) {
            WaitLog 'result=' 120 | Out-Null
            $f = "$env:TEMP\demo-fase3-dump.txt"
            $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + "dump $dpid 40 --no-trace --pretty --mapping /data/local/tmp/fx-mapping.txt"
            $p = Start-Process -FilePath $adb -ArgumentList "-s $Serial shell `"su 0 sh -c '$inner'`"" -RedirectStandardOutput $f -NoNewWindow -PassThru
            WaitLog 'ganchos dinamicos: ' 60 'inspector:I' | Out-Null
            Sh "am start -f 0x20000000 -n $Pkg/.MainActivity --es scenario screens --ez auto true" | Out-Null
            WaitLog 'scenario-done' 40 | Out-Null
            if (-not $p.WaitForExit(60000)) { $p.Kill() }
            $dl = @([IO.File]::ReadAllText($f, [Text.Encoding]::UTF8) -split "`r?`n" | Where-Object { $_ -match '^\[(hooks|aviso|info)\]' })
            Write-Host "HOOKS_RESULT / avisos:"; $dl | ForEach-Object { Write-Host "  $_" }
            $res['HOOKS_RESULT: estados 0=instalado 1=pendiente 2=no disponible (sin 3=invalida)'] = (@($dl | Where-Object { $_ -match '^\[hooks\] req=\d+ estados=[0-2](,[0-2])*$' }).Count -ge 1)
            $all = @([IO.File]::ReadAllText($f, [Text.Encoding]::UTF8) -split "`r?`n")
            $res['Clic de View: ui.click del boton con listener AbrirDetalle'] =
                (@($all | Where-Object { $_ -match "^\[ui\] ui\.click Button@\w+ (AbrirDetalle|$abrir)@" }).Count -ge 1)
            $res['Ganchos: la fixture sigue viva'] = (((Sh "pidof $Pkg").Trim() -split '\s+') -contains $dpid)
        }
    } else {
        # ---- otra app ----
        Write-Host "`n===== Otra app: $Pkg ====="
        if ($Mapping) {
            & "$PSScriptRoot\push-mapping.ps1" -Pkg $Pkg -Mapping $Mapping -Serial $Serial | Out-Host
            $res['push-mapping -> ok <n> clases'] = ($LASTEXITCODE -eq 0)
        }
        $res['app-launch -> started:true'] = Launch $false
        Write-Host 'Esperando 40 s a que la app arranque y se vean pantallas...'
        Start-Sleep -Seconds 40
        $j = Json "screen $Pkg"
        $n = ScreenNames $j
        Write-Host "screen: sesion $($j.sessionId); tramos: $($n -join ' | ')"
        Write-Host "current: $(@($j.current | ForEach-Object { "$($_.kind):$($_.realName)" }) -join ', '); taps: $(@($j.taps).Count)"
        $res['ctl screen tiene al menos una Activity'] = (Has $n '^activity:')
        $ui = Json "ui $Pkg"
        $cnt = @($ui.nodes).Count
        Write-Host "ui: $cnt nodos (truncado: $($ui.truncated)); primeros textos/ids:"
        @($ui.nodes | Where-Object { $_.text -or $_.viewId -or $_.desc } | Select-Object -First 15) | ForEach-Object { Write-Host "  $($_.cls) id=$($_.viewId) text=$($_.text) desc=$($_.desc)" }
        if ($cnt -gt 20) { $res["ctl ui con mas de 20 nodos ($cnt)"] = $true }
        else { $warn["ctl ui devolvio solo $cnt nodos (pantalla simple o sin accesibilidad en esa vista): nada que comparar"] = $false }
        $res['La app sigue viva'] = ((Sh "pidof $Pkg").Trim() -ne '')
    }
} catch {
    Write-Host "ERROR: $_"
    $res['Ejecucion sin errores'] = $false
} finally {
    if ($p -and -not $p.HasExited) { try { $p.Kill() } catch { } }
    try { & $adb -s $Serial shell "su 0 sh -c 'pkill -f [I]nspectorCtl'" 2>&1 | Out-Null } catch { }
    # Sin propiedades wrap.* colgadas.
    try { $w = (Sh "getprop wrap.$Pkg").Trim(); if ($w) { Sh "su 0 setprop wrap.$Pkg ''" | Out-Null } } catch { }
    try { $res["wrap.$Pkg vacio"] = ((Sh "getprop wrap.$Pkg").Trim() -eq '') } catch { $res["wrap.$Pkg vacio"] = $false }
    $env:ANDROID_SERIAL = $prevSerial
    if ($leased -and -not $KeepDevice) { & "$PSScriptRoot\emu.ps1" down -Avd kino_phone -Owner $owner | Out-Host }
}

Write-Host "`n===== RESUMEN Fase 3 ($Pkg) ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
foreach ($k in $warn.Keys) { Write-Host ("[AVISO] {0}" -f $k) }
Write-Host @"

Para mirar la burbuja a mano (en el dispositivo):
  1. Con $Pkg en primer plano toca la burbuja: pestaña Pantallas = linea de tiempo (Activity, Fragment, rutas, dialogos)
     con nombres reales si importaste el mapping.txt (Apps -> "mapping.txt: Importar").
  2. Pestaña Interfaz -> "Señalar" y toca un elemento: sale su nodo, el id efectivo y el listener que manejo el clic.
  3. En Traza, el chip "Pantalla: X" filtra la traza de ese tramo; el chip "R8" alterna nombres reales/ofuscados.
"@
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
