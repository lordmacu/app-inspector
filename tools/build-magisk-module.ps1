# Empaqueta el módulo Magisk de App Inspector en build\magisk\app-inspector.zip.
# Los archivos del módulo van en la raíz del zip (module.prop, *.sh, sepolicy.rule, README.md) con fin de línea LF,
# más la plantilla META-INF oficial de Magisk para que el zip sea instalable (app Magisk o `magisk --install-module`).
param([string]$OutDir)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$src = Join-Path $root 'magisk\app-inspector'
if (-not (Test-Path $src)) { throw "no existe $src" }
$out = if ($OutDir) { $OutDir } else { Join-Path $root 'build\magisk' }
New-Item -ItemType Directory -Force -Path $out | Out-Null
$zipPath = Join-Path $out 'app-inspector.zip'
Remove-Item $zipPath -Force -ErrorAction SilentlyContinue
Add-Type -AssemblyName System.IO.Compression | Out-Null
Add-Type -AssemblyName System.IO.Compression.FileSystem | Out-Null

# Plantilla oficial de instalador de módulos Magisk (delega en install_module de util_functions.sh).
$updateBinary = @'
#!/sbin/sh
umask 022
ui_print() { echo "$1"; }
require_new_magisk() {
  ui_print "*******************************"
  ui_print " Please install Magisk v20.4+! "
  ui_print "*******************************"
  exit 1
}
OUTFD=$2
ZIPFILE=$3
mount /data 2>/dev/null
[ -f /data/adb/magisk/util_functions.sh ] || require_new_magisk
. /data/adb/magisk/util_functions.sh
[ $MAGISK_VER_CODE -lt 20400 ] && require_new_magisk
install_module
exit 0
'@

$entries = [ordered]@{}
Get-ChildItem -File $src | ForEach-Object { $entries[$_.Name] = [IO.File]::ReadAllText($_.FullName) }
$entries['META-INF/com/google/android/update-binary'] = $updateBinary
$entries['META-INF/com/google/android/updater-script'] = "#MAGISK`n"

$utf8 = New-Object Text.UTF8Encoding($false)
$zip = [IO.Compression.ZipFile]::Open($zipPath, 'Create')
try {
    foreach ($name in $entries.Keys) {
        $e = $zip.CreateEntry($name, [IO.Compression.CompressionLevel]::Optimal)
        $sw = New-Object IO.StreamWriter($e.Open(), $utf8)
        try { $sw.Write(($entries[$name] -replace "`r`n", "`n")) } finally { $sw.Dispose() }
    }
} finally { $zip.Dispose() }
Write-Host "Modulo Magisk: $zipPath"
