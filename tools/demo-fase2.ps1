# Demo de la fase 2 (red y eventos): lanza una app con el agente, conecta `InspectorCtl dump --net` y muestra en
# texto las peticiones/mensajes decodificados (HTTP/1.1, HTTP/2, WebSocket, UDP, crudo, con host:puerto) y los eventos
# (prefs, SQL, log, intents, cripto, carga dinamica, excepciones). Resume OK/FAIL en espanol.
#
# Uso: tools\demo-fase2.ps1 -Pkg <paquete> [-Scenario net|events|all] [-Serial <serie>] [-Seconds 30] [-Build] [-KeepDevice] [-Headers]
#   -Pkg       com.lordmacu.fixture (por defecto): dispara el escenario y comprueba los valores conocidos.
#              Cualquier otro paquete: solo muestra lo que se ve (y comprueba que hubo trafico de red).
#   -Serial    dispositivo ya encendido. Sin -Serial se pide el emulador kino_phone (con ventana) con `emu.ps1 up`
#              y al final se suelta el prestamo (`emu.ps1 down`) salvo que se pase -KeepDevice.
#   -Build     compila antes :app:assembleDebug y :fixture:assembleRelease.
#   -Expect    texto que debe verse en una linea [red] (p. ej. raw.githubusercontent.com) para paquetes que no son la fixture.
#              Con -Headers tambien casa con las cabeceras (p. ej. -Expect 'content-type: application/json').
#   -Headers   pasa --headers al dump: bajo cada intercambio HTTP sus cabeceras ('    > ' pedido, '    < ' respuesta).
param(
    [string]$Pkg = 'com.lordmacu.fixture',
    [ValidateSet('net', 'events', 'all')][string]$Scenario = 'all',
    [string]$Serial = '',
    [int]$Seconds = 40,
    [switch]$Build,
    [switch]$KeepDevice,
    [string]$Expect = '',
    [switch]$Headers,
    [switch]$Crudo   # depuracion: en vez de --net usa --bytes (lineas HOOK crudas) y no comprueba nada
)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$insp = 'com.lordmacu.inspector'
$a11y = "$insp/$insp.service.ForegroundWatcher"
$allow = "/data/data/$insp/files/enabled-apps.txt"
$fixture = 'com.lordmacu.fixture'
$isFixture = ($Pkg -eq $fixture)
$res = [ordered]@{}
$warn = [ordered]@{}
$appPid = ''
$p = $null
$prevSerial = $env:ANDROID_SERIAL   # se restaura al final: no dejar la consola apuntando a un emulador apagado
$leased = $false
$dumpFile = "$env:TEMP\demo-fase2-dump.txt"

if ($Pkg -notmatch '^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$') { Write-Host "Paquete invalido: $Pkg"; exit 1 }

function Sh([string]$cmd) { return ((& $adb -s $script:Serial shell $cmd) -join "`n") }

try {
    # ---- dispositivo ----
    if (-not $Serial) {
        $o = @(& "$PSScriptRoot\emu.ps1" up -Avd kino_phone -Owner demo-fase2)
        $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
        if (-not $Serial) { throw "emu.ps1 up no devolvio un serial: $($o -join ' ')" }
        $leased = $true
    }
    $env:ANDROID_SERIAL = $Serial
    Write-Host "Dispositivo: $Serial"

    # ---- compilar / instalar ----
    $inspApk = "$root\app\build\outputs\apk\debug\app-debug.apk"
    $fxApk = "$root\fixture\build\outputs\apk\release\fixture-release.apk"
    if ($Build) {
        & "$root\gradlew.bat" -p $root :app:assembleDebug :fixture:assembleRelease --console=plain | Out-Null
        $res['Compilar Inspector y fixture'] = ($LASTEXITCODE -eq 0)
    }
    if (Test-Path $inspApk) {
        & $adb -s $Serial install -r $inspApk | Out-Null   # siempre: el daemon debe correr el mismo codigo que este arbol
        $res['Instalar el Inspector'] = ($LASTEXITCODE -eq 0)
    } else { $res['Instalar el Inspector'] = $false; Write-Host "No existe $inspApk (usa -Build)" }
    if ($isFixture) {
        if ($Build -or -not ((Sh "pm path $fixture") -match 'package:')) {
            if (Test-Path $fxApk) { & $adb -s $Serial install -r $fxApk | Out-Null }
        }
    }
    $res["App $Pkg instalada"] = ((Sh "pm path $Pkg") -match 'package:')
    if (-not $res["App $Pkg instalada"]) { throw "$Pkg no esta instalada en $Serial" }

    # ---- permisos (para ver la burbuja), allowlist y daemon ----
    Sh "appops set $insp SYSTEM_ALERT_WINDOW allow" | Out-Null
    Sh "pm grant $insp android.permission.POST_NOTIFICATIONS" | Out-Null
    $cur = (Sh 'settings get secure enabled_accessibility_services').Trim()
    $list = @($cur -split ':' | Where-Object { $_ -and $_ -ne 'null' -and $_ -ne $a11y }) + $a11y
    Sh ("settings put secure enabled_accessibility_services " + ($list -join ':')) | Out-Null
    Sh 'settings put secure accessibility_enabled 1' | Out-Null

    & "$PSScriptRoot\start-daemon.ps1" -Serial $Serial -Force | Out-Null
    $res['inspectord en ejecucion'] = ($LASTEXITCODE -eq 0)

    $uid = (Sh "su 0 stat -c %u /data/data/$insp").Trim()
    if ($uid -notmatch '^\d+$') { throw "uid inesperado: $uid" }
    $lines = @((Sh "su 0 cat $allow") -split "`r?`n" | Where-Object { $_.Trim() -ne '' -and $_ -notmatch 'No such file' })
    if ($lines -notcontains $Pkg) { $lines += $Pkg }
    $tmp = "$env:TEMP\enabled-apps-$Serial.txt"
    [IO.File]::WriteAllText($tmp, (($lines -join "`n") + "`n"))
    & $adb -s $Serial push $tmp /data/local/tmp/enabled-apps.txt | Out-Null
    Sh "su 0 mkdir -p /data/data/$insp/files; su 0 cp /data/local/tmp/enabled-apps.txt $allow; su 0 chown ${uid}:${uid} /data/data/$insp/files $allow; su 0 restorecon -R /data/data/$insp/files" | Out-Null
    $res["$Pkg habilitada (lista de apps del Inspector)"] = ((Sh "su 0 cat $allow") -split "`r?`n" -contains $Pkg)

    # ---- lanzar con agente (exc=2: tambien donde se atrapan las excepciones, para la fixture) ----
    $env:ANDROID_SERIAL = $Serial
    Sh "am force-stop $Pkg" | Out-Null
    & $adb -s $Serial logcat -c | Out-Null
    $launchArgs = @('launch', $Pkg)
    if ($isFixture) { $launchArgs += @('--exc', '2') }
    $out = (& "$PSScriptRoot\ctl.ps1" @launchArgs) -join "`n"
    Write-Host "ctl launch -> $out"
    if ($out -match '^ok (\d+)') { $appPid = $Matches[1] }
    $res['Lanzar con agente -> ok <pid>'] = ($appPid -ne '')
    if (-not $appPid) { throw 'no se pudo lanzar la app con el agente' }

    if ($isFixture) {
        # En modo wrap el arranque tarda ~30 s: se espera a que la fixture termine de iniciar antes de conectar el cliente.
        $up = $false
        for ($i = 0; $i -lt 180 -and -not $up; $i++) {
            Start-Sleep -Milliseconds 500
            $up = ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") -match 'result='
        }
        Write-Host "La fixture arranco: $up"
    }

    # ---- dump --net en segundo plano; el escenario se dispara con el cliente ya conectado ----
    # La ventana del dump cuenta desde que arranca: espera del backlog (hasta 60 s) + $Seconds para el escenario/la app.
    $dumpSecs = if ($isFixture) { 60 + $Seconds } else { $Seconds }
    $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + "dump $appPid $dumpSecs --no-trace " + $(if ($Crudo) { '--bytes' } elseif ($Headers) { '--net --headers' } else { '--net' })
    $dumpStart = Get-Date
    $p = Start-Process -FilePath $adb -ArgumentList "-s $Serial shell `"su 0 sh -c '$inner'`"" -RedirectStandardOutput $dumpFile -NoNewWindow -PassThru
    if ($isFixture) {
        # Espera a que el cliente termine de vaciar el backlog de arranque (la salida deja de crecer 3 s seguidos):
        # si el escenario corre mientras se vacia, los ganchos en vivo compiten con el backlog y pueden descartarse.
        $prev = -1; $still = 0
        for ($i = 0; $i -lt 60 -and $still -lt 3; $i++) {
            Start-Sleep -Seconds 1
            $sz = if (Test-Path $dumpFile) { (Get-Item $dumpFile).Length } else { 0 }
            if ($sz -gt 0 -and $sz -eq $prev) { $still++ } else { $still = 0 }
            $prev = $sz
        }
        # SINGLE_TOP: el Intent nuevo entra por onNewIntent y corre el escenario.
        Sh "am start -f 0x20000000 -n $Pkg/.MainActivity --es scenario $Scenario" | Out-Null
        $done = $false
        # Plazo absoluto: el dump se cierra a los $dumpSecs s de su arranque (se deja un margen de 8 s).
        while (-not $done -and ((Get-Date) - $dumpStart).TotalSeconds -lt ($dumpSecs - 8)) {
            Start-Sleep -Milliseconds 500
            $done = ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") -match "scenario-done $Scenario"
        }
        $res["La fixture termino el escenario $Scenario"] = $done
    } else {
        Write-Host "Mostrando $Seconds s de lo que hace $Pkg (usala en el emulador para generar trafico)..."
    }
    if (-not $p.WaitForExit(($dumpSecs + 40) * 1000)) { $p.Kill() }
    $dump = [IO.File]::ReadAllText($dumpFile, [Text.Encoding]::UTF8)
    $all = @($dump -split "`r?`n" | Where-Object { $_.Trim() -ne '' })
    # Las cabeceras de --headers ('    > ' / '    < ') son parte de la red.
    $red = @($all | Where-Object { $_ -match '^(\[red\] |    [<>] )' })
    $ev = @($all | Where-Object { $_ -notmatch '^(\[red\] |    [<>] )' })

    Write-Host "`n===== RED ($($red.Count) lineas) ====="
    $red | Select-Object -First 80 | ForEach-Object { Write-Host $_ }
    if ($red.Count -gt 80) { Write-Host "... ($($red.Count - 80) mas)" }
    Write-Host "`n===== EVENTOS ($($ev.Count) lineas; salida completa en $dumpFile) ====="
    $ev | ForEach-Object { if ($_ -match '^\[(\w+)\]') { $Matches[1] } } | Group-Object | Sort-Object Count -Descending |
        ForEach-Object { Write-Host ("  {0,-10} {1}" -f $_.Name, $_.Count) }
    Write-Host "(ultimos 40)"
    $ev | Select-Object -Last 40 | ForEach-Object { Write-Host $_ }

    function RedHas([string]$pattern) { return @($red | Where-Object { $_ -match $pattern }).Count -ge 1 }
    function EvHas([string]$pattern) { return @($ev | Where-Object { $_ -match $pattern }).Count -ge 1 }

    if ($isFixture) {
        if ($Scenario -in 'net', 'all') {
            $res['Red: GET /hello HTTP/1.1 -> 200 con {"msg":"hola-http1"} (TLS, 127.0.0.1:9443)'] =
                (RedHas '^\[red\] GET https://127\.0\.0\.1:9443/hello .*→ 200 .*HTTP/1\.1 TLS 127\.0\.0\.1:9443.*hola-http1')
            $res['Red: POST /echo HTTP/2 -> respuesta gzip descomprimida {"echo":42}'] =
                (RedHas '^\[red\] POST https://127\.0\.0\.1:9443/echo .*→ 200 .*HTTP/2 TLS.*respuesta: .*\{"echo":42\}')
            $res['Red: POST /echo con el pedido {"n":42} completo (HEADERS+DATA reordenados por ts)'] =
                (RedHas '^\[red\] POST https://127\.0\.0\.1:9443/echo .*pedido: .*\{"n":42\}')
            $res['Red: HttpURLConnection GET /legacy -> legacy-ok'] = (RedHas '/legacy .*→ 200 .*legacy-ok')
            # Ktor CIO cifra por su cuenta (no usa SSLEngine): el cliente solo se ve como "cifrado"; el texto se ve en el lado
            # servidor, decodificado con el rol de servidor (la peticion llega entrante).
            $res['Red: Ktor CIO (NIO) GET /nio -> nio-ok (visto en el servidor de la fixture; el cliente va cifrado)'] =
                ((RedHas '^\[red\] GET https://127\.0\.0\.1:9443/nio → 200 .*nio-ok') -and (RedHas '^\[red\] cifrado 127\.0\.0\.1:9443 '))
            $res['Red: WebSocket 101 + ping-ws saliente + pong-ws entrante (permessage-deflate)'] =
                ((RedHas '/ws .*→ 101 .*WebSocket') -and (RedHas '^\[red\] WebSocket saliente texto .*"ping-ws"') -and (RedHas '^\[red\] WebSocket entrante texto .*"pong-ws"'))
            $res['Red: UDP crudo udp-hola (saliente y entrante)'] =
                ((RedHas '^\[red\] crudo saliente .*127\.0\.0\.1:9999.*"udp-hola"') -and (RedHas '^\[red\] crudo entrante .*"udp-hola"'))
            # Foco de revision 1: el write() de 1 MiB de la subida se recorta a 64 KiB (TRUNCADO) y la descarga llega entera.
            $res['Red: POST /bigup recortado a 64 KiB con marca (TRUNCADO)'] =
                (RedHas '^\[red\] POST https://127\.0\.0\.1:9443/bigup .*TRUNCADO')
            $res['Red: GET /big -> 200 con 1048576 B (descarga completa)'] =
                (RedHas '^\[red\] GET https://127\.0\.0\.1:9443/big → 200 \(1048576 B')
            if ($Headers) {
                $res['Red --headers: cabecera Host del pedido HTTP/1.1 (    > Host: 127.0.0.1:9443)'] = (RedHas '^    > Host: 127\.0\.0\.1:9443$')
                $res['Red --headers: pseudo-cabeceras HTTP/2 (    > :method: POST y     < :status: 200)'] =
                    ((RedHas '^    > :method: POST$') -and (RedHas '^    < :status: 200$'))
            }
            $res['Red: host:puerto en la conexion (net.conn 127.0.0.1:9443 TLS)'] = (RedHas '^\[red\] conexión #\w+ → 127\.0\.0\.1:9443 TLS')
        }
        if ($Scenario -in 'events', 'all') {
            $res['Evento: prefs.put clave=valor (fx.xml)'] = (EvHas '^\[prefs\] prefs\.put clave=valor \(fx\.xml\)')
            $res['Evento: SQL INSERT INTO t VALUES(?) con [7], ms y ok'] = (EvHas '^\[sql\] sql\.exec INSERT INTO t VALUES\(\?\) \[7\] [\d.]+ ms ok')
            $res['Evento: SQL que lanza (<?> lanzo excepcion)'] = (EvHas '^\[sql\] sql\.exec INSERT INTO no_existe VALUES\(1\) <\?> lanzó excepción')
            $res['Evento: log fixture-ev "log-hola"'] = (EvHas '^\[log\] .*"fixture-ev" "log-hola"')
            $res['Evento: cripto AES/GCM/NoPadding'] = (EvHas '^\[crypto\] crypto\.init .*"AES/GCM/NoPadding"')
            $res['Evento: intent PING (extras k=v, n=3)'] = (EvHas '^\[intent\] intent\.start .*com\.lordmacu\.fixture\.PING.*k=v, n=3')
            $res['Evento: carga dinamica dex.load (base.apk)'] = (EvHas '^\[dex\] dex\.load .*base\.apk')
            $res['Evento: excepcion lanzada ev-boom'] = (EvHas '^\[exception\] exception\.throw .*IllegalArgumentException.* "ev-boom"')
            $res['Evento: excepcion atrapada ev-boom (exc=2)'] = (EvHas '^\[exception\] exception\.catch .*IllegalArgumentException.* "ev-boom"')
        }
    } else {
        if ($red.Count -gt 0) { $res['Se vio trafico de red decodificado (lineas [red])'] = $true }
        else { $warn['Sin trafico de red en la ventana: usa la app en el emulador mientras corre el demo (o sube -Seconds)'] = $false }
        if ($Expect) { $res["Red: se ve '$Expect'"] = (RedHas ([regex]::Escape($Expect))) }
    }

    if ($Crudo) { Write-Host "Volcado crudo en $dumpFile"; return }
    $res['La app sigue viva (mismo pid)'] = (((Sh "pidof $Pkg").Trim() -split '\s+') -contains $appPid)
    $logAll = (& $adb -s $Serial logcat -d) -join "`n"
    $fatal = ($logAll -match "Process: $([regex]::Escape($Pkg)), PID: $appPid\b") -or ($logAll -match "Fatal signal .* pid $appPid \(")
    $res['Sin FATAL EXCEPTION ni Fatal signal del pid'] = -not $fatal
} catch {
    Write-Host "ERROR: $_"
    $res['Ejecucion sin errores'] = $false
} finally {
    if ($p -and -not $p.HasExited) { try { $p.Kill() } catch { } }   # Ctrl+C: no dejar el volcado colgado
    try { & $adb -s $Serial shell "su 0 sh -c 'pkill -f [I]nspectorCtl'" 2>&1 | Out-Null } catch { }
    # Sin propiedades wrap.* colgadas.
    try { $w = (Sh "getprop wrap.$Pkg").Trim(); if ($w) { Sh "su 0 setprop wrap.$Pkg ''" | Out-Null } } catch { }
    try { $res["wrap.$Pkg vacio"] = ((Sh "getprop wrap.$Pkg").Trim() -eq '') } catch { $res["wrap.$Pkg vacio"] = $false }
    $env:ANDROID_SERIAL = $prevSerial
    if ($leased -and -not $KeepDevice) { & "$PSScriptRoot\emu.ps1" down -Avd kino_phone -Owner demo-fase2 | Out-Host }
}

Write-Host "`n===== RESUMEN Fase 2 ($Pkg) ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
Write-Host "`nNota: $Pkg queda habilitada en el Inspector (enabled-apps.txt) y la app sigue viva con el agente cargado (wrap.* ya esta limpio)."
foreach ($k in $warn.Keys) { Write-Host ("[{0}] {1}" -f $(if ($warn[$k]) { 'OK  ' } else { 'AVISO' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
