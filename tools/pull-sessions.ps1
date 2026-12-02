# Baja los .inspector exportados de una app: tools\pull-sessions.ps1 -Pkg <paquete> [-Out <carpeta>] [-Serial <serie>] [-KeepDevice]
# Origen: /sdcard/Documents/AppInspector/<pkg>/ del dispositivo. Sin -Serial ni $env:ANDROID_SERIAL presta un emulador con emu.ps1
# (turno exclusivo) y lo suelta al terminar.
param([Parameter(Mandatory)][string]$Pkg, [string]$Out = '.', [string]$Serial = '', [switch]$KeepDevice)
$ErrorActionPreference = 'Stop'
if ($Pkg -notmatch '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$') { Write-Host "paquete no valido: $Pkg"; exit 2 }
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
$leased = $false
try {
    if (-not $Serial) { $Serial = $env:ANDROID_SERIAL }
    if (-not $Serial) {
        $o = @(& "$PSScriptRoot\emu.ps1" up -Avd inspector_2 -Owner "pull-sessions-$PID")
        $Serial = @($o | Where-Object { "$_" -match '^emulator-\d+$' } | Select-Object -Last 1)[0]
        if (-not $Serial) { throw "emu.ps1 up no devolvio un serial: $($o -join ' ')" }
        $leased = $true
    }
    $src = "/sdcard/Documents/AppInspector/$Pkg"
    $files = @(& $adb -s $Serial shell "ls $src" 2>$null | ForEach-Object { "$_".Trim() } | Where-Object { $_ -like '*.inspector' })
    if ($files.Count -eq 0) { Write-Host "no hay archivos .inspector en $src"; exit 1 }
    New-Item -ItemType Directory -Force $Out | Out-Null
    foreach ($f in $files) {
        & $adb -s $Serial pull "$src/$f" (Join-Path $Out $f) | Out-Null
        Write-Host (Join-Path $Out $f)
    }
} finally {
    if ($leased -and -not $KeepDevice) { & "$PSScriptRoot\emu.ps1" down }
}
