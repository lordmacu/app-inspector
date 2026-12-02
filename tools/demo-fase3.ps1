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
$a11yPrev = $null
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
# Busca un nodo de la burbuja con el arbol del propio Inspector (`ctl ui`): uiautomator suspenderia el servicio de
# accesibilidad y la burbuja con el. Devuelve el centro "x y" del primer nodo cuyo desc o texto casa, o ''.
function FindInsp([string]$pattern) {
    $u = Json "ui $insp"
    $n = @($u.nodes | Where-Object { ($_.desc -match $pattern -or $_.text -match $pattern) -and $_.r -gt $_.l }) | Select-Object -First 1
    if ($n) { return "$([int](($n.l + $n.r) / 2)) $([int](($n.t + $n.b) / 2))" }
    return ''
}
# Toca el nodo de la burbuja; si no sale en el arbol, toca $fallback ("x y" calculado con wm size/density) si se da.
function TapInsp([string]$pattern, [string]$fallback = '') {
    $c = FindInsp $pattern
    if (-not $c) { if (-not $fallback) { return $false }; Write-Host "(no se hallo '$pattern' en ctl ui $insp; posicion fija $fallback)"; $c = $fallback }
    Sh "input tap $c" | Out-Null; return $true
}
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
    # Lista de servicios de accesibilidad del dispositivo: demo-tarea9 le agrega el nuestro (sin pisar los demas) y al final
    # se deja como estaba.
    $a11yPrev = (Sh 'settings get secure enabled_accessibility_services').Trim()
    $a11yOnPrev = (Sh 'settings get secure accessibility_enabled').Trim()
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
    # Tras instalar con el servicio activo el sistema reengancha el servicio de accesibilidad: el nuevo vuelve a abrir
    # @inspector.app en cuanto el viejo lo suelta. Basta con esperar a que responda.
    # `ctl ui com.lordmacu.inspector` solo devuelve nodos con una ventana del Inspector en pantalla.
    Sh "am start -W -n $insp/.MainActivity" | Out-Null
    $stable = $false
    for ($t = 0; $t -lt 30 -and -not $stable; $t++) {
        $stable = ((Ctl "ui $insp") -match '"nodes"')
        if (-not $stable) { Start-Sleep -Seconds 1 }
    }
    $res['Servicio de accesibilidad atiende consultas (@inspector.app)'] = $stable
    # uiautomator suspende y reengancha el servicio de accesibilidad: @inspector.app debe seguir respondiendo (nombre liberado).
    Sh 'uiautomator dump /data/local/tmp/d3.xml' | Out-Null
    Start-Sleep -Seconds 3
    $r3 = Ctl "ui $insp"
    Start-Sleep -Seconds 17
    $r20 = Ctl "ui $insp"
    Write-Host "tras uiautomator dump: ctl ui a los 3 s -> $($r3.Substring(0, [Math]::Min(60, $r3.Length))); a los 20 s -> $($r20.Substring(0, [Math]::Min(60, $r20.Length)))"
    $res['Tras uiautomator dump, ctl ui responde a los 3 s y a los 20 s'] = ($r3 -match '"nodes"') -and ($r20 -match '"nodes"')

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

        # ---- capturas de la burbuja (Pantallas e Interfaz): las pestanas se buscan con `ctl ui com.lordmacu.inspector` ----
        $wm = (Sh 'wm size') -split "`n" | Select-Object -Last 1
        $dn = (Sh 'wm density') -split "`n" | Select-Object -Last 1
        if ($wm -match '(\d+)x(\d+)' -and $dn -match '(\d+)') {
            $wm -match '(\d+)x(\d+)' | Out-Null; $w = [int]$Matches[1]; $h = [int]$Matches[2]
            $dn -match '(\d+)' | Out-Null; $d = [int]$Matches[1] / 160.0
            Sh 'input keyevent 3' | Out-Null; Start-Sleep -Seconds 1
            Sh "am start -f 0x20000000 -n $Pkg/.MainActivity --es scenario screens --ez auto false" | Out-Null; Start-Sleep -Seconds 4
            # Respaldo si las ventanas superpuestas no salen en getWindows (posiciones de BubbleController/PanelContent):
            # burbuja en el borde derecho a h/3; panel abajo con 55 % del alto; asa 22 dp, cabecera ~48 dp, pestanas ~48 dp.
            # shortcut: anchos de pestana estimados (Traza 72, Red 64, Eventos 86, Pantallas 98, Interfaz 88 dp); si cambian las pestanas, recalcular.
            $tabsY = [int]($h * 0.45 + (22 + 48 + 24) * $d)
            $fbBubble = "{0} {1}" -f ($w - [int](28 * $d)), ([int]($h / 3) + [int](28 * $d))
            $fbPantallas = "{0} {1}" -f [int]((8 + 72 + 64 + 86 + 49) * $d), $tabsY
            $fbInterfaz = "{0} {1}" -f [int]((8 + 72 + 64 + 86 + 98 + 44) * $d), $tabsY
            $bub = @((Json "ui $insp").nodes | Where-Object { $_.clickable -and ($_.r - $_.l) -le 60 * $d -and ($_.b - $_.t) -le 60 * $d }) | Select-Object -First 1
            $bubXY = if ($bub) { "$([int](($bub.l + $bub.r) / 2)) $([int](($bub.t + $bub.b) / 2))" } else { $fbBubble }
            Write-Host "burbuja: $bubXY $(if ($bub) { '(ctl ui)' } else { '(posicion fija)' })"
            Sh "input tap $bubXY" | Out-Null
            Start-Sleep -Seconds 2
            $res['Burbuja: la pestana Pantallas sale en ctl ui com.lordmacu.inspector'] = [bool](FindInsp 'Abrir la pesta.a Pantallas')
            if (TapInsp 'Abrir la pesta.a Pantallas' $fbPantallas) {
                Start-Sleep -Seconds 3; Shot 'demo3-pantallas.png'
                $res['Burbuja: pestana Pantallas abierta (captura demo3-pantallas.png)'] = [bool](FindInsp 'Pesta.a Pantallas, abierta')
                TapInsp 'Abrir la pesta.a Interfaz' $fbInterfaz | Out-Null
                Start-Sleep -Seconds 3; Shot 'demo3-interfaz.png'
                $res['Burbuja: pestana Interfaz abierta (captura demo3-interfaz.png)'] = [bool](FindInsp 'Pesta.a Interfaz, abierta')
                TapInsp '^Cerrar$' | Out-Null; Start-Sleep -Seconds 1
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
    try { Sh 'rm -f /data/local/tmp/d3.xml /data/local/tmp/t9.xml /data/local/tmp/fx-mapping.txt' | Out-Null } catch { }
    # Servicios de accesibilidad como estaban antes del demo.
    try {
        if ($null -ne $a11yPrev) {
            if ($a11yPrev -and $a11yPrev -ne 'null') { Sh "settings put secure enabled_accessibility_services '$a11yPrev'" | Out-Null }
            else { Sh 'settings delete secure enabled_accessibility_services' | Out-Null }
            if ($a11yOnPrev -match '^[01]$') { Sh "settings put secure accessibility_enabled $a11yOnPrev" | Out-Null }
        }
    } catch { }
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
