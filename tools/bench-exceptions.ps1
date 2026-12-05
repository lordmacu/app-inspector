# Micro-benchmark del costo de los eventos de excepcion del agente: 100k throw/catch en la fixture (scenario bench)
# sin agente y con el agente en exc=0 (sin eventos), exc=1 (solo throw) y exc=2 (throw + catch). N corridas por modo.
# Uso: tools\bench-exceptions.ps1 [-Serial <serie>] [-Runs 3]   (requiere el inspector y la fixture ya instalados)
#   Sin -Serial se presta inspector_2 con emu.ps1 (como el demo) y se suelta al final.
param([string]$Serial = '', [int]$Runs = 3)
$ErrorActionPreference = 'Stop'
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$pkg = 'com.lordmacu.fixture'
$leased = $false
if (-not $Serial) {
    $o = @(& "$PSScriptRoot\emu.ps1" up -Avd inspector_2 -Owner bench-exceptions)
    $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
    if (-not $Serial) { Write-Host "emu.ps1 up no devolvio un serial: $($o -join ' ')"; exit 1 }
    $leased = $true
}
$env:ANDROID_SERIAL = $Serial
function Sh([string]$cmd) { return ((& $adb -s $Serial shell $cmd) -join "`n") }

$dir = '/data/local/tmp/inspectord'
$results = [ordered]@{}
try {
    foreach ($mode in @('sin-agente', 'exc=0', 'exc=1', 'exc=2')) {
        if ($mode -ne 'sin-agente') {
            # El launch del daemon escribe wrap-<pkg>-<i>.sh con ese exc= (y limpia el wrap); luego se relanza a mano con
            # el extra del escenario.
            $out = (& "$PSScriptRoot\ctl.ps1" launch $pkg --exc ($mode -replace 'exc=', '')) -join "`n"
            Write-Host "ctl launch --exc ($mode, preparacion) -> $out"
        }
        $times = @()
        for ($r = 0; $r -lt $Runs; $r++) {
            Sh "am force-stop $pkg" | Out-Null
            & $adb -s $Serial logcat -c | Out-Null
            if ($mode -ne 'sin-agente') { Sh "su 0 setprop wrap.$pkg $dir/wrap-$pkg-0.sh" | Out-Null }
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
} finally {
    if ($leased) { & "$PSScriptRoot\emu.ps1" down -Avd inspector_2 -Owner bench-exceptions | Out-Host }
}
Write-Host "`n===== RESUMEN bench-exceptions (100000 throw/catch) ====="
foreach ($k in $results.Keys) {
    $t = $results[$k]
    $med = if ($t.Count) { ($t | Sort-Object)[[int][math]::Floor(($t.Count - 1) / 2)] } else { 'n/d' }
    Write-Host ("{0,-11} mediana={1} ms  corridas=[{2}]" -f $k, $med, ($t -join ', '))
}
