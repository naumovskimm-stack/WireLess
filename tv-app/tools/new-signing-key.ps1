# Makes the key that signs the TV app, once. Keep a copy of the folder somewhere safe:
# without it, a newer version can't be installed over the old one.
# -Folder is for test keys. The build then needs WIRELESS_SIGNING_DIR set to the same folder.
param([string]$Folder = (Join-Path $env:USERPROFILE '.wireless-signing'))

$ErrorActionPreference = 'Stop'
$Folder = [IO.Path]::GetFullPath($Folder)
$store = Join-Path $Folder 'wireless-tv.p12'
$settings = Join-Path $Folder 'signing.properties'
if ((Test-Path -LiteralPath $store) -or (Test-Path -LiteralPath $settings)) {
    Write-Output "There is already a key in $Folder. Nothing was changed."
    exit 1
}
$keytool = 'C:\Program Files\Android\Android Studio\jbr\bin\keytool.exe'
if (-not (Test-Path -LiteralPath $keytool)) { throw "keytool was not found. Is Android Studio installed? ($keytool)" }

# Readable by this account only, set before anything is written into it.
[void](New-Item -ItemType Directory -Force -Path $Folder)
$me = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
& icacls.exe $Folder /inheritance:r /grant:r "*${me}:(OI)(CI)F" | Out-Null
if ($LASTEXITCODE -ne 0) { throw "Could not protect $Folder." }

$bytes = New-Object byte[] 32
[Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
$password = [Convert]::ToBase64String($bytes).Replace('+', '-').Replace('/', '_').TrimEnd('=')
$done = $false
try {
    # Handed over in the environment, so it is never on a command line.
    $env:WIRELESS_KEY_PASSWORD = $password
    & $keytool '-J-Duser.language=en' -genkeypair -keystore $store -storetype PKCS12 -alias wireless-tv `
        -keyalg RSA -keysize 4096 -validity 12000 -dname 'CN=WireLess' `
        -storepass:env WIRELESS_KEY_PASSWORD -keypass:env WIRELESS_KEY_PASSWORD
    if ($LASTEXITCODE -ne 0) { throw 'keytool could not make the key.' }
    $listing = & $keytool '-J-Duser.language=en' -list -v -keystore $store -alias wireless-tv `
        -storepass:env WIRELESS_KEY_PASSWORD
    $print = ($listing | Select-String 'SHA256:\s*([0-9A-F:]+)').Matches[0].Groups[1].Value
    $text = "storeFile=$($store.Replace('\', '/'))`nkeyAlias=wireless-tv`npassword=$password`n"
    [IO.File]::WriteAllText($settings, $text, (New-Object Text.UTF8Encoding $false))
    $done = $true
} finally {
    Remove-Item Env:WIRELESS_KEY_PASSWORD -ErrorAction SilentlyContinue
    if (-not $done) { Remove-Item -LiteralPath $store, $settings -ErrorAction SilentlyContinue }
}
Write-Output "Key folder: $Folder"
Write-Output "Certificate SHA-256: $print"
