# E2E Tarea 5 (fase 2): ganchos de eventos ligeros. Lanza la fixture con el agente (traza apagada), conecta con
# `dump --no-trace` y dispara `am start --es scenario events`; verifica cada valor conocido del escenario (prefs, SQLite,
# log, cripto AES-GCM con clave 00..0f, intent PING, excepcion ev-boom lanzada y atrapada, DexClassLoader).
# Uso: tools\e2e-events.ps1 [-Serial <serie>]  (sin -Serial: presta inspector_2 con emu.ps1) [-Build]
param([string]$Serial = '', [switch]$Build)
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
$owner = "e2e-events-$PID"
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

if ($Build) {
    try {
        & "$root\gradlew.bat" -p $root :app:assembleDebug :fixture:assembleRelease --console=plain | Out-Null
        $res['Compilar :app debug + fixture release'] = ($LASTEXITCODE -eq 0)
    } catch { $res['Compilar :app debug + fixture release'] = $false; Write-Host $_ }
}

try {
    & $adb -s $Serial install -r "$root\app\build\outputs\apk\debug\app-debug.apk" | Out-Null
    $ok1 = ($LASTEXITCODE -eq 0)
    & $adb -s $Serial install -r "$root\fixture\build\outputs\apk\release\fixture-release.apk" | Out-Null
    $res['Instalar inspector debug y fixture release'] = ($ok1 -and $LASTEXITCODE -eq 0)
} catch { $res['Instalar inspector debug y fixture release'] = $false; Write-Host $_ }

try {
    & "$PSScriptRoot\start-daemon.ps1" -Serial $Serial -Force
    $res['inspectord reiniciado'] = ($LASTEXITCODE -eq 0)
} catch { $res['inspectord reiniciado'] = $false; Write-Host $_ }

# La allowlist va DESPUES de reiniciar el daemon (en un emulador compartido otro proceso la puede reescribir).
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

# El launch del daemon no pasa extras: se usa una vez (con --exc 2) para que deje el wrap script y el agente en su sitio,
# y despues se repite a mano (setprop wrap + am start --es scenario events + limpiar wrap) para que el escenario corra
# desde el arranque.
try {
    Sh "am force-stop $pkg" | Out-Null
    # exc=2 (throw + catch): el valor por defecto del agente es exc=1 (ver el benchmark), el e2e pide los dos.
    $out = (& "$PSScriptRoot\ctl.ps1" launch $pkg --exc 2) -join "`n"
    Write-Host "ctl launch --exc 2 (preparacion) -> $out"
    Sh "am force-stop $pkg" | Out-Null
    & $adb -s $Serial logcat -c | Out-Null
    $script = "/data/local/tmp/inspectord/wrap-$pkg-0.sh"  # ProcPlan: wrap-<pkg>-<i>.sh (0 = proceso principal)
    $res['wrap script con exc=2 (ctl launch --exc 2)'] = ((Sh "su 0 cat $script") -match 'exc=2')
    Sh "su 0 setprop wrap.$pkg $script" | Out-Null
    try {
        Sh "am start -n $pkg/.MainActivity --es scenario events" | Out-Null
        for ($i = 0; $i -lt 90 -and -not ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n" -match 'scenario-done events'); $i++) { Start-Sleep -Milliseconds 500 }
    } finally {
        Sh "su 0 setprop wrap.$pkg ''" | Out-Null
    }
    $appPid = (Sh "pidof $pkg").Trim().Split(' ')[0]
    $res['arranque con agente y escenario events (scenario-done)'] = ($appPid -match '^\d+$' -and ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") -match 'scenario-done events')
} catch { $res['arranque con agente y escenario events (scenario-done)'] = $false; Write-Host $_ }

$dump = ''
if ($appPid) {
    try {
        $f = "$env:TEMP\e2e-events-$Serial.txt"
        $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + "dump $appPid 6 --no-trace"
        $p = Start-Process -FilePath $adb -ArgumentList "-s $Serial shell `"su 0 sh -c '$inner'`"" -RedirectStandardOutput $f -NoNewWindow -PassThru
        if (-not $p.WaitForExit(40000)) { $p.Kill() }
        $dump = [IO.File]::ReadAllText($f, [Text.Encoding]::UTF8)
        Write-Host "--- salida (--no-trace) ---`n$dump`n-----------------------"
    } catch { Write-Host $_ }
}
$lines = @($dump -split "`r?`n" | Where-Object { $_ -match '^HOOK ' })
function Has([string]$pattern) { return (@($lines | Where-Object { $_ -match $pattern }).Count -ge 1) }
function Count([string]$pattern) { return @($lines | Where-Object { $_ -match $pattern }).Count }

$res['prefs.put clave=valor + archivo fx.xml'] = Has '^HOOK -> prefs\.put \[.+\] obj=\w+ "clave", "valor", ".*/fx\.xml"$'
$res['prefs.get clave=valor + archivo (getString)'] = Has '^HOOK <- prefs\.get \[.+\] obj=\w+ "clave", "valor", ".*/fx\.xml"$'
$res['prefs.commit con fx.xml'] = Has '^HOOK -> prefs\.commit \[.+\] obj=\w+ ".*/fx\.xml"$'
$res['sql.exec INSERT INTO t VALUES(?) [7] (ms con decimales, ok)'] = Has '^HOOK <- sql\.exec \[.+\] obj=\w+ "INSERT INTO t VALUES\(\?\)", "\[7\]", [\d.]+, "ok"$'
$res['sql.exec CREATE TABLE t(x)'] = Has '^HOOK <- sql\.exec .*"CREATE TABLE t\(x\)", null, [\d.]+, "ok"$'
$res['sql.exec que lanza: marcador "threw"'] = Has '^HOOK <- sql\.exec \[.+\] obj=\w+ "INSERT INTO no_existe VALUES\(1\)", null, <\?>, "threw"$'
$res['log 4 fixture-ev log-hola'] = Has '^HOOK -> log \[.+\] obj=\w+ 4, "fixture-ev", "log-hola"$'
$res['crypto.init 1 AES/GCM/NoPadding clave 00..0f'] = Has '^HOOK -> crypto\.init \[.+\] obj=\w+ 1, "AES/GCM/NoPadding", bytes\[16\] 000102030405060708090a0b0c0d0e0f$'
$res['crypto.init una sola vez (sin doble gancho)'] = ((Count '^HOOK -> crypto\.init ') -eq 1)
$res['crypto.final entrada "secreto" (7365637265746f)'] = Has '^HOOK <- crypto\.final \[.+\] obj=\w+ bytes\[7\] 7365637265746f, bytes\[23\] '
$res['intent.start PING con extras exactos "k=v, n=3"'] = Has '^HOOK -> intent\.start \[.+\] obj=\w+ "com\.lordmacu\.fixture\.PING", null, "k=v, n=3"$'
$res['intent.start una sola vez'] = ((Count 'intent\.start .*com\.lordmacu\.fixture\.PING') -eq 1)
$res['intent.broadcast PONG con extras "b=true"'] = Has '^HOOK -> intent\.broadcast \[.+\] obj=\w+ "com\.lordmacu\.fixture\.PONG", null, "b=true"$'
$res['intent.broadcast una sola vez'] = ((Count 'intent\.broadcast .*com\.lordmacu\.fixture\.PONG') -eq 1)
$res['lib.load /no/existe.so (System.load dentro de try)'] = Has '^HOOK -> lib\.load \[.+\] obj=\w+ "/no/existe\.so"$'
$res['exception.throw IllegalArgumentException ev-boom'] = Has '^HOOK -> exception\.throw \[.+\] obj=\w+ "java\.lang\.IllegalArgumentException", "ev-boom", "[^"]*EventScenario[^"]*boom"'
$res['exception.catch IllegalArgumentException ev-boom'] = Has '^HOOK -> exception\.catch \[.+\] obj=\w+ "java\.lang\.IllegalArgumentException", "ev-boom", '
$res['exception: throw y catch comparten objeto (obj)'] = $false
$t = $lines | Where-Object { $_ -match 'exception\.throw .*"ev-boom"' } | Select-Object -First 1
$c = $lines | Where-Object { $_ -match 'exception\.catch .*"ev-boom"' } | Select-Object -First 1
if ($t -and $c -and $t -match 'obj=(\w+)' ) { $o = $Matches[1]; $res['exception: throw y catch comparten objeto (obj)'] = ($c -match "obj=$o ") -and $o -ne '0' }
$res['dex.load base.apk (una sola vez: sin doble gancho DexClassLoader/BaseDexClassLoader)'] = ((Count '^HOOK -> dex\.load \[Thread-\d+\] obj=\w+ ".*base\.apk"$') -eq 1)
$res['dex.load InMemoryDexClassLoader con tamano (8 bytes)'] = Has '^HOOK -> dex\.load \[.+\] obj=\w+ 8$'
$res['Todos los HOOK con hilo con nombre (no [tid])'] = (@($lines | Where-Object { $_ -match '^HOOK [-<]> \S+ \[\d+\]' }).Count -eq 0)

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
    foreach ($m in [regex]::Matches($all, 'inspector\s*:\s*(gancho|ganchos|eventos)[^\r\n]*')) { Write-Host "(agente) $($m.Value)" }
} catch { $res['Sin FATAL EXCEPTION ni Fatal signal del pid'] = $false }

} finally { if ($leased) { & "$PSScriptRoot\emu.ps1" down -Avd inspector_2 -Owner $owner | Out-Host } }
Write-Host "`n===== RESUMEN e2e-events ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
