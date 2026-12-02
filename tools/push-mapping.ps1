# Sube el mapping.txt de R8 de una app al Inspector del dispositivo (consulta `mapping` de @inspector.app).
# Uso: tools\push-mapping.ps1 -Pkg com.lordmacu.fixture -Mapping fixture\build\outputs\mapping\release\mapping.txt [-Version 1.0] [-Serial emulator-5556]
# Sin -Version usa el versionName instalado de la app. Requiere el servicio de accesibilidad del Inspector activo.
param([Parameter(Mandatory = $true)][string]$Pkg, [Parameter(Mandatory = $true)][string]$Mapping, [string]$Version = '', [string]$Serial = '')
$ErrorActionPreference = 'Stop'
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$adb = "$sdk\platform-tools\adb.exe"
if (-not $Serial) { $Serial = if ($env:ANDROID_SERIAL) { $env:ANDROID_SERIAL } else { 'emulator-5556' } }
$env:ANDROID_SERIAL = $Serial
if (-not (Test-Path $Mapping)) { Write-Host "no existe $Mapping"; exit 1 }
if ($Pkg -notmatch '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$') { Write-Host "paquete no válido: $Pkg"; exit 2 }
if (-not $Version) {
    $m = (& $adb -s $Serial shell "dumpsys package $Pkg") | Select-String -Pattern 'versionName=(.+)$' | Select-Object -First 1
    if (-not $m) { Write-Host "no pude leer la versión de $Pkg (¿instalada?); pásala con -Version"; exit 1 }
    $Version = $m.Matches[0].Groups[1].Value.Trim()   # versionName puede llevar espacios
}
if ($Version.Length -lt 1 -or $Version.Length -gt 64 -or $Version -match '[\x00-\x1f]') { Write-Host "versión no válida: $Version"; exit 2 }
# la versión viaja codificada con %XX (espacios, '+'...): el Inspector la decodifica
# ('~' no lo escapa EscapeDataString y ni ctl.ps1 ni el Inspector lo aceptan crudo)
$VersionEnc = [uri]::EscapeDataString($Version).Replace('~', '%7E')
$remote = "/data/local/tmp/mapping-$Pkg.txt"
try {
    & $adb -s $Serial push $Mapping $remote | Out-Null
    if ($LASTEXITCODE -ne 0) { Write-Host "adb push falló"; exit 1 }
    $out = & "$PSScriptRoot\ctl.ps1" mapping $Pkg $VersionEnc $remote
    $code = $LASTEXITCODE
    Write-Host ($out -join "`n")
    if ($code -eq 0 -and "$out" -match '"classes":(\d+)') { Write-Host "ok $($Matches[1]) clases ($Pkg $Version)" }
    exit $code
} finally {
    & $adb -s $Serial shell "rm -f $remote" | Out-Null
}
