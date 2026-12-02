# Comprueba que el dex release de la fixture conserva la cadena Cadena.a->b->c y la llamada a Origen.token
# (R8 no debe plegarlas: los e2e de la fase 6 dependen de ellas). Uso: tools\check-fixture-dex.ps1 [-Apk <ruta>]
param([string]$Apk = (Join-Path (Split-Path $PSScriptRoot -Parent) 'fixture\build\outputs\apk\release\fixture-release.apk'))
$ErrorActionPreference = 'Stop'
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$bt = Get-ChildItem "$sdk\build-tools" -Directory | Sort-Object Name | Select-Object -Last 1
$dexdump = Join-Path $bt.FullName 'dexdump.exe'
$tmp = Join-Path ([IO.Path]::GetTempPath()) "fxdex-$PID"
New-Item -ItemType Directory -Force $tmp | Out-Null
try {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    [IO.Compression.ZipFile]::ExtractToDirectory($Apk, $tmp)
    $txt = ''
    foreach ($d in Get-ChildItem $tmp -Filter 'classes*.dex') { $txt += (& $dexdump -d $d.FullName) -join "`n" }
    function Body([string]$m) {
        $r = [regex]::Match($txt, "\] com\.lordmacu\.fixture\.analisis\.$([regex]::Escape($m)):\(.*?\n(.*?)(?=\n\s*catches)", 'Singleline')
        if (-not $r.Success) { throw "falta el metodo $m en el dex" }
        $r.Groups[1].Value
    }
    $fail = @()
    if ((Body 'Cadena.a') -notmatch 'Cadena;\.b:') { $fail += 'Cadena.a no invoca Cadena.b' }
    if ((Body 'Cadena.b') -notmatch 'Cadena;\.c:') { $fail += 'Cadena.b no invoca Cadena.c' }
    $null = Body 'Cadena.c'; $null = Body 'Origen.token'
    if ($txt -notmatch 'Origen;\.token:') { $fail += 'nadie invoca Origen.token' }
    if ($fail) { throw ($fail -join '; ') }
    Write-Host 'check-fixture-dex OK: Cadena.a->b->c y Origen.token presentes'
} finally { Remove-Item $tmp -Recurse -Force -ErrorAction SilentlyContinue }
