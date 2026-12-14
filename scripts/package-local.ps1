param(
    [string]$Gradle = "",
    [string]$FromApks = "",
    [string]$Python = "python",
    [switch]$SkipBuild,
    [string]$OutputDirectory = "",
    [switch]$IncludeSpen
)
$ErrorActionPreference = "Stop"
$repo = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
Set-Location $repo

$hostVersion = Get-Content "lab-version.properties" -Raw | ConvertFrom-StringData
$modules = $hostVersion.moduleIds.Split(",")
if ($IncludeSpen -or $env:LAB_SPEN_SDK_DIR) { $modules += "spen" }
$code = $hostVersion.hostVersionCode
$version = $hostVersion.hostVersionName
$out = if ($OutputDirectory) { $OutputDirectory } else { Join-Path $repo "dist-local" }

if (-not $SkipBuild -and -not $FromApks) {
    if (-not $Gradle) {
        $cmd = Get-Command gradle -ErrorAction SilentlyContinue
        if (-not $cmd) { throw "gradle not found. Pass -Gradle <path-to-gradle.bat>." }
        $Gradle = $cmd.Source
    }
    $tasks = @(":app:assembleDebug") + ($modules | ForEach-Object { ":$($_):assembleDebug" })
    & $Gradle "-PincludeMockModules=false" @tasks "--console=plain"
    if ($LASTEXITCODE -ne 0) { throw "Gradle build failed." }
}

if (Test-Path $out) { throw "Output already exists: $out. Select a new folder with -OutputDirectory." }
New-Item -ItemType Directory -Path $out | Out-Null

if ($FromApks) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead((Resolve-Path $FromApks))
    $wanted = @("base") + $modules
    try {
        foreach ($entry in $zip.Entries) {
            if ($entry.FullName -match '^splits/([a-z][a-z0-9_]{0,39})-master\.apk$' -and $wanted -contains $matches[1]) {
                $target = Join-Path $out "DexAdvanced-$($matches[1]).apk"
                [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $target, $true)
            }
        }
    } finally { $zip.Dispose() }
    foreach ($id in $wanted) {
        if (-not (Test-Path (Join-Path $out "DexAdvanced-$id.apk"))) { throw "APK set is missing module '$id'." }
    }
} else {
    Copy-Item "app\build\outputs\apk\debug\app-debug.apk" (Join-Path $out "DexAdvanced-base.apk")
    foreach ($module in $modules) {
        Copy-Item "$module\build\outputs\apk\debug\$module-debug.apk" (Join-Path $out "DexAdvanced-$module.apk")
    }
}

$sdk = $env:ANDROID_HOME
if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
if (-not $sdk) { $sdk = Join-Path $env:LOCALAPPDATA "Android\Sdk" }
$aapt = $null
if ($sdk) {
    $aapt = Get-ChildItem (Join-Path $sdk "build-tools") -Directory -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending |
        ForEach-Object { Join-Path $_.FullName "aapt2.exe" } |
        Where-Object { Test-Path $_ } |
        Select-Object -First 1
}

function Assert-Apk([string]$apk, [string]$split) {
    $badging = & $aapt dump badging $apk 2>$null
    if ($LASTEXITCODE -ne 0 -or -not ($badging -match "^package: name='com.dexadvanced.app' versionCode='$code' versionName='$version'")) {
        throw "${apk}: expected DeX Advanced package $version (code $code)"
    }
    if ($split -eq "base") {
        if ($badging -match "^package:.* split=") { throw "${apk}: expected Base APK" }
        if (-not ($badging -match "launchable-activity:")) { throw "${apk}: base has no launcher activity" }
    } else {
        if (-not ($badging -match "split='$split'")) { throw "${apk}: expected split '$split'" }
        if ($badging -match "launchable-activity:") { throw "${apk}: split must not declare a launcher activity" }
    }
}

if (-not $aapt) { throw "Android build-tools with aapt2 and apksigner are required." }
$apksigner = Join-Path (Split-Path $aapt) "apksigner.bat"
$baseCert = $null
foreach ($module in @("base") + $modules) {
    $apk = Join-Path $out "DexAdvanced-$module.apk"
    Assert-Apk $apk $module
    $verify = & $apksigner verify --print-certs $apk
    if ($LASTEXITCODE -ne 0) { throw "Invalid signature: $apk" }
    $cert = ($verify | Select-String "^Signer #1 certificate SHA-256 digest: ([0-9a-f]{64})$").Matches.Groups[1].Value
    if (-not $cert) { throw "Missing signer: $apk" }
    if ($baseCert -and $cert -ne $baseCert) { throw "Signer differs from Base: $apk" }
    $baseCert = $cert
}
& $Python "scripts/lab-catalog.py" generate $out local $baseCert local
if ($LASTEXITCODE -ne 0) { throw "Could not generate local catalog." }

Get-ChildItem $out -Filter *.apk | Get-FileHash -Algorithm SHA256 |
    ForEach-Object { "$($_.Hash.ToLowerInvariant())  $([System.IO.Path]::GetFileName($_.Path))" } |
    Set-Content (Join-Path $out "SHA256SUMS.txt") -Encoding ASCII

$mode = if ($baseCert) { "debug/temporary Lab signature" } else { "unknown (aapt2 unavailable)" }
@(
    "Version: $version (versionCode $code)",
    "Signing: $mode",
    "Signer SHA-256: $baseCert",
    "Built from: $(git rev-parse HEAD)",
    "Modules: $($modules -join ', ')",
    "",
    "Install the base and selected splits together with adb install-multiple. The local build has no online catalog."
) | Set-Content (Join-Path $out "BUILD-INFO.txt") -Encoding UTF8

Write-Host "Packaged $($modules.Count + 1) APKs into $out"


