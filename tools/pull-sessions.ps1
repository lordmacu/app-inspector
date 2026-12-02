# Baja los .inspector exportados de una app: tools\pull-sessions.ps1 -Pkg <paquete> [-Out <carpeta>] [-Serial <serie>]
# Origen: /sdcard/Documents/AppInspector/<pkg>/ del dispositivo. Serie por defecto: $env:ANDROID_SERIAL.
param([Parameter(Mandatory)][string]$Pkg, [string]$Out = '.', [string]$Serial = '')
$ErrorActionPreference = 'Stop'
if ($Pkg -notmatch '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$') { Write-Host "paquete no valido: $Pkg"; exit 2 }
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
if (-not $Serial) { $Serial = if ($env:ANDROID_SERIAL) { $env:ANDROID_SERIAL } else { 'emulator-5556' } }
$src = "/sdcard/Documents/AppInspector/$Pkg"
$files = @(& $adb -s $Serial shell "ls $src" 2>$null | ForEach-Object { "$_".Trim() } | Where-Object { $_ -like '*.inspector' })
if ($files.Count -eq 0) { Write-Host "no hay archivos .inspector en $src"; exit 1 }
New-Item -ItemType Directory -Force $Out | Out-Null
foreach ($f in $files) {
    & $adb -s $Serial pull "$src/$f" (Join-Path $Out $f) | Out-Null
    Write-Host (Join-Path $Out $f)
}
