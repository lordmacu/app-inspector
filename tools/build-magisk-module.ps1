# Empaqueta el módulo Magisk de App Inspector en build\magisk\app-inspector.zip.
# Los archivos del módulo van en la raíz del zip (module.prop, *.sh, sepolicy.rule, README.md) con fin de línea LF,
# más la plantilla META-INF oficial de Magisk para que el zip sea instalable (app Magisk o `magisk --install-module`).
param([string]$OutDir, [string]$Apk)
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

# APK firmado del Inspector: su huella (SHA-256 del certificado) se fija en el módulo y el APK viaja como verifier.apk
# (su dex trae com.lordmacu.inspector.daemon.ApkCert, que service.sh usa para verificar el APK instalado).
if (-not $Apk) { $Apk = Join-Path $root 'app/build/outputs/apk/debug/app-debug.apk' }
if (-not (Test-Path $Apk)) { throw "no existe el APK $Apk (compila :app:assembleDebug o pasa -Apk)" }
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
$apksigner = Get-ChildItem (Join-Path $sdk 'build-tools') -Recurse -Filter apksigner.bat -ErrorAction SilentlyContinue | Sort-Object FullName -Descending | Select-Object -First 1
if (-not $apksigner) { throw "no hay apksigner en $sdkuild-tools" }
$certOut = & $apksigner.FullName verify --print-certs $Apk 2>&1
$m = $certOut | Select-String 'certificate SHA-256 digest: ([0-9a-fA-F]{64})' | Select-Object -First 1
if (-not $m) { throw "apksigner no dio la huella de $Apk`n$certOut" }
$certSha = $m.Matches[0].Groups[1].Value.ToLower()
Write-Host "Huella del certificado: $certSha"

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
$entries['cert.sha256'] = $certSha + "`n"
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
    $e = $zip.CreateEntry('verifier.apk', [IO.Compression.CompressionLevel]::NoCompression)
    $st = $e.Open(); try { $b = [IO.File]::ReadAllBytes((Resolve-Path $Apk)); $st.Write($b, 0, $b.Length) } finally { $st.Dispose() }
} finally { $zip.Dispose() }
Write-Host "Modulo Magisk: $zipPath"
