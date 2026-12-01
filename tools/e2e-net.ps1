# E2E Tarea 4 (fase 2): ganchos de red. Mide primero el escenario "net" de la fixture SIN agente (linea base) y despues
# lo corre con el agente (traza apagada) y un cliente `dump --no-trace --bytes` conectado. Comprueba en los HOOK de
# categoria net los valores conocidos de la fixture: HTTP/1.1 (GET /hello + {"msg":"hola-http1"} en tls.read), HTTP/2
# (preface + cuerpo del POST), legacy-ok, WebSocket (frames permessage-deflate inflados: ping-ws / pong-ws), UDP
# (udp-hola en udp.send y udp.recv), net.conn con 127.0.0.1 y tls=true, la marca de truncado a 64 KiB del write() de
# 1 MiB (POST /bigup) y que el escenario con agente tarde < 2x que sin agente (foco de revision 1).
# Uso: tools\e2e-net.ps1 [-Serial <serie>]  (sin -Serial: presta inspector_2 con emu.ps1) [-Build] [-SkipInstall] [-DumpSeconds 60]
param([string]$Serial = '', [switch]$Build, [switch]$SkipInstall, [int]$DumpSeconds = 60)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
# Sin -Serial se pide el emulador inspector_2 (sin ventana) con `emu.ps1 up`, como el demo, y se suelta al final.
$leased = $false
$owner = "e2e-net-$PID"
if (-not $Serial) {
    $o = @(& "$PSScriptRoot\emu.ps1" up -Avd inspector_2 -Owner $owner)
    $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
    if (-not $Serial) { Write-Host "emu.ps1 up no devolvio un serial: $($o -join ' ')"; & "$PSScriptRoot\emu.ps1" down -Avd inspector_2 -Owner $owner | Out-Host; exit 1 }
    $leased = $true
}
$env:ANDROID_SERIAL = $Serial
try {
$res = [ordered]@{}
$appPid = ''

function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }

# Espera en logcat (etiquetas fixture y fixture-net) una linea que case con $pattern; devuelve el log.
function WaitLog([string]$pattern, [int]$seconds) {
    $log = ''
    for ($i = 0; $i -lt $seconds * 2 -and $log -notmatch $pattern; $i++) {
        Start-Sleep -Milliseconds 500
        $log = (& $adb -s $Serial logcat -d -s fixture fixture-net) -join "`n"
    }
    return $log
}

function Times([string]$log) {
    $m = [regex]::Match($log, 'tiempos total-ms=(\d+) big-ms=(\d+)')
    if ($m.Success) { return @([int]$m.Groups[1].Value, [int]$m.Groups[2].Value) }
    return $null
}

# Texto escapado de InspectorCtl (--bytes) -> bytes.
function Unescape([string]$s) {
    $out = New-Object System.Collections.Generic.List[byte]
    for ($i = 0; $i -lt $s.Length; $i++) {
        $c = $s[$i]
        if ($c -ne '\') { $out.Add([byte][char]$c); continue }
        $n = $s[++$i]
        switch -CaseSensitive ($n) {
            'n' { $out.Add(10) } 'r' { $out.Add(13) } 't' { $out.Add(9) }
            'x' { $out.Add([Convert]::ToByte($s.Substring($i + 1, 2), 16)); $i += 2 }
            default { $out.Add([byte][char]$n) }
        }
    }
    return , $out.ToArray()
}

# Primer mensaje de texto WebSocket con RSV1 (permessage-deflate) en los bytes: lo desenmascara e infla.
# Devuelve 'M:<texto>' (enmascarado: cliente -> servidor) o 'U:<texto>' (servidor -> cliente).
function WsFirstText([byte[]]$b) {
    for ($p = 0; $p + 2 -le $b.Length; $p++) {
        if ($b[$p] -ne 0xC1) { continue }  # FIN + RSV1 + texto
        $masked = ($b[$p + 1] -band 0x80) -ne 0
        $len = $b[$p + 1] -band 0x7F
        if ($len -ge 126) { continue }
        $q = $p + 2
        $mask = $null
        if ($masked) { $mask = $b[$q..($q + 3)]; $q += 4 }
        if ($q + $len -gt $b.Length) { continue }
        $pl = New-Object byte[] ($len + 4)
        for ($k = 0; $k -lt $len; $k++) { $pl[$k] = if ($masked) { $b[$q + $k] -bxor $mask[$k % 4] } else { $b[$q + $k] } }
        $pl[$len] = 0; $pl[$len + 1] = 0; $pl[$len + 2] = 0xFF; $pl[$len + 3] = 0xFF
        try {
            $ds = New-Object System.IO.Compression.DeflateStream((New-Object System.IO.MemoryStream(, $pl)), [System.IO.Compression.CompressionMode]::Decompress)
            $sr = New-Object System.IO.StreamReader($ds)
            $t = $sr.ReadToEnd()
            if ($t) { return $(if ($masked) { 'M:' } else { 'U:' }) + $t }
        } catch { }
    }
    return ''
}

if ($Build) {
    try {
        & "$root\gradlew.bat" -p $root :app:assembleDebug :fixture:assembleRelease --console=plain | Out-Null
        $res['Compilar :app debug + fixture release'] = ($LASTEXITCODE -eq 0)
    } catch { $res['Compilar :app debug + fixture release'] = $false; Write-Host $_ }
}

if (-not $SkipInstall) {
    try {
        & $adb -s $Serial install -r "$root\app\build\outputs\apk\debug\app-debug.apk" | Out-Null
        $ok1 = ($LASTEXITCODE -eq 0)
        & $adb -s $Serial install -r "$root\fixture\build\outputs\apk\release\fixture-release.apk" | Out-Null
        $res['Instalar inspector debug y fixture release'] = ($ok1 -and $LASTEXITCODE -eq 0)
    } catch { $res['Instalar inspector debug y fixture release'] = $false; Write-Host $_ }
}

try {
    $uid = (Sh "su 0 stat -c %u /data/data/$insp").Trim()
    if ($uid -notmatch '^\d+$') { throw "uid inesperado: $uid" }
    $cur = Sh "su 0 cat $allow"
    $lines = @($cur -split "`r?`n" | Where-Object { $_.Trim() -ne '' -and $_ -notmatch 'No such file' })
    if ($lines -notcontains $pkg) { $lines += $pkg }
    $tmp = "$env:TEMP\enabled-apps-$Serial.txt"
    [IO.File]::WriteAllText($tmp, (($lines -join "`n") + "`n"))
    & $adb -s $Serial push $tmp /data/local/tmp/enabled-apps.txt | Out-Null
    Sh "su 0 mkdir -p /data/data/$insp/files; su 0 cp /data/local/tmp/enabled-apps.txt $allow; su 0 chown ${uid}:${uid} /data/data/$insp/files $allow; su 0 restorecon -R /data/data/$insp/files" | Out-Null
    $res['Allowlist con la fixture'] = ((Sh "su 0 cat $allow") -split "`r?`n" -contains $pkg)
} catch { $res['Allowlist con la fixture'] = $false; Write-Host $_ }

try {
    & "$PSScriptRoot\start-daemon.ps1" -Serial $Serial -Force
    $res['inspectord reiniciado'] = ($LASTEXITCODE -eq 0)
} catch { $res['inspectord reiniciado'] = $false; Write-Host $_ }

# 1) Linea base sin agente: am start directo (sin wrap) con el escenario net.
$base = $null
try {
    Sh "am force-stop $pkg" | Out-Null
    & $adb -s $Serial logcat -c | Out-Null
    Sh "am start -n $pkg/.MainActivity --es scenario net" | Out-Null
    $log0 = WaitLog 'scenario-done net' 120
    $base = Times $log0
    Write-Host "sin agente: total-ms=$($base[0]) big-ms=$($base[1])"
    $res['Sin agente: escenario net completo (bigup 1 MiB = 200)'] = ($null -ne $base -and $log0 -match [regex]::Escape('bigup=HTTP/1.1 200 OK bigup=1048576'))
} catch { $res['Sin agente: escenario net completo (bigup 1 MiB = 200)'] = $false; Write-Host $_ }

# 2) Con agente (traza apagada): launch, cliente conectado sin START y el escenario por onNewIntent.
try {
    Sh "am force-stop $pkg" | Out-Null
    & $adb -s $Serial logcat -c | Out-Null
    $out = (& "$PSScriptRoot\ctl.ps1" launch $pkg) -join "`n"   # sin --trace
    Write-Host "ctl launch -> $out"
    if ($out -match '^ok (\d+)') { $appPid = $Matches[1] }
    $res['launch con agente (traza apagada) -> ok <pid>'] = ($appPid -ne '')
} catch { $res['launch con agente (traza apagada) -> ok <pid>'] = $false; Write-Host $_ }
$null = WaitLog 'result=' 60

$dump = ''
$withAgent = $null
$log1 = ''
if ($appPid) {
    try {
        $f = "$env:TEMP\e2e-net-$Serial.txt"
        $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + "dump $appPid $DumpSeconds --no-trace --bytes"
        $p = Start-Process -FilePath $adb -ArgumentList "-s $Serial shell `"su 0 sh -c '$inner'`"" -RedirectStandardOutput $f -NoNewWindow -PassThru
        Start-Sleep -Seconds 3
        # FLAG_ACTIVITY_SINGLE_TOP: el Intent nuevo llega por onNewIntent (sin el flag solo se trae la tarea al frente
        # y el escenario no corre).
        Sh "am start -f 0x20000000 -n $pkg/.MainActivity --es scenario net" | Out-Null
        $log1 = WaitLog 'scenario-done net' ($DumpSeconds - 5)
        $withAgent = Times $log1
        if (-not $p.WaitForExit(($DumpSeconds + 30) * 1000)) { $p.Kill() }
        $dump = [IO.File]::ReadAllText($f, [Text.Encoding]::UTF8)
        $kb = [int]($dump.Length / 1024)
        Write-Host "--- dump: $kb KiB; HOOK_DEF y net.conn ---"
        $dump -split "`r?`n" | Where-Object { $_ -match '^HOOK_DEF \d+ \[net\]' -or $_ -match '^HOOK [-<>]+ net\.conn ' } | ForEach-Object { Write-Host $_ }
        Write-Host '-----------------------'
    } catch { Write-Host $_ }
}
if ($withAgent) { Write-Host "con agente: total-ms=$($withAgent[0]) big-ms=$($withAgent[1])" }
@($dump -split "`r?`n" | Where-Object { $_ -match '^DROPPED ' } | Select-Object -Last 1) | ForEach-Object { Write-Host "(agente) $_" }
$res['Con agente: la fixture completa el escenario (hello, bigup)'] = ($log1 -match [regex]::Escape('hello={"msg":"hola-http1"}') -and
    $log1 -match [regex]::Escape('bigup=HTTP/1.1 200 OK bigup=1048576') -and $log1 -match 'scenario-done net')

$hl = @($dump -split "`r?`n" | Where-Object { $_ -match '^HOOK [-<>]+ ' })
function Lines([string]$dir, [string]$name) { return @($hl | Where-Object { $_.StartsWith("HOOK $dir $name ") }) }
function Has([string[]]$ls, [string]$text) { return @($ls | Where-Object { $_ -and $_.Contains($text) }).Count -gt 0 }

$tlsW = Lines '->' 'tls.write'
$tlsR = Lines '<-' 'tls.read'
foreach ($n in 'net.conn', 'tls.read', 'tls.write', 'tcp.read', 'tcp.write', 'udp.send', 'udp.recv', 'engine.wrap', 'engine.unwrap') {
    $res["HOOK_DEF [net] $n"] = ($dump -match "(?m)^HOOK_DEF \d+ \[net\] $([regex]::Escape($n))\r?$")
}
$res['Ningun gancho de red de la plataforma "(no disponible)"'] = -not ($dump -match '\[net\] \(no disponible\) ')
$res['tls.write (entrada) con "GET /hello HTTP/1.1"'] = Has $tlsW 'GET /hello HTTP/1.1'
$res['tls.read (retorno) con {"msg":"hola-http1"}'] = Has $tlsR '{\"msg\":\"hola-http1\"}'
$res['HTTP/2: tls.write con el preface PRI * HTTP/2.0'] = Has $tlsW 'PRI * HTTP/2.0'
$res['HTTP/2: tls.write con el cuerpo {"n":42}'] = Has $tlsW '{\"n\":42}'
$res['HttpURLConnection: tls.read con legacy-ok'] = Has $tlsR 'legacy-ok'
$res['/big: tls.read con el cuerpo 0123456789abcdef'] = Has $tlsR '0123456789abcdef0123456789abcdef'

# n = 65536 (tope) o menos si el agente lo recorto para que entrara en el ring ("degradar en vez de descartar"); siempre
# con trunc=1, el largo original (> 1 MiB) y la linea de peticion.
$trunc = @($tlsW | Where-Object { $_.Contains('POST /bigup HTTP/1.1') -and $_ -match 'bytes\[(\d+)\] n=(\d+) trunc=1 ' -and
    [int]$Matches[2] -le 65536 -and [long]$Matches[1] -gt 1048576 })
if ($trunc.Count -ge 1) { Write-Host ("bigup: " + [regex]::Match($trunc[0], 'bytes\[\d+\] n=\d+ trunc=1').Value) }
$res['Truncado: tls.write de 1 MiB (POST /bigup) -> n<=65536 trunc=1, largo original > 1 MiB'] = ($trunc.Count -ge 1)
$res['Ningun BYTES de mas de 65536'] = -not ($dump -match 'n=(6553[7-9]|655[4-9]\d|65[6-9]\d\d|6[6-9]\d{3}|[7-9]\d{4}|\d{6,}) trunc=')

$conns = @($hl | Where-Object { $_ -match '^HOOK [-<>]+ net\.conn ' })
$res['net.conn con "127.0.0.1", 9443 y tls=true'] = Has $conns '"127.0.0.1", 9443, true'
$res['net.conn de UDP (127.0.0.1:9999, tls=false)'] = Has $conns '"127.0.0.1", 9999, false'
# Lectura y escritura del mismo socket SSL comparten objId (ID_FIELD this$0).
$wObj = @($tlsW | Where-Object { $_.Contains('GET /hello HTTP/1.1') } | ForEach-Object { [regex]::Match($_, 'obj=(\w+)').Groups[1].Value })
$rObj = @($tlsR | Where-Object { $_.Contains('hola-http1') } | ForEach-Object { [regex]::Match($_, 'obj=(\w+)').Groups[1].Value })
$res['GET /hello y su respuesta en el mismo objId (conexion)'] = (@($wObj | Where-Object { $rObj -contains $_ }).Count -ge 1)
$res['net.conn anunciado para ese objId'] = (@($wObj | Where-Object { $o = $_; Has $conns "obj=$o " }).Count -ge 1)

$udpS = Lines '->' 'udp.send'
$udpR = Lines '<-' 'udp.recv'
$res['udp.send con udp-hola'] = Has $udpS 'udp-hola'
$res['udp.recv con udp-hola'] = Has $udpR 'udp-hola'

# WebSocket: el cliente manda ping-ws enmascarado+deflate y el servidor pong-ws deflate. Cliente y servidor viven en la
# fixture: cada mensaje aparece en un tls.write (quien lo manda) y en un tls.read (quien lo recibe).
function WsTexts([string[]]$ls) {
    $set = @()
    foreach ($l in $ls) {
        $m = [regex]::Match($l, 'trunc=\d "(.*)"$')
        if (-not $m.Success -or $l.Length -gt 4096) { continue }
        $t = WsFirstText (Unescape $m.Groups[1].Value)
        if ($t) { $set += $t }
    }
    return $set
}
$wsW = @(WsTexts $tlsW)
$wsR = @(WsTexts $tlsR)
Write-Host "WebSocket inflado: tls.write=[$($wsW -join ', ')] tls.read=[$($wsR -join ', ')]"
$res['WebSocket: tls.write con el upgrade (Upgrade: websocket)'] = Has $tlsW 'Upgrade: websocket'
$res['WebSocket: ping-ws (enmascarado, deflate) en tls.write y tls.read'] = ($wsW -contains 'M:ping-ws' -and $wsR -contains 'M:ping-ws')
$res['WebSocket: pong-ws (deflate) en tls.write y tls.read'] = ($wsW -contains 'U:pong-ws' -and $wsR -contains 'U:pong-ws')

if ($base -and $withAgent) {
    $ratio = [math]::Round($withAgent[0] / [math]::Max(1, $base[0]), 2)
    Write-Host "Sobrecosto: total $($base[0]) -> $($withAgent[0]) ms (x$ratio); /big $($base[1]) -> $($withAgent[1]) ms"
    $res['Foco 1: escenario con agente < 2x sin agente'] = ($withAgent[0] -lt 2 * $base[0])
} else {
    $res['Foco 1: escenario con agente < 2x sin agente'] = $false
}

try {
    $w = (Sh "getprop wrap.$pkg").Trim()
    $res["wrap.$pkg vacio"] = ($w -eq '')
} catch { $res["wrap.$pkg vacio"] = $false }

try {
    $alive = (Sh "pidof $pkg").Trim()
    $res['Fixture sigue viva (mismo pid)'] = ($appPid -ne '' -and ($alive -split '\s+') -contains $appPid)
} catch { $res['Fixture sigue viva (mismo pid)'] = $false }

try {
    $all = (& $adb -s $Serial logcat -d) -join "`n"
    $fatal = ($all -match "Process: $([regex]::Escape($pkg)), PID: $appPid\b") -or ($all -match "Fatal signal .* pid $appPid \(")
    $res['Sin FATAL EXCEPTION ni Fatal signal del pid'] = ($appPid -ne '' -and -not $fatal)
    $res['Sin scenario-error'] = -not ($all -match 'scenario-error')
} catch { $res['Sin FATAL EXCEPTION ni Fatal signal del pid'] = $false }

} finally { if ($leased) { & "$PSScriptRoot\emu.ps1" down -Avd inspector_2 -Owner $owner | Out-Host } }
Write-Host "`n===== RESUMEN e2e-net ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
