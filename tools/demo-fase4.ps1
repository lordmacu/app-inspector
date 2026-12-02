# Demo de la fase 4 (extras): aviso de red nativa, Seguir objeto, búsqueda en la traza, retrace de excepciones, instantánea de
# interfaz y exportación al cerrar. Resume OK/FAIL/AVISO. También mide la sobrecarga de grabar con y sin el indexador de objetos.
#
# Uso: tools\demo-fase4.ps1 -Pkg <paquete> [-Serial <serie>] [-Mapping <mapping.txt>] [-KeepDevice] [-Build] [-BenchRuns 3]
#   -Pkg       com.lordmacu.fixture (por defecto): escenarios native y retrace, follow, snapshot, exceptions, sobrecarga y
#              exportación. Cualquier otro paquete (p. ej. com.arkiv.player.light): lanza, 40 s, snapshot, sessions, app viva y exportación.
#   -Serial    dispositivo ya encendido. Sin -Serial presta kino_phone con `emu.ps1 up` (turno <= 30 min) y lo suelta en el
#              finally salvo -KeepDevice.
#   -Mapping   mapping.txt de R8 (por defecto el de la fixture; en otras apps solo si se pasa).
#   -Build     compila antes :app:assembleDebug y :fixture:assembleRelease en una sola invocación de Gradle.
#   -BenchRuns repeticiones de la medida de sobrecarga por modo (con / sin indexador); 0 la omite.
# Nunca `ctl dump` sobre una app que la burbuja esté grabando (un cliente a la vez): aquí solo se usan consultas al Inspector.
param(
    [string]$Pkg = 'com.lordmacu.fixture',
    [string]$Serial = '',
    [string]$Mapping = '',
    [switch]$KeepDevice,
    [switch]$Build,
    [int]$BenchRuns = 3
)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$insp = 'com.lordmacu.inspector'
$fixture = 'com.lordmacu.fixture'
$isFixture = ($Pkg -eq $fixture)
$shots = 'C:\dev\ai-f4\.superpowers\sdd\2026-12-01-fase4-extras'
$res = [ordered]@{}
$warn = [ordered]@{}   # AVISO: el valor no se usa
$a11yPrev = $null
$prevSerial = $env:ANDROID_SERIAL
$leased = $false
$owner = "demo-fase4-$PID"
$dsFile = "/data/data/$insp/files/datastore/inspector_settings.preferences_pb"
$dsBak = '/data/local/tmp/demo4-ds.bak'
$dsHad = $false
$pull = "$env:TEMP\demo-fase4-pull"
$bench = [ordered]@{ con = @(); sin = @() }

if ($Pkg -notmatch '^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$') { Write-Host "Paquete inválido: $Pkg"; exit 1 }
if (-not $Mapping -and $isFixture) { $Mapping = "$root\fixture\build\outputs\mapping\release\mapping.txt" }

function Sh([string]$cmd) { return ((& $adb -s $script:Serial shell $cmd) -join "`n") }
function Ctl([string]$a) { $parts = @($a -split ' '); return ((& "$PSScriptRoot\ctl.ps1" @parts) -join "`n") }
function Json([string]$a) {
    $raw = Ctl $a
    try { return $raw | ConvertFrom-Json } catch { Write-Host "(ctl $a no devolvió JSON: $($raw.Substring(0, [Math]::Min(300, $raw.Length))))"; return $null }
}
function WaitLog([string]$pattern, [int]$secs, [string]$tag = 'fixture:I') {
    $end = (Get-Date).AddSeconds($secs)
    while ((Get-Date) -lt $end) {
        $m = [regex]::Match(((& $adb -s $script:Serial logcat -d -s $tag) -join "`n"), $pattern)
        if ($m.Success) { return $m }
        Start-Sleep -Milliseconds 700
    }
    return $null
}
function Shot([string]$name) { cmd /c "`"$adb`" -s $script:Serial exec-out screencap -p > `"$shots\$name`"" }
# Nodo de la burbuja con el árbol del propio Inspector (`ctl ui`): uiautomator suspendería su servicio de accesibilidad.
function FindInsp([string]$pattern) {
    $u = Json "ui $insp"
    $n = @($u.nodes | Where-Object { ($_.desc -match $pattern -or $_.text -match $pattern) -and $_.r -gt $_.l }) | Select-Object -First 1
    if ($n) { return "$([int](($n.l + $n.r) / 2)) $([int](($n.t + $n.b) / 2))" }
    return ''
}
function TapInsp([string]$pattern) {
    $c = FindInsp $pattern
    if (-not $c) { return $false }
    Sh "input tap $c" | Out-Null; return $true
}
# Espera a que el servicio de accesibilidad del Inspector atienda `ctl ui` (tras reinstalar o reiniciar el proceso).
function WaitA11y([int]$secs = 40) {
    for ($t = 0; $t -lt $secs; $t++) { if ((Ctl "ui $insp") -match '"nodes"') { return $true }; Start-Sleep -Seconds 1 }
    return $false
}
# Relanza la app observada con el Inspector (sin trazas salvo -Trace); en la fixture espera su arranque.
function Launch([bool]$trace) {
    Sh "am force-stop $Pkg" | Out-Null
    & $adb -s $script:Serial logcat -c | Out-Null
    $out = Ctl "app-launch $Pkg$(if ($trace) { ' --trace' })"
    Write-Host "ctl app-launch -> $out"
    $ok = ($out -match '"started":true')
    if ($isFixture) { $ok = $ok -and [bool](WaitLog 'result=' 120) }
    return $ok
}
function Scenario([string]$name, [int]$secs = 40) {
    Sh "am start -f 0x20000000 -n $Pkg/.MainActivity --es scenario $name" | Out-Null
    return [bool](WaitLog "scenario-done $name" $secs)
}
# Activa el interruptor "Exportar cada sesión a Documents al cerrarla" de la pantalla Apps (toque por el árbol del Inspector).
# ¿Está encendido "export_on_close"? Se lee del DataStore (preferences_pb: clave + Value{boolean=true} = 12 02 08 01); ctl ui no expone `checked`.
function ExportIsOn {
    $key = (('export_on_close'.ToCharArray() | ForEach-Object { '{0:x2}' -f [int]$_ }) -join '')
    $hex = ((Sh "su 0 sh -c 'od -An -tx1 -v $dsFile'") -join '') -replace '\s', ''
    return ($hex -match ($key + '12020801'))
}
function EnableExport {
    if (ExportIsOn) { return $true }   # ya encendido (p. ej. corrida anterior cortada): tocar lo apagaría
    Sh "am start -W -n $insp/.MainActivity" | Out-Null
    Start-Sleep -Seconds 2
    $title = $null; $sub = $null
    for ($t = 0; $t -lt 15 -and (-not $title -or -not $sub); $t++) {   # el árbol tarda en salir tras reiniciar el Inspector
        $u = Json "ui $insp"
        $title = @($u.nodes | Where-Object { $_.text -match '^Exportar cada sesi' }) | Select-Object -First 1
        $sub = @($u.nodes | Where-Object { $_.text -match '^Las sesiones exportadas' }) | Select-Object -First 1
        if (-not $title -or -not $sub) { Start-Sleep -Seconds 2 }
    }
    if (-not $title -or -not $sub) { Write-Host '(no se halló el interruptor de exportar en ctl ui)'; return $false }
    $sw = @($u.nodes | Where-Object { $_.clickable -and $_.l -ge ($sub.r - 5) -and $_.t -ge ($title.t - 30) -and $_.b -le ($sub.b + 30) }) | Select-Object -First 1
    $y = [int](($title.t + $sub.b) / 2)
    if ($sw) { $x = [int](($sw.l + $sw.r) / 2); $y = [int](($sw.t + $sw.b) / 2) }
    else {
        $wm = (Sh 'wm size') -split "`n" | Select-Object -Last 1
        if ($wm -notmatch '(\d+)x(\d+)') { return $false }
        $x = [int](($sub.r + [int]$Matches[1]) / 2)
    }
    Sh "input tap $x $y" | Out-Null
    for ($t = 0; $t -lt 10 -and -not (ExportIsOn); $t++) { Start-Sleep -Milliseconds 500 }   # el DataStore escribe en segundo plano
    return (ExportIsOn)
}
function ListExports { return @((Sh "ls /sdcard/Documents/AppInspector/$Pkg 2>/dev/null") -split "`r?`n" | ForEach-Object { $_.Trim() } | Where-Object { $_ -like '*.inspector' }) }
# Solo los .inspector NUEVOS de esta corrida: los que ya existían (exportaciones del usuario) no cuentan ni se tocan.
# Sin lista previa capturada ($null: falló algo antes, Ctrl+C...) no hay "nuevos": nunca se cuenta ni se borra nada.
function ExportFiles { if ($null -eq $script:PreExisting) { return @() }; return @(ListExports | Where-Object { $script:PreExisting -notcontains $_ }) }
# Cierra la app observada (no el Inspector) y espera la exportación.
function CloseAndExport {
    Sh "am force-stop $Pkg" | Out-Null
    $end = (Get-Date).AddSeconds(60)
    while ((Get-Date) -lt $end -and (ExportFiles).Count -eq 0) { Start-Sleep -Seconds 2 }
    return @(ExportFiles)
}
# Una medida de sobrecarga: reinicia el Inspector con o sin indexador (archivo databases/no-obj-index) y graba 20 000 vueltas de Steps.*.
function BenchRun([bool]$index) {
    $uid = (Sh "su 0 stat -c %u /data/data/$insp").Trim()
    if ($index) { Sh "su 0 rm -f /data/data/$insp/databases/no-obj-index" | Out-Null }
    else { Sh "su 0 sh -c 'touch /data/data/$insp/databases/no-obj-index; chown ${uid}:${uid} /data/data/$insp/databases/no-obj-index; restorecon /data/data/$insp/databases/no-obj-index'" | Out-Null }
    Sh "am force-stop $Pkg; am force-stop $insp" | Out-Null
    Sh "am start -W -n $insp/.MainActivity" | Out-Null
    if (-not (WaitA11y 40)) { & "$PSScriptRoot\demo-tarea9.ps1" -Pkg $Pkg -Serial $script:Serial -NoBuild | Out-Null; $env:ANDROID_SERIAL = $script:Serial; WaitA11y 40 | Out-Null }
    if (-not (Launch $true)) { return $null }
    Sh "am start -f 0x20000000 -n $Pkg/.MainActivity --es scenario tracebench" | Out-Null
    $m = WaitLog 'trace n=20000 ms=(\d+)' 120 'fixture-bench:I'
    if ($m) { return [int]$m.Groups[1].Value }
    return $null
}
function Median($v) { $s = @($v | Sort-Object); if ($s.Count -eq 0) { return $null }; return $s[[int][Math]::Floor(($s.Count - 1) / 2)] }

$script:PreExisting = $null
try {
    # ---- dispositivo ----
    if (-not $Serial) {
        $leased = $true   # antes de pedirlo: el finally siempre suelta el préstamo y el turno con este mismo Owner
        for ($t = 0; $t -lt 3 -and -not $Serial; $t++) {
            try {
                $o = @(& "$PSScriptRoot\emu.ps1" up -Avd kino_phone -Owner $owner)
                $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
            } catch { Write-Host "emu.ps1 up falló ($_): reintentando"; Start-Sleep -Seconds 15 }
        }
        if (-not $Serial) { throw 'emu.ps1 up no devolvió un serial' }
    }
    $env:ANDROID_SERIAL = $Serial
    Write-Host "Dispositivo: $Serial"
    $a11yPrev = (Sh 'settings get secure enabled_accessibility_services').Trim()
    $a11yOnPrev = (Sh 'settings get secure accessibility_enabled').Trim()
    $end = (Get-Date).AddSeconds(180)
    while ((Get-Date) -lt $end) { try { if ((Sh 'pm path android') -match 'package:') { break } } catch { }; Start-Sleep -Seconds 3 }

    # ---- compilar / instalar ----
    if ($Build) {
        & "$root\gradlew.bat" -p $root :app:assembleDebug :fixture:assembleRelease --console=plain | Out-Null
        $res['Compilar Inspector y fixture'] = ($LASTEXITCODE -eq 0)
    }
    if ($isFixture) {
        $fxApk = "$root\fixture\build\outputs\apk\release\fixture-release.apk"
        if (-not (Test-Path $fxApk)) { throw "No existe $fxApk (usa -Build)" }
        & $adb -s $Serial install -r $fxApk | Out-Null
        $res['Instalar la fixture'] = ($LASTEXITCODE -eq 0)
    }
    # Ajustes del Inspector limpios (filtros y silenciados viejos escondían Steps.*): se guarda el DataStore y se devuelve al final.
    Sh "am force-stop $insp" | Out-Null
    $dsHad = ((Sh "su 0 sh -c 'test -f $dsFile && cp $dsFile $dsBak && echo si'") -match 'si')
    Sh "su 0 rm -f $dsFile" | Out-Null
    # demo-tarea9: instala el Inspector, concede permisos, reinicia inspectord, habilita $Pkg y activa la accesibilidad.
    & "$PSScriptRoot\demo-tarea9.ps1" -Pkg $Pkg -Serial $Serial -NoBuild | Out-Host
    $res['Preparar el Inspector (demo-tarea9: permisos, daemon, accesibilidad)'] = ($LASTEXITCODE -eq 0)
    $env:ANDROID_SERIAL = $Serial
    Sh "am start -W -n $insp/.MainActivity" | Out-Null
    $res['Servicio de accesibilidad atiende consultas (@inspector.app)'] = (WaitA11y 40)
    if ($Mapping -and (Test-Path $Mapping)) {
        & "$PSScriptRoot\push-mapping.ps1" -Pkg $Pkg -Mapping $Mapping -Serial $Serial | Out-Host
        $res['push-mapping -> ok <n> clases'] = ($LASTEXITCODE -eq 0)
    }
    Sh "su 0 rm -f /data/data/$insp/databases/no-obj-index" | Out-Null
    # Una falla de adb/ls NO debe parecer una carpeta vacía: solo se acepta __OK__ al final o __NODIR__; si no, PreExisting queda $null (no se borra nada).
    $dir = "/sdcard/Documents/AppInspector/$Pkg"
    $raw = @(& $adb -s $script:Serial shell "if [ -d '$dir' ]; then ls -1 '$dir'; echo __OK__; else echo __NODIR__; fi" 2>$null | ForEach-Object { "$_".Trim() } | Where-Object { $_ })
    if ($LASTEXITCODE -eq 0 -and $raw.Count -ge 1 -and $raw[-1] -eq '__NODIR__' -and $raw.Count -eq 1) { $script:PreExisting = @() }
    elseif ($LASTEXITCODE -eq 0 -and $raw.Count -ge 1 -and $raw[-1] -eq '__OK__') { $script:PreExisting = @($raw | Where-Object { $_ -like '*.inspector' }) }
    else { $script:PreExisting = $null; Write-Host '(no se pudo listar Documents/AppInspector: no se contarán ni se borrarán exportaciones)' }
    Write-Host "Exportaciones previas en $dir (se conservan): $(@($script:PreExisting).Count)"

    if ($isFixture) {
        # ---- 1) grabación con traza + escenarios native y retrace ----
        Write-Host "`n===== 1) Fixture con traza: escenarios native y retrace ====="
        $res['app-launch --trace (started:true, la fixture arrancó)'] = Launch $true
        $res['Escenario native terminado'] = Scenario 'native'
        $res['Escenario retrace terminado'] = Scenario 'retrace'
        Start-Sleep -Seconds 3
        $se = @(Json "sessions $Pkg")
        Write-Host "sessions: $((($se | ConvertTo-Json -Depth 4 -Compress)))"
        $res['ctl sessions: libcronet_fx.so en nativeLibs'] = (@($se | Where-Object { (($_.nativeLibs | ConvertTo-Json -Compress -Depth 4) -match 'libcronet_fx\.so') }).Count -ge 1)

        # ---- 2) Seguir objeto, instantánea y retrace ----
        Write-Host "`n===== 2) follow, snapshot y exceptions ====="
        $f = Json "follow $Pkg live --method com.lordmacu.fixture.flow.Steps.parse --ret"
        Write-Host "follow: $(($f | ConvertTo-Json -Depth 3 -Compress))"
        $res['follow Steps.parse --ret: count 2 (retorno de parse + argumento de transform)'] = ($null -ne $f -and $f.count -eq 2)
        $png = "$shots\demo4-snapshot-ctl.png"
        Remove-Item $png -ErrorAction SilentlyContinue
        $snap = Ctl "snapshot $Pkg --png $png"
        $res['snapshot --png: PNG de más de 0 bytes en la PC'] = ((Test-Path $png) -and ((Get-Item $png).Length -gt 0))
        $res['snapshot: el árbol tiene nodos'] = ($snap -match '"nodes":\[\{')
        $ex = Ctl "exceptions $Pkg live"
        Write-Host "exceptions: $($ex.Substring(0, [Math]::Min(500, $ex.Length)))"
        $res['exceptions live: Validador.validar(Validador.kt:<línea>)'] = ($ex -match 'Validador\.validar\(Validador(\.kt)?:\d+')

        # ---- 3) capturas de la burbuja ----
        Write-Host "`n===== 3) Burbuja: capturas ====="
        Sh 'input keyevent 3' | Out-Null; Start-Sleep -Seconds 1
        Sh "am start -f 0x20000000 -n $Pkg/.MainActivity" | Out-Null; Start-Sleep -Seconds 3
        $wm = (Sh 'wm size') -split "`n" | Select-Object -Last 1
        $dn = (Sh 'wm density') -split "`n" | Select-Object -Last 1
        if ($wm -match '(\d+)x(\d+)' -and $dn -match '(\d+)') {
            $wm -match '(\d+)x(\d+)' | Out-Null; $w = [int]$Matches[1]; $h = [int]$Matches[2]
            $dn -match '(\d+)' | Out-Null; $d = [int]$Matches[1] / 160.0
            $bub = @((Json "ui $insp").nodes | Where-Object { $_.clickable -and ($_.r - $_.l) -le 60 * $d -and ($_.b - $_.t) -le 60 * $d }) | Select-Object -First 1
            $bubXY = if ($bub) { "$([int](($bub.l + $bub.r) / 2)) $([int](($bub.t + $bub.b) / 2))" } else { "{0} {1}" -f ($w - [int](28 * $d)), ([int]($h / 3) + [int](28 * $d)) }
            Sh "input tap $bubXY" | Out-Null; Start-Sleep -Seconds 2
            # Red: aviso de red nativa.
            if (TapInsp 'Abrir la pesta.a Red') {
                Start-Sleep -Seconds 3; Shot 'demo4-red-aviso.png'
                $res['Burbuja: Red muestra el aviso de red nativa (demo4-red-aviso.png)'] = [bool](FindInsp 'cronet|nativ')
            } else { $warn['Burbuja: no se halló la pestaña Red (sin captura demo4-red-aviso.png)'] = $false }
            # Interfaz: instantánea y visor.
            if (TapInsp 'Abrir la pesta.a Interfaz') {
                Start-Sleep -Seconds 2
                if (TapInsp 'Tomar una instant') {
                    Start-Sleep -Seconds 6
                    if (TapInsp 'Instant.nea \d+\. Toca para abrirla') { Start-Sleep -Seconds 3; Shot 'demo4-visor-instantanea.png'; $res['Burbuja: visor de instantánea abierto (demo4-visor-instantanea.png)'] = [bool](FindInsp '^Volver$') }
                    else { $warn['Burbuja: la instantánea no salió en la lista (sin demo4-visor-instantanea.png)'] = $false }
                } else { $warn['Burbuja: no se halló el botón Instantánea'] = $false }
            }
            # Traza: búsqueda en la sesión y Seguir objeto.
            if ((TapInsp 'Abrir la pesta.a Traza') -or [bool](FindInsp 'Pesta.a Traza, abierta')) {
                Start-Sleep -Seconds 2
                $c = FindInsp 'Buscar clase o m.todo'
                if ($c) {
                    Sh "input tap $c" | Out-Null; Start-Sleep -Milliseconds 500
                    Sh 'input text Steps' | Out-Null; Sh 'input keyevent 66' | Out-Null; Start-Sleep -Seconds 4
                    Shot 'demo4-busqueda.png'
                    $res['Burbuja: búsqueda "Steps" con resultados (demo4-busqueda.png)'] = [bool](FindInsp 'Steps')
                    $row = FindInsp '<-.*Steps\.(parse|transform)'   # el retorno trae el objeto Token@hash; la entrada solo el String
                    if ($row) {
                        Sh "input tap $row" | Out-Null; Start-Sleep -Seconds 2
                        if (TapInsp '@[0-9a-f]{3,}') { Start-Sleep -Seconds 4; Shot 'demo4-seguir-objeto.png'; $res['Burbuja: Seguir objeto abierto (demo4-seguir-objeto.png)'] = [bool](FindInsp '^Seguir ') }
                        else {
                            $warn['Burbuja: el detalle no ofreció Clase@hash (sin demo4-seguir-objeto.png)'] = $false
                            Write-Host "(diagnóstico) textos tras tocar la fila: $(@((Json "ui $insp").nodes | Where-Object { $_.text -or $_.desc } | ForEach-Object { "$($_.text)|$($_.desc)@$($_.t)" }) -join ' ; ')"
                        }
                    } else { $warn['Burbuja: no salió una fila Steps.* (sin demo4-seguir-objeto.png)'] = $false }
                } else { $warn['Burbuja: no se halló el campo de búsqueda de la traza (sin demo4-busqueda.png)'] = $false }
            }
            TapInsp '^Cerrar$' | Out-Null; Start-Sleep -Seconds 1
        } else { $warn['No se pudo leer wm size/density: sin capturas'] = $false }

        # ---- 4) sobrecarga con y sin indexador (alternadas) ----
        if ($BenchRuns -gt 0) {
            Write-Host "`n===== 4) Sobrecarga de grabar: con y sin indexador de objetos ====="
            for ($i = 0; $i -lt $BenchRuns; $i++) {
                foreach ($mode in 'con', 'sin') {
                    $ms = BenchRun ($mode -eq 'con')
                    Write-Host "  vuelta $($i + 1) $mode indexador: $ms ms"
                    if ($null -ne $ms) { $bench[$mode] += $ms }
                }
            }
            $mc = Median $bench['con']; $ms0 = Median $bench['sin']
            if ($mc -and $ms0) {
                $pct = [Math]::Round(($mc - $ms0) * 100.0 / $ms0, 1)
                Write-Host "Sobrecarga del indexador: con = $mc ms, sin = $ms0 ms (medianas de $BenchRuns) -> $pct %"
                $res["Sobrecarga del indexador < 30 % (con $mc ms, sin $ms0 ms: $pct %)"] = ($pct -lt 30)
            } else { $res['Sobrecarga: medidas con y sin indexador'] = $false }
            Sh "su 0 rm -f /data/data/$insp/databases/no-obj-index" | Out-Null
            Sh "am force-stop $Pkg; am force-stop $insp" | Out-Null
            Sh "am start -W -n $insp/.MainActivity" | Out-Null
            WaitA11y 40 | Out-Null
        }

        # ---- 5) exportar al cerrar ----
        Write-Host "`n===== 5) Exportar al cerrar la sesión ====="
        $res['Interruptor de exportar activado'] = EnableExport
        $res['Nueva sesión con traza'] = Launch $true
        $files = CloseAndExport
        Write-Host "exportado: $($files -join ', ')"
        $res['am force-stop de la app observada -> .inspector en Documents/AppInspector/<pkg>/'] = ($files.Count -ge 1)
        if ($files.Count -ge 1) {
            Remove-Item $pull -Recurse -Force -ErrorAction SilentlyContinue
            & "$PSScriptRoot\pull-sessions.ps1" -Pkg $Pkg -Out $pull -Serial $Serial | Out-Host
            $res['pull-sessions baja el archivo'] = ($LASTEXITCODE -eq 0)
            $first = @(Get-ChildItem $pull -Filter *.inspector -ErrorAction SilentlyContinue) | Select-Object -First 1
            if ($first) {
                Add-Type -AssemblyName System.IO.Compression.FileSystem
                $z = [IO.Compression.ZipFile]::OpenRead($first.FullName)
                try { $e = $z.GetEntry('manifest.json'); $mf = (New-Object IO.StreamReader($e.Open())).ReadToEnd() } finally { $z.Dispose() }
                Write-Host "manifest.json: $mf"
                $res['manifest.json: "format":1 y "schema">=5'] = ($mf -match '"format"\s*:\s*1\b') -and ($mf -match '"schema"\s*:\s*([5-9]|\d{2,})\b')
            } else { $res['manifest.json: "format":1 y "schema">=5'] = $false }
        }
        $se = @(Json "sessions $Pkg")
        $res["ctl sessions lista las sesiones ($($se.Count))"] = ($se.Count -ge 1)
        $res['Inspector vivo'] = ((Sh "pidof $insp").Trim() -ne '')
    } else {
        # ---- otra app ----
        Write-Host "`n===== Otra app: $Pkg ====="
        $res['Interruptor de exportar activado'] = EnableExport
        $res['app-launch -> started:true'] = Launch $false
        Write-Host 'Esperando 40 s a que la app arranque...'
        Start-Sleep -Seconds 40
        $snap = Json "snapshot $Pkg"
        $cnt = @($snap.nodes).Count
        Write-Host "snapshot: $cnt nodos (truncado: $($snap.truncated))"
        if ($cnt -gt 0) { $res["ctl snapshot con nodos ($cnt)"] = $true }
        else { $warn['ctl snapshot sin nodos (pantalla de carga o sin accesibilidad en esa vista)'] = $false }
        $se = @(Json "sessions $Pkg")
        Write-Host "sessions: $((($se | ConvertTo-Json -Depth 4 -Compress)))"
        $res['ctl sessions responde'] = ($se.Count -ge 1)
        if (@($se | Where-Object { $_.nativeLibs }).Count -eq 0) { $warn['sessions sin nativeLibs (la app no cargó librerías de red nativa en 40 s)'] = $false }
        $res['La app sigue viva'] = ((Sh "pidof $Pkg").Trim() -ne '')
        $res["wrap.$Pkg vacío"] = ((Sh "getprop wrap.$Pkg").Trim() -eq '')
        $files = CloseAndExport
        Write-Host "exportado: $($files -join ', ')"
        $res['Al cerrar la app: exportación presente en Documents/AppInspector/<pkg>/'] = ($files.Count -ge 1)
    }
} catch {
    Write-Host "ERROR: $_"
    $res['Ejecución sin errores'] = $false
} finally {
    try { & $adb -s $Serial shell "su 0 sh -c 'pkill -f [I]nspectorCtl'" 2>&1 | Out-Null } catch { }
    try { $w = (Sh "getprop wrap.$Pkg").Trim(); if ($w) { Sh "su 0 setprop wrap.$Pkg ''" | Out-Null } } catch { }
    try { $res["wrap.$Pkg vacío (final)"] = ((Sh "getprop wrap.$Pkg").Trim() -eq '') } catch { $res["wrap.$Pkg vacío (final)"] = $false }
    try {
        Sh "am force-stop $Pkg" | Out-Null
        foreach ($f in @(ExportFiles)) { Sh "rm -f '/sdcard/Documents/AppInspector/$Pkg/$f'" | Out-Null }   # solo lo creado en esta corrida
        Sh "su 0 rm -f /data/data/$insp/databases/no-obj-index" | Out-Null
        # Ajustes del Inspector como estaban (también deja el exportar apagado).
        Sh "am force-stop $insp" | Out-Null
        if ($dsHad) {
            $uid = (Sh "su 0 stat -c %u /data/data/$insp").Trim()
            Sh "su 0 sh -c 'cp $dsBak $dsFile; chown ${uid}:${uid} $dsFile; restorecon $dsFile'" | Out-Null
        } else { Sh "su 0 rm -f $dsFile" | Out-Null }
        Sh "rm -f $dsBak /data/local/tmp/t9.xml" | Out-Null
    } catch { }
    Remove-Item $pull -Recurse -Force -ErrorAction SilentlyContinue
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

Write-Host "`n===== RESUMEN Fase 4 ($Pkg) ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
foreach ($k in $warn.Keys) { Write-Host ("[AVISO] {0}" -f $k) }
if ($bench['con'].Count -gt 0) { Write-Host "Sobrecarga (ms, 20 000 vueltas de Steps.*): con indexador = $($bench['con'] -join ', '); sin indexador = $($bench['sin'] -join ', ')" }
Write-Host @"

Para mirar la burbuja a mano (en el dispositivo, con $Pkg en primer plano):
  1. Objeto: en Traza toca una fila -> en el detalle toca "Clase@hash" (Seguir objeto: apariciones, pantallas y rol). También
     sale desde Eventos y Red; en apps Compose solo desde traza, eventos o red (no desde Interfaz: Compose no emite marca de toque).
  2. Búsqueda: en Traza escribe en "Buscar clase o método (toda la sesión)"; combina con los chips Hilo y Pantalla.
  3. Red nativa: si la app cargó una librería de red nativa (cronet, okhttp nativo...), la pestaña Red avisa que parte del
     tráfico no se ve.
  4. Interfaz -> "Instantánea": guarda árbol + captura; tócala en la lista para abrir el visor (toca un elemento para ver su detalle).
  5. Apps: el interruptor "Exportar cada sesión a Documents al cerrarla" (apagado por defecto); bájalas con tools\pull-sessions.ps1.
"@
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
