# E2E Ronda 5 (Task 6): pre-armar native-hook y bp ANTES de app-launch. Se guardan sin sesión viva y viajan en el archivo de
# arranque (líneas nhook/bp); el agente los arma en VMInit, al cargar el módulo o al preparar la clase. Camino completo por ctl.
#  (A) native-hook set libcronet_fx.so Java_..._EstadoNativo_escribir --dump x2 sin sesión -> applied relaunch. app-launch y
#      escenario estado-nativo: la lib carga DESPUÉS de VMInit y se arma al volver loadLibrary (antes de que la fixture la use);
#      escribir(1..50) -> native-hook list da hits=50 (ni el primero se pierde) y events nhook trae el nombre con el símbolo.
#  (B) bp set MainActivity.onCreate (Landroid/os/Bundle;)V --once --main --timeout 20 sin sesión -> applied relaunch. app-launch:
#      el hilo principal se detiene en onCreate (la clase se prepara tras VMInit -> ClassPrepare); bp list da el bp 65535 y un
#      hilo en pausa de ese bp (aunque se detuvo antes de que conectara la PC); bp resume all -> la app sigue y vive.
#  Deja: specs vacíos, «Permitir intervenir» apagado, fixture detenida.
# Uso: tools\e2e-prearm.ps1 [-Serial <serie>] [-KeepDevice]   (sin -Serial presta el emulador). Requiere el Inspector y la
#      fixture ya instalados y la fixture habilitada. En el Redmi (SERIAL) no hace pm clear ni reinstala nada.
param([string]$Serial = '', [switch]$KeepDevice)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$sym = 'Java_com_lordmacu_fixture_estado_EstadoNativo_escribir'
$owner = "e2e-prearm-$PID"
$res = [ordered]@{}
$leased = $false

function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }
function Ctl([string[]]$parts) { return ((& "$PSScriptRoot\ctl.ps1" @parts) -join "`n") }
function Show([string]$label, [string]$out) { Write-Host ("ctl $label -> " + $out.Substring(0, [Math]::Min(700, $out.Length))); return $out }
function Json([string]$s) { try { $s | ConvertFrom-Json } catch { $null } }
function WaitLog([string]$pattern, [int]$secs) {
    $end = (Get-Date).AddSeconds($secs)
    while ((Get-Date) -lt $end) {
        if ((((& $adb -s $Serial logcat -d -s fixture:I) -join "`n")) -match $pattern) { return $true }
        Start-Sleep -Milliseconds 500
    }
    return $false
}
function InspLog([string]$pattern) { return (@(& $adb -s $Serial logcat -d -s inspector:I) | Where-Object { $_ -match $pattern }) -join "`n" }
# La sesión graba (la app ya arrancó): antes, un intent de escenario en un emulador lento puede perderse.
function WaitLive([int]$secs = 40) {
    for ($t = 0; $t -lt $secs; $t++) {
        $a = @((Json (Ctl @('apps'))).apps) | Where-Object { $_.pkg -eq $pkg } | Select-Object -First 1
        if ($null -ne $a -and $a.live) { return $true }
        Start-Sleep -Seconds 1
    }
    return $false
}
function Stop-Fixture { Sh "am force-stop $pkg" | Out-Null; Start-Sleep -Seconds 2 }

try {
    if (-not $Serial) {
        $leased = $true
        $o = @(& powershell -NoProfile -ExecutionPolicy Bypass -File "$PSScriptRoot\emu.ps1" up -Owner $owner -Avd inspector_2)
        $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
        if (-not $Serial) { throw "emu.ps1 up no devolvio un serial: $($o -join ' ')" }
    }
    $env:ANDROID_SERIAL = $Serial
    Write-Host "dispositivo: $Serial"
    Show 'iv allow on' (Ctl @('iv', $pkg, 'allow', 'on')) | Out-Null
    Stop-Fixture
    Ctl @('native-hook', $pkg, 'clear', 'all') | Out-Null
    Ctl @('bp', $pkg, 'clear', 'all') | Out-Null

    # ---- (A) native-hook pre-armado; el módulo carga después de VMInit ----
    $r = Show 'native-hook set (sin sesión)' (Ctl @('native-hook', $pkg, 'set', 'libcronet_fx.so', $sym, '--dump', 'x2'))
    $res['(A) set sin sesión -> applied relaunch'] = ($r -match '"applied":"relaunch"')
    & $adb -s $Serial logcat -c | Out-Null
    $r = Show 'app-launch' (Ctl @('app-launch', $pkg))
    $res['(A) app-launch'] = ($r -match '"started":true') -and (WaitLive)
    Start-Sleep -Seconds 2
    $done = $false
    for ($k = 0; $k -lt 2 -and -not $done; $k++) {  # un reintento si el intent no llegó (sin "estado-nativo dir=" no corrió)
        Sh "am start -f 0x10008000 -n $pkg/.MainActivity --es scenario estado-nativo" | Out-Null
        if (WaitLog 'estado-nativo dir=' 20) { $done = WaitLog 'scenario-done estado-nativo' 60 }
    }
    $res['(A) escenario estado-nativo terminó'] = $done
    $l = Show 'native-hook list' (Ctl @('native-hook', $pkg, 'list'))
    $h = @((Json $l).hooks) | Where-Object { "$($_.where)" -match $sym } | Select-Object -First 1
    $res['(A) armado al cargar la lib (list lo muestra)'] = ($null -ne $h)
    $res['(A) hits=50 (el primer escribir no se pierde)'] = ($null -ne $h -and [int]$h.hits -eq 50)
    $e = Ctl @('events', $pkg, 'live', '--category', 'nhook', '--limit', '5')
    Write-Host ("events nhook -> " + $e.Substring(0, [Math]::Min(900, $e.Length)))
    $res['(A) events nhook con el símbolo'] = ($e -match $sym)
    Write-Host ("log agente: " + (InspLog 'nhook pre-armado'))
    # Se arma al volver loadLibrary (en el hilo de la app): antes de "estado-nativo dir=", que la fixture loguea justo después.
    $tl = @(& $adb -s $Serial logcat -d -v epoch -s fixture:I inspector:I)
    $iArm = [Array]::FindIndex([string[]]$tl, [Predicate[string]]{ param($x) $x -match 'nhook pre-armado' })
    $iUse = [Array]::FindIndex([string[]]$tl, [Predicate[string]]{ param($x) $x -match 'estado-nativo dir=' })
    $res['(A) armado al volver loadLibrary (antes de usar la lib)'] = ($iArm -ge 0 -and $iUse -ge 0 -and $iArm -lt $iUse)
    Ctl @('native-hook', $pkg, 'clear', 'all') | Out-Null
    Stop-Fixture

    # ---- (B) bp pre-armado en MainActivity.onCreate: ClassPrepare + pausa antes/al conectar ----
    $r = Show 'bp set (sin sesión)' (Ctl @('bp', $pkg, 'set', "$pkg.MainActivity.onCreate", '--sig', '%28Landroid/os/Bundle%3B%29V', '--once', '--main', '--timeout', '20'))
    $res['(B) set sin sesión -> applied relaunch'] = ($r -match '"applied":"relaunch"')
    & $adb -s $Serial logcat -c | Out-Null
    $r = Show 'app-launch' (Ctl @('app-launch', $pkg))
    $res['(B) app-launch'] = ($r -match '"started":true')
    $parked = $null; $listed = $false
    for ($t = 0; $t -lt 15 -and $null -eq $parked; $t++) {
        $j = Json (Ctl @('bp', $pkg, 'list'))
        if ($null -ne $j) {
            $listed = $listed -or (@($j.breakpoints | Where-Object { [int]$_.id -eq 65535 }).Count -ge 1)
            $parked = @($j.parked) | Where-Object { [int]$_.bpId -eq 65535 } | Select-Object -First 1
        }
        if ($null -eq $parked) { Start-Sleep -Seconds 1 }
    }
    Show 'bp list final' (Ctl @('bp', $pkg, 'list')) | Out-Null
    Write-Host ("log agente: " + (InspLog 'bp pre-armado'))
    $res['(B) bp 65535 listado (adoptado)'] = $listed
    $res['(B) hilo principal en pausa en onCreate (visible en la PC)'] = ($null -ne $parked)
    Show 'bp resume all' (Ctl @('bp', $pkg, 'resume', 'all')) | Out-Null
    Start-Sleep -Seconds 2
    $appPid = (Sh "pidof $pkg").Trim()
    $res['(B) app viva tras reanudar'] = ($appPid -match '^\d+')
    Ctl @('bp', $pkg, 'clear', 'all') | Out-Null
} finally {
    try {
        Ctl @('native-hook', $pkg, 'clear', 'all') | Out-Null
        Ctl @('bp', $pkg, 'clear', 'all') | Out-Null
        Ctl @('iv', $pkg, 'allow', 'off') | Out-Null  # el permiso queda apagado (regla del Redmi)
        Sh "am force-stop $pkg" | Out-Null
    } catch { }
    if ($leased -and -not $KeepDevice) { & powershell -NoProfile -ExecutionPolicy Bypass -File "$PSScriptRoot\emu.ps1" down -Owner $owner | Out-Null }
}

$ok = $true
foreach ($k in $res.Keys) { $v = [bool]$res[$k]; if (-not $v) { $ok = $false }; Write-Host ("{0} {1}" -f $(if ($v) { 'OK  ' } else { 'FAIL' }), $k) }
if ($ok) { Write-Host 'E2E PREARM: OK'; exit 0 } else { Write-Host 'E2E PREARM: FALLO'; exit 1 }
