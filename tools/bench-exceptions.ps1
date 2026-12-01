# Micro-benchmark del costo de los eventos de excepcion del agente: 100k throw/catch en la fixture (scenario bench)
# sin agente y con el agente en exc=0 (sin eventos), exc=1 (solo throw) y exc=2 (throw + catch). N corridas por modo.
# Uso: tools\bench-exceptions.ps1 [-Serial emulator-5556] [-Runs 3]   (requiere el inspector y la fixture ya instalados)
param([string]$Serial = 'emulator-5556', [int]$Runs = 3)
$ErrorActionPreference = 'Stop'
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$env:ANDROID_SERIAL = $Serial
function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }

# El launch del daemon deja el wrap script y el agente en su sitio (y limpia el wrap).
$out = (& "$PSScriptRoot\ctl.ps1" launch $pkg) -join "`n"
Write-Host "ctl launch (preparacion) -> $out"
$dir = '/data/local/tmp/inspectord'
$results = [ordered]@{}
foreach ($mode in @('sin-agente', 'exc=0', 'exc=1', 'exc=2')) {
    $times = @()
    for ($r = 0; $r -lt $Runs; $r++) {
        Sh "am force-stop $pkg" | Out-Null
        & $adb -s $Serial logcat -c | Out-Null
        if ($mode -ne 'sin-agente') {
            $w = (Sh "su 0 cat $dir/wrap-$pkg.sh") -replace "`r", ""
            $tmp = "$env:TEMP\wrap-bench-$Serial.sh"
            [IO.File]::WriteAllText($tmp, ($w -replace 'trace=0', "trace=0;$mode") + "`n")
            & $adb -s $Serial push $tmp /data/local/tmp/wrap-bench.sh | Out-Null
            Sh "su 0 cp /data/local/tmp/wrap-bench.sh $dir/wrap-bench.sh; su 0 chmod 755 $dir/wrap-bench.sh" | Out-Null
            Sh "su 0 setprop wrap.$pkg $dir/wrap-bench.sh" | Out-Null
        }
        try {
            Sh "am start -n $pkg/.MainActivity --es scenario bench" | Out-Null
            $ms = $null
            for ($i = 0; $i -lt 240 -and $null -eq $ms; $i++) {
                Start-Sleep -Milliseconds 500
                if (((& $adb -s $Serial logcat -d -s fixture-bench:I) -join "`n") -match 'throw-catch n=\d+ ms=(\d+)') { $ms = [int]$Matches[1] }
            }
        } finally {
            Sh "su 0 setprop wrap.$pkg ''" | Out-Null
        }
        Write-Host "$mode corrida $($r + 1): $ms ms"
        if ($null -ne $ms) { $times += $ms }
    }
    $results[$mode] = $times
}
Sh "am force-stop $pkg" | Out-Null
Write-Host "`n===== RESUMEN bench-exceptions (100000 throw/catch) ====="
foreach ($k in $results.Keys) {
    $t = $results[$k]
    $med = if ($t.Count) { ($t | Sort-Object)[[int][math]::Floor(($t.Count - 1) / 2)] } else { 'n/d' }
    Write-Host ("{0,-11} mediana={1} ms  corridas=[{2}]" -f $k, $med, ($t -join ', '))
}
