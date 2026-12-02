# E2E Task 3 (fase 9): CLASS_METHODS con InspectorCtl mem (sin allow call), escenario api, CheckJNI on.
#  (1) methods Calculadora -> sumar (II)I y sumar (JJ)J con modificadores estáticos (mods=0x9).
#  (2) methods Calculadora inherited -> además java.lang.Object.hashCode.
#  (3) methods Lno/Existe; -> status 3.
# Uso: tools\e2e-methods.ps1 [-Serial <serie>] (sin -Serial: presta el emulador con emu.ps1) [-Build] [-KeepDevice]
param([string]$Serial = '', [switch]$Build, [switch]$KeepDevice)
$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
$root = Split-Path $PSScriptRoot -Parent
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$insp = 'com.lordmacu.inspector'
$allow = "/data/data/$insp/files/enabled-apps.txt"
$owner = "e2e-methods-$PID"
$cls = 'Lcom/lordmacu/fixture/api/Calculadora;'
$res = [ordered]@{}
$leased = $false

function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }
function Ctl([string]$a) {
    $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + $a
    return ((& $adb -s $Serial shell "su 0 sh -c '$inner'") -join "`n")
}
function StartCtl([string]$a, [string]$file) {
    $inner = 'CLASSPATH=$(pm path com.lordmacu.inspector | cut -d: -f2) app_process /system/bin com.lordmacu.inspector.daemon.InspectorCtl ' + $a
    return Start-Process -FilePath $adb -ArgumentList "-s $Serial shell `"su 0 sh -c '$inner'`"" -RedirectStandardOutput $file -NoNewWindow -PassThru
}
function Log { return ((& $adb -s $Serial logcat -d -s fixture:I) -join "`n") }
function WaitLog([string]$p, [int]$tries) { for ($i = 0; $i -lt $tries; $i++) { if ((Log) -match $p) { return $true }; Start-Sleep -Milliseconds 500 }; return $false }
function Scenario([string]$sc, [string]$done) { Sh "am start -f 0x20000000 -n $pkg/.MainActivity --es scenario $sc" | Out-Null; return (WaitLog $done 40) }
function Lines([string]$file) { return @([IO.File]::ReadAllText($file, [Text.Encoding]::UTF8) -split "`r?`n") }
function Has($lines, [string]$p) { return (@($lines | Where-Object { $_ -match $p }).Count -ge 1) }
function Alive([string]$appPid) { return ((Sh "pidof $pkg").Trim() -split '\s+') -contains $appPid }
function Q([string]$s) { return [regex]::Escape($s) }

try {
    if (-not $Serial) {
        $o = @(& "$PSScriptRoot\emu.ps1" up -Owner $owner)
        $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
        if (-not $Serial) { throw "emu.ps1 up no devolvio un serial: $($o -join ' ')" }
        $leased = $true
    }
    $env:ANDROID_SERIAL = $Serial
    if ($Build) {
        & "$root\gradlew.bat" -p $root :app:assembleDebug :fixture:assembleRelease --console=plain | Out-Null
        $res['Compilar :app debug + fixture release'] = ($LASTEXITCODE -eq 0)
    }
    & $adb -s $Serial install -r "$root\app\build\outputs\apk\debug\app-debug.apk" | Out-Null
    $ok1 = ($LASTEXITCODE -eq 0)
    & $adb -s $Serial install -r "$root\fixture\build\outputs\apk\release\fixture-release.apk" | Out-Null
    $res['Instalar inspector debug y fixture release'] = ($ok1 -and $LASTEXITCODE -eq 0)
    & "$PSScriptRoot\start-daemon.ps1" -Serial $Serial
    $uid = (Sh "su 0 stat -c %u /data/data/$insp").Trim()
    $lines = @((Sh "su 0 cat $allow") -split "`r?`n" | Where-Object { $_.Trim() -ne '' -and $_ -notmatch 'No such file' })
    if ($lines -notcontains $pkg) { $lines += $pkg }
    $tmp = "$env:TEMP\enabled-apps-$Serial.txt"
    [IO.File]::WriteAllText($tmp, (($lines -join "`n") + "`n"))
    & $adb -s $Serial push $tmp /data/local/tmp/enabled-apps.txt | Out-Null
    Sh "su 0 mkdir -p /data/data/$insp/files; su 0 cp /data/local/tmp/enabled-apps.txt $allow; su 0 chown ${uid}:${uid} /data/data/$insp/files $allow; su 0 restorecon -R /data/data/$insp/files" | Out-Null
    $res['Allowlist con la fixture'] = ((Sh "su 0 cat $allow") -split "`r?`n" -contains $pkg)
    & $adb -s $Serial push "$PSScriptRoot\e2e-data\methods-steps.txt" /data/local/tmp/fx-methods-steps.txt | Out-Null
    Sh "chmod 644 /data/local/tmp/fx-methods-steps.txt" | Out-Null

    Sh "su 0 setprop dalvik.vm.checkjni true" | Out-Null
    Sh "am force-stop $pkg" | Out-Null
    & $adb -s $Serial logcat -c | Out-Null
    $out = Ctl "launch $pkg --include com.lordmacu.fixture."
    Write-Host "ctl launch -> $out"
    $appPid = if ($out -match '(?m)^ok (\d+)') { $Matches[1] } else { '' }
    $res['ctl launch -> ok <pid>'] = ($appPid -ne '')
    if (-not $appPid) { throw 'no se pudo lanzar la fixture con el agente' }
    $res['(CheckJNI) CheckJNI is ON'] = (((& $adb -s $Serial logcat -d "--pid=$appPid") -join "`n") -match 'CheckJNI is ON')
    $res['escenario api (api-ready)'] = (Scenario 'api' 'api-ready')

    $fm = "$env:TEMP\e2e-methods-$Serial.txt"
    $p = StartCtl "mem $appPid --steps /data/local/tmp/fx-methods-steps.txt" $fm
    if (-not $p.WaitForExit(120000)) { $p.Kill() }
    $la = Lines $fm
    Write-Host "--- mem methods-steps ---`n$($la -join "`n")`n----------------------"
    $res['(1) methods status 0 req=1'] = Has $la '^\[methods\] status 0 ok n=\d+ req=1'
    # El bridge @JvmStatic es public static (bit 0x8): el nibble bajo de los modificadores es 9 (1|8).
    $res['(1) sumar (II)I estático'] = Has $la ('^\[methods\]   ' + (Q $cls) + ' sumar \(II\)I mods=0x[0-9a-f]*9$')
    $res['(1) sumar (JJ)J estático'] = Has $la ('^\[methods\]   ' + (Q $cls) + ' sumar \(JJ\)J mods=0x[0-9a-f]*9$')
    $res['(2) inherited: Object.hashCode'] = Has $la '^\[methods\]   Ljava/lang/Object; hashCode \(\)I '
    $res['(2) inherited req=2 status 0'] = Has $la '^\[methods\] status 0 ok n=\d+ req=2'
    $res['(3) clase inexistente -> status 3'] = Has $la '^\[methods\] status 3 no existe n=0 req=3'
    $res['la fixture sigue viva'] = Alive $appPid
    $res['wrap vacio'] = ((Sh "getprop wrap.$pkg").Trim() -eq '')
    $jni = (& $adb -s $Serial logcat -d "--pid=$appPid") -join "`n"
    $res['(CheckJNI) sin JNI DETECTED ERROR ni abort'] = -not ($jni -match 'JNI DETECTED ERROR|Abort message|Fatal signal')
} catch {
    $res['sin errores del script'] = $false
    Write-Host $_
} finally {
    if ($Serial) { & $adb -s $Serial shell "su 0 setprop dalvik.vm.checkjni false" | Out-Null }
    if ($leased -and -not $KeepDevice) { & "$PSScriptRoot\emu.ps1" down -Owner $owner | Out-Host }
}
Write-Host "`n===== RESUMEN e2e-methods ====="
foreach ($k in $res.Keys) { Write-Host ("[{0}] {1}" -f $(if ($res[$k]) { 'OK  ' } else { 'FAIL' }), $k) }
if ($res.Values -contains $false) { Write-Host 'RESULTADO: FAIL'; exit 1 } else { Write-Host 'RESULTADO: OK' }
