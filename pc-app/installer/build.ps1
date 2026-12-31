# Builds WireLess-Setup.exe: the PC app and the USB driver's official installer in one file.
# Needs Rust with the MSVC build tools and the Tauri CLI 2.13.1 (cargo install tauri-cli --version 2.13.1).
param([string]$TauriCli)   # path to cargo-tauri.exe, when it is not installed into cargo
$ErrorActionPreference = 'Stop'
$pc = Split-Path $PSScriptRoot -Parent
$repo = Split-Path $pc -Parent

# The driver: the official release file, unchanged, and nothing else.
$name = 'USBip-0.9.8.1-x64.exe'
$hash = '38cad6d4432b52d5bb9409d9ad03b72fdffc4ada4cd3a48fbeca1a2752a8518a'
$download = Join-Path $PSScriptRoot 'download'
$driver = Join-Path $download $name
if (-not (Test-Path $driver)) {
    New-Item -ItemType Directory -Force $download | Out-Null
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    $ProgressPreference = 'SilentlyContinue'
    Invoke-WebRequest -UseBasicParsing "https://github.com/vadimgrn/usbip-win2/releases/download/v.0.9.8.1/$name" -OutFile $driver
}
if ((Get-FileHash $driver -Algorithm SHA256).Hash -ne $hash) { throw "$driver is not the expected file. Delete it and build again." }

# No folder names from this PC in the program, and no Visual C++ runtime needed on the other one.
$sep = [char]0x1f
$env:CARGO_ENCODED_RUSTFLAGS = @(
    '-Ctarget-feature=+crt-static',
    "--remap-path-prefix=$env:USERPROFILE=~",
    "--remap-path-prefix=$repo=wireless"
) -join $sep

Push-Location (Join-Path $pc 'src-tauri')
try {
    if ($TauriCli) { & $TauriCli tauri build --config ../installer/bundle.json }
    else { cargo tauri build --config ../installer/bundle.json }
    if ($LASTEXITCODE -ne 0) { throw 'The build failed.' }
} finally { Pop-Location }

$version = (Get-Content (Join-Path $pc 'src-tauri\tauri.conf.json') -Raw | ConvertFrom-Json).version
$target = if ($env:CARGO_TARGET_DIR) { $env:CARGO_TARGET_DIR } else { Join-Path $pc 'target' }
$out = Join-Path $target 'WireLess-Setup.exe'
Copy-Item (Join-Path $target "release\bundle\nsis\WireLess_${version}_x64-setup.exe") $out -Force
"Built $out ($version)"
