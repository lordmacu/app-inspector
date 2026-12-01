# Emuladores bajo demanda: se encienden cuando un agente los pide y se apagan cuando nadie los usa.
#
#   emu.ps1 up     -Avd inspector_2 -Owner t4   -> enciende si hace falta, toma un "préstamo" y escribe el serial
#   emu.ps1 down   -Avd inspector_2 -Owner t4   -> suelta el préstamo; si no queda ninguno, apaga el emulador
#   emu.ps1 status                              -> qué está encendido y quién lo usa
#   emu.ps1 reap                                -> apaga los emuladores sin préstamos (y borra préstamos de >6 h)
#
# AVDs conocidos (puerto fijo para que el serial no cambie):
#   kino_phone  -> emulator-5556 (con ventana, -writable-system)
#   inspector_2 -> emulator-5558 (sin ventana, 3 GB)
# Tras encender: espera sys.boot_completed y pone SELinux en Permissive (lo necesita el script de wrap).
param(
    [Parameter(Position = 0, Mandatory)][ValidateSet('up', 'down', 'status', 'reap')][string]$Cmd,
    [ValidateSet('kino_phone', 'inspector_2')][string]$Avd = 'inspector_2',
    [string]$Owner = $env:USERNAME
)
$ErrorActionPreference = 'Stop'
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$emulator = "$sdk\emulator\emulator.exe"
$leaseRoot = Join-Path $env:LOCALAPPDATA 'emu-leases'
$cfg = @{
    kino_phone  = @{ Port = 5556; Args = @('-writable-system', '-no-snapshot-load') }
    inspector_2 = @{ Port = 5558; Args = @('-no-window', '-no-audio', '-no-boot-anim', '-no-snapshot') }
}

function Get-Serial([string]$a) { "emulator-$($cfg[$a].Port)" }
function Test-Online([string]$serial) {
    ((& $adb devices) -match "^$serial\s+device$").Count -gt 0
}
function Get-LeaseDir([string]$a) { $d = Join-Path $leaseRoot $a; New-Item -ItemType Directory -Force $d | Out-Null; $d }
function Get-Leases([string]$a) { Get-ChildItem (Get-LeaseDir $a) -File -ErrorAction SilentlyContinue }

function Start-Emu([string]$a) {
    $serial = Get-Serial $a
    if (Test-Online $serial) { return $serial }
    $log = Join-Path $env:TEMP "emu-$a.log"
    $argList = @('-avd', $a, '-port', $cfg[$a].Port) + $cfg[$a].Args
    Start-Process -FilePath $emulator -ArgumentList $argList -WindowStyle Hidden -RedirectStandardOutput $log -RedirectStandardError "$log.err" | Out-Null
    $deadline = (Get-Date).AddMinutes(4)
    while ((Get-Date) -lt $deadline) {
        if (Test-Online $serial) {
            $boot = (& $adb -s $serial shell getprop sys.boot_completed 2>$null) -join ''
            if ($boot.Trim() -eq '1') {
                & $adb -s $serial shell su 0 setenforce 0 2>$null | Out-Null
                return $serial
            }
        }
        Start-Sleep -Seconds 3
    }
    throw "El emulador $a no terminó de arrancar en 4 minutos (ver $log)"
}

function Stop-Emu([string]$a) {
    $serial = Get-Serial $a
    if (Test-Online $serial) { & $adb -s $serial emu kill 2>$null | Out-Null }
}

switch ($Cmd) {
    'up' {
        $serial = Start-Emu $Avd
        Set-Content -Path (Join-Path (Get-LeaseDir $Avd) $Owner) -Value (Get-Date -Format o) -Encoding utf8
        Write-Output $serial
    }
    'down' {
        Remove-Item (Join-Path (Get-LeaseDir $Avd) $Owner) -ErrorAction SilentlyContinue
        $left = @(Get-Leases $Avd)
        if ($left.Count -eq 0) { Stop-Emu $Avd; "Apagado $Avd (sin préstamos)" }
        else { "Sigue encendido ${Avd}: lo usan $($left.Name -join ', ')" }
    }
    'status' {
        foreach ($a in $cfg.Keys) {
            $on = Test-Online (Get-Serial $a)
            $who = @(Get-Leases $a).Name -join ', '
            '{0,-12} {1,-15} {2,-10} préstamos: {3}' -f $a, (Get-Serial $a), ($(if ($on) { 'encendido' } else { 'apagado' })), ($(if ($who) { $who } else { '-' }))
        }
    }
    'reap' {
        foreach ($a in $cfg.Keys) {
            Get-Leases $a | Where-Object { $_.LastWriteTime -lt (Get-Date).AddHours(-6) } | Remove-Item
            if (@(Get-Leases $a).Count -eq 0 -and (Test-Online (Get-Serial $a))) { Stop-Emu $a; "Apagado $a (sin préstamos)" }
        }
    }
}
