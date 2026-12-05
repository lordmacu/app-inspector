# E2E Tarea 6: lanza la fixture con el agente (--trace), espera a que onResume corra Pipeline.run,
# conecta DESPUES (prueba el backlog de arranque) y verifica la traza; luego prueba el truncado con --limits 4.
# Uso: tools\e2e-trace.ps1 [-Serial emulator-5556] [-Build]   (-Build compila :app debug + fixture release en una sola invocacion de Gradle)
param([string]$Serial = 'emulator-5556', [switch]$Build)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
$env:ANDROID_SERIAL = $Serial
$ell = [string][char]0x2026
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
    $uid = (Sh "su 0 stat -c %u /data/data/$insp").Trim()
    if ($uid -notmatch '^\d+$') { throw "uid inesperado: $uid" }
    $cur = Sh "su 0 cat $allow"
    $lines = @($cur -split "`r?`n" | Where-Object { $_.Trim() -ne '' -and $_ -notmatch 'No such file' })
    if ($lines -notcontains $pkg) { $lines += $pkg }
    $tmp = "$env:TEMP\enabled-apps.txt"
    [IO.File]::WriteAllText($tmp, (($lines -join "`n") + "`n"))
    & $adb -s $Serial push $tmp /data/local/tmp/enabled-apps.txt | Out-Null
    Sh "su 0 mkdir -p /data/data/$insp/files; su 0 cp /data/local/tmp/enabled-apps.txt $allow; su 0 chown ${uid}:${uid} /data/data/$insp/files $allow; su 0 restorecon -R /data/data/$insp/files" | Out-Null
    $res['Allowlist con la fixture'] = ((Sh "su 0 cat $allow") -split "`r?`n" -contains $pkg)
} catch { $res['Allowlist con la fixture'] = $false; Write-Host $_ }

try {
    & "$PSScriptRoot\start-daemon.ps1" -Serial $Serial -Force
    $res['inspectord reiniciado'] = ($LASTEXITCODE -eq 0)
} catch { $res['inspectord reiniciado'] = $false; Write-Host $_ }

try {
    & $adb -s $Serial logcat -c | Out-Null
    # Pipeline.run corre en onResume (hilo principal): sin --main no se traza (por defecto el agente lo descarta)
    $out = (& "$PSScriptRoot\ctl.ps1" launch $pkg --trace --main) -join "`n"
    Write-Host "ctl launch -> $out"
    if ($out -match '^ok (\d+)') { $appPid = $Matches[1] }
    $res['launch --trace -> ok <pid>'] = ($appPid -ne '')
} catch { $res['launch --trace -> ok <pid>'] = $false; Write-Host $_ }

# Conectar solo despues de que onResume ya corrio Pipeline.run: la traza tiene que salir del backlog.
$log = ''
for ($i = 0; $i -lt 120 -and $log -notmatch 'result='; $i++) {
    Start-Sleep -Milliseconds 500
    $log = (& $adb -s $Serial logcat -d -s fixture) -join "`n"
}
$res['logcat contiene result=HOLA!!! (antes de conectar)'] = ($log -match [regex]::Escape('result=HOLA!!!'))

$trace = ''
if ($appPid) {
    try {
        $trace = (& "$PSScriptRoot\ctl.ps1" dump $appPid 5 --include "$pkg.") -join "`n"
        Write-Host "--- traza (backlog) ---`n$trace`n-----------------------"
    } catch { Write-Host $_ }
}
$expected = @(
    '-> com.lordmacu.fixture.flow.Pipeline.run("hola")',
    '  -> com.lordmacu.fixture.flow.Steps.parse("hola")',
    '  <- com.lordmacu.fixture.flow.Steps.parse = Token@',
    '  -> com.lordmacu.fixture.flow.Steps.transform(Token@',
    '  <- com.lordmacu.fixture.flow.Steps.render = "HOLA!!!"',
    '  <- com.lordmacu.fixture.flow.Boom.fail !exception',
    '<- com.lordmacu.fixture.flow.Pipeline.run = "HOLA!!!"')
$pos = 0; $inOrder = $true
foreach ($e in $expected) {
    $j = $trace.IndexOf($e, $pos, [StringComparison]::Ordinal)
    if ($j -lt 0) { $inOrder = $false; Write-Host "FALTA (en orden): $e"; break }
    $pos = $j + $e.Length
}
$res['Traza del backlog con la secuencia esperada en orden'] = $inOrder
$tline = ($trace -split "`n" | Where-Object { $_ -match 'Steps\.transform\(' } | Select-Object -First 1)
$res['transform lleva el int: ", 3)"'] = ($tline -and $tline.Contains(', 3)'))

try {
    $w = (Sh "getprop wrap.$pkg").Trim()
    $res["wrap.$pkg vacio"] = ($w -eq '')
} catch { $res["wrap.$pkg vacio"] = $false }

# Review Focus 3: truncado. Conectar con --limits 4 y devolver la fixture al frente (onResume vuelve a correr run).
if ($appPid) {
    try {
        $f = "$env:TEMP\e2e-limits.txt"
        $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + "dump $appPid 8 --include $pkg. --limits 4"
        $p = Start-Process -FilePath $adb -ArgumentList "-s $Serial shell `"su 0 sh -c '$inner'`"" -RedirectStandardOutput $f -NoNewWindow -PassThru
        Start-Sleep -Seconds 2
        Sh 'input keyevent KEYCODE_HOME' | Out-Null
        Start-Sleep -Seconds 1
        Sh "am start -n $pkg/.MainActivity" | Out-Null
        if (-not $p.WaitForExit(30000)) { $p.Kill() }
        $live = [IO.File]::ReadAllText($f, [Text.Encoding]::UTF8)
        Write-Host "--- traza en vivo (--limits 4) ---`n$live`n-----------------------"
        $res["limits 4: render = `"HOLA`"$ell (truncado)"] = $live.Contains('Steps.render = "HOLA"' + $ell)
        $res['limits 4: "hola" (4 bytes) no se trunca'] = $live.Contains('Steps.parse("hola")')
    } catch { $res['limits 4: truncado'] = $false; Write-Host $_ }
}

try {
    $alive = (Sh "pidof $pkg").Trim()
    $res['Fixture sigue viva (mismo pid)'] = ($appPid -ne '' -and ($alive -split '\s+') -contains $appPid)
} catch { $res['Fixture sigue viva (mismo pid)'] = $false }

try {
    $all = (& $adb -s $Serial logcat -d) -join "`n"
    $fatal = ($all -match "Process: $([regex]::Escape($pkg)), PID: $appPid\b") -or ($all -match "Fatal signal .* pid $appPid \(")
    $res['Sin FATAL EXCEPTION ni Fatal signal del pid'] = ($appPid -ne '' -and -not $fatal)
    $sigsys = [regex]::Matches($all, 'Fatal signal 31 \(SIGSYS\)[^\r\n]*')
    foreach ($m in $sigsys) { Write-Host "(info) hijo SIGSYS del modo wrap: $($m.Value)" }
} catch { $res['Sin FATAL EXCEPTION ni Fatal signal del pid'] = $false }

Write-Host "`n===== RESUMEN e2e-trace ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
