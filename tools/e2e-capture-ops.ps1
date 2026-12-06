# E2E tanda 2 C: capture-ops (#9) y call --observe (#12) con el escenario crypto-ops (Firma.kt: HmacSHA256 clave fija + SHA-256).
#  (1) arma Mac.{init,update,doFinal} y MessageDigest.digest (depth 2), corre crypto-ops (2 hilos a la vez) y capture-ops --bytes:
#      3 operaciones; el HMAC/SHA-256 recalculado aqui (System.Security.Cryptography) coincide con output y la clave sale de init (depth 2 alcanza).
#  (2) call Firma.hmac ["abc"] SIN --observe: 0 capturas nuevas (I6 intacto).  (3) con --observe: capturas con el HMAC esperado, del hilo inspector-call
#      (filtered:true).  (4) con --on-main: tid = pid.  (5) con un breakpoint en Mac.doFinal + --observe: la llamada no se aparca y termina a tiempo.
# Uso: tools\e2e-capture-ops.ps1 [-Serial <serie>] [-Build] [-KeepDevice]   (SOLO emulador)
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$insp = 'com.lordmacu.inspector'
$pkg = 'com.lordmacu.fixture'
$owner = "e2e-capops-$PID"
$res = [ordered]@{}
$leased = $false
$a11yPrev = $null
$script:Serial = $Serial
$key = [Text.Encoding]::UTF8.GetBytes('fx-clave-hmac-2026')

function Sh([string]$cmd) { return ((& $adb -s $script:Serial shell $cmd) -join "`n") }
function Ctl([string[]]$parts) { return ((& "$PSScriptRoot\ctl.ps1" @parts) -join "`n") }
function Show([string]$label, [string]$out) { Write-Host ("ctl $label -> " + $out.Substring(0, [Math]::Min(1200, $out.Length))); return $out }
function Json([string]$s) { try { $s | ConvertFrom-Json } catch { $null } }
function WaitLog([string]$pattern, [int]$secs) {
    $end = (Get-Date).AddSeconds($secs)
    while ((Get-Date) -lt $end) {
        if ((((& $adb -s $script:Serial logcat -d -s fixture:I) -join "`n")) -match $pattern) { return $true }
        Start-Sleep -Milliseconds 500
    }
    return $false
}
function WaitLive([int]$secs = 40) {
    for ($t = 0; $t -lt $secs; $t++) {
        $a = @((Json (Ctl @('apps'))).apps) | Where-Object { $_.pkg -eq $pkg } | Select-Object -First 1
        if ($null -ne $a -and $a.live) { return $true }
        Start-Sleep -Seconds 1
    }
    return $false
}
function WaitA11y([int]$secs = 40) {
    for ($t = 0; $t -lt $secs; $t++) { if ((Ctl @('ui', $insp)) -match '"nodes"') { return $true }; Start-Sleep -Seconds 1 }
    return $false
}
function Hmac([string]$msg) { $h = New-Object Security.Cryptography.HMACSHA256 (, $key); return $h.ComputeHash([Text.Encoding]::UTF8.GetBytes($msg)) }
function Sha([byte[]]$b) { return [Security.Cryptography.SHA256]::Create().ComputeHash($b) }
function Hex16([byte[]]$b) { return ((Sha $b | ForEach-Object { '{0:x2}' -f $_ }) -join '').Substring(0, 16) }
function MaxCapId { $j = Json (Ctl @('captures', $pkg, '--limit', '200')); $ids = @($j.captures | ForEach-Object { $_.id }); if ($ids.Count -eq 0) { return 0 }; return ($ids | Measure-Object -Maximum).Maximum }

try {
    if (-not $Serial) {
        $leased = $true
        $o = @(& "$PSScriptRoot\emu.ps1" up -Owner $owner)
        $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
        if (-not $Serial) { throw 'emu.ps1 up no devolvio un serial' }
        $script:Serial = $Serial
    }
    if ($Serial -notmatch '^emulator-\d+$') { throw "$Serial no es un emulador: este e2e solo corre en emulador" }
    $env:ANDROID_SERIAL = $Serial
    Write-Host "Dispositivo: $Serial"
    $a11yPrev = (Sh 'settings get secure enabled_accessibility_services').Trim()
    if ($Build) {
        & "$root\gradlew.bat" -p $root :app:assembleDebug :fixture:assembleRelease --console=plain | Out-Null
        $res['Compilar'] = ($LASTEXITCODE -eq 0)
    }
    & $adb -s $Serial install -r "$root\app\build\outputs\apk\debug\app-debug.apk" | Out-Null
    $ok1 = ($LASTEXITCODE -eq 0)
    & $adb -s $Serial install -r "$root\fixture\build\outputs\apk\release\fixture-release.apk" | Out-Null
    $res['Instalar el Inspector y la fixture'] = ($ok1 -and $LASTEXITCODE -eq 0)
    & "$PSScriptRoot\start-daemon.ps1" -Serial $Serial -Force | Out-Null
    Sh "am start -W -n $insp/.MainActivity" | Out-Null
    $res['Servicio de accesibilidad atiende consultas'] = (WaitA11y 40)

    Show 'iv allow on' (Ctl @('iv', $pkg, 'allow', 'on')) | Out-Null
    Show 'allow-call on' (Ctl @('allow-call', $pkg, 'on')) | Out-Null
    Sh "am force-stop $pkg" | Out-Null
    $r = Show 'app-launch' (Ctl @('app-launch', $pkg))
    $res['app-launch'] = ($r -match '"started":true')
    $res['sesion viva'] = (WaitLive 60)
    $appPid = (Sh "pidof $pkg").Trim()

    # armar Mac.{init,update,doFinal} y MessageDigest.digest a depth 2
    foreach ($m in 'javax.crypto.Mac.init', 'javax.crypto.Mac.update', 'javax.crypto.Mac.doFinal', 'java.security.MessageDigest.digest') {
        $c = Json (Show "capture $m" (Ctl @('capture', $pkg, $m, '--depth', '2')))
        if ($null -eq $c) { $res["armar $m"] = $false }
    }
    Start-Sleep -Seconds 2

    # (1) escenario crypto-ops + capture-ops
    & $adb -s $Serial logcat -c | Out-Null
    Sh "am start -f 0x10008000 -n $pkg/.MainActivity --es scenario crypto-ops" | Out-Null
    $res['escenario crypto-ops'] = (WaitLog 'crypto-ops listo' 60)
    $ops = $null
    for ($t = 0; $t -lt 20; $t++) {
        $ops = Json (Ctl @('capture-ops', $pkg, '--session', 'live', '--bytes', '--limit', '50'))
        if ($null -ne $ops -and [int]$ops.count -ge 3) { break }
        Start-Sleep -Seconds 1
    }
    Show 'capture-ops' (($ops | ConvertTo-Json -Depth 12 -Compress)) | Out-Null
    # el arranque de la app puede hacer un digest SHA-1 propio: solo cuentan los Mac y los digest de 32 bytes (SHA-256)
    $mine = if ($null -ne $ops) { @($ops.ops | Where-Object { $_.class -match 'Mac' -or $_.output.len -eq 32 }) } else { @() }
    $res['(1) 3 operaciones agrupadas'] = ($mine.Count -eq 3)
    if ($null -ne $ops) {
        $macs = @($mine | Where-Object { $_.class -match 'Mac' })
        $mds = @($mine | Where-Object { $_.class -match 'MessageDigest' })
        $res['(1) 2 Mac + 1 MessageDigest'] = ($macs.Count -eq 2 -and $mds.Count -eq 1)
        $b64 = { param($o) [Convert]::ToBase64String($o) }
        $want = @((& $b64 (Hmac 'alfa-mensaje')), (& $b64 (Hmac 'beta-mensaje-largo')))
        $got = @($macs | ForEach-Object { $_.output.bytes })
        $res['(1) la salida de cada Mac = HMAC-SHA256 calculado aqui'] = (($want | Where-Object { $got -contains $_ }).Count -eq 2)
        $res['(1) la clave sale de init (depth 2 alcanza)'] = (@($macs | Where-Object { $_.key.bytes -eq (& $b64 $key) }).Count -eq 2)
        $res['(1) MessageDigest.output = SHA-256 de "uno-dos-tres"'] = ($mds.Count -eq 1 -and $mds[0].output.bytes -eq (& $b64 (Sha ([Text.Encoding]::UTF8.GetBytes('uno-dos-tres')))))
        $res['(1) 2 Mac en hilos distintos'] = (@($macs | ForEach-Object { $_.tid } | Select-Object -Unique).Count -eq 2)
    }

    # (2) call SIN observe: 0 capturas nuevas (I6)
    $before = MaxCapId
    $cn = Json (Show 'call hmac sin --observe' (Ctl @('call', $pkg, 'com.lordmacu.fixture.crypto.Firma.hmac', '["abc"]')))
    Start-Sleep -Milliseconds 1500
    $res['(2) call sin --observe: status ok'] = ($null -ne $cn -and $cn.status -eq 'ok')
    $res['(2) call sin --observe: 0 capturas nuevas'] = ((MaxCapId) -eq $before)

    # (3) call con --observe
    $expected = Hex16 (Hmac 'abc')
    $co = Json (Show 'call hmac --observe' (Ctl @('call', $pkg, 'com.lordmacu.fixture.crypto.Firma.hmac', '["abc"]', '--observe')))
    $res['(3) --observe: >=1 captura y filtered:true'] = ($null -ne $co -and @($co.captures).Count -ge 1 -and $co.filtered -eq $true)
    $res['(3) --observe: una operacion con output = HMAC esperado'] = ($null -ne $co -and @($co.ops.ops | Where-Object { $_.output.sha256 -eq $expected }).Count -ge 1)
    $res['(3) --observe: capturesComplete'] = ($null -ne $co -and $co.capturesComplete -eq $true)

    # (4) --on-main: tid = pid
    $cm = Json (Show 'call hmac --observe --on-main' (Ctl @('call', $pkg, 'com.lordmacu.fixture.crypto.Firma.hmac', '["abc"]', '--observe', '--on-main')))
    $res['(4) --on-main: tid = pid'] = ($null -ne $cm -and $cm.filtered -eq $true -and @($cm.ops.ops | Where-Object { [string]$_.tid -eq $appPid }).Count -ge 1)

    # (5) breakpoint en Mac.doFinal + --observe: no se aparca
    Show 'bp set Mac.doFinal' (Ctl @('bp', $pkg, 'set', 'javax.crypto.Mac.doFinal', '--sig', '%28%29%5BB', '--timeout', '20')) | Out-Null
    $sw = [Diagnostics.Stopwatch]::StartNew()
    $cb = Json (Show 'call hmac --observe con bp' (Ctl @('call', $pkg, 'com.lordmacu.fixture.crypto.Firma.hmac', '["abc"]', '--observe')))
    $res['(5) con breakpoint: la llamada termina ok y a tiempo (<10 s)'] = ($null -ne $cb -and $cb.status -eq 'ok' -and $sw.Elapsed.TotalSeconds -lt 10)
    Ctl @('bp', $pkg, 'clear', 'all') | Out-Null
}
catch { Write-Host "ERROR: $_"; $res['Sin errores del script'] = $false }
finally {
    try { Ctl @('bp', $pkg, 'clear', 'all') | Out-Null } catch { }
    try { Ctl @('allow-call', $pkg, 'off') | Out-Null; Ctl @('iv', $pkg, 'allow', 'off') | Out-Null } catch { }
    try {
        if ($null -ne $a11yPrev) {
            if ($a11yPrev -and $a11yPrev -ne 'null') { Sh "settings put secure enabled_accessibility_services '$a11yPrev'" | Out-Null }
            else { Sh 'settings delete secure enabled_accessibility_services' | Out-Null }
        }
    } catch { }
    if ($leased -and -not $KeepDevice) { try { & "$PSScriptRoot\emu.ps1" down -Owner $owner | Out-Host } catch { Write-Host "emu.ps1 down fallo: $_" } }
}

Write-Host "`n===== RESUMEN e2e capture-ops ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Count -eq 0 -or ($res.Values -contains $false)) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
