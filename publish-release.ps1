param(
    [Parameter(Mandatory = $true)][string]$Version,
    [string]$Repo = "leothefleo49/Onyx-Music",
    [string]$DesktopSetup = "",
    [string]$NotesFile = ""
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$releaseDir = Join-Path $root "builds\release\$Version"
New-Item -ItemType Directory -Force -Path $releaseDir | Out-Null

$apkDir = Join-Path $root "builds\release\$Version"
$assets = @()
Get-ChildItem $apkDir -Filter "*.apk" | ForEach-Object {
    if ($_.Name -notmatch $Version) {
        $newName = $_.Name -replace '1\.\d+\.\d+(\.\d+)?', $Version
        Copy-Item $_.FullName (Join-Path $apkDir $newName) -Force
    }
}
$assets += Get-ChildItem $apkDir -Filter "*.apk"

if ($DesktopSetup -and (Test-Path $DesktopSetup)) {
    $target = Join-Path $releaseDir "Onyx-Music-Desktop-$Version-x64-setup.exe"
    Copy-Item $DesktopSetup $target -Force
    $assets += Get-Item $target
} else {
    $existingSetup = Join-Path $releaseDir "Onyx-Music-Desktop-$Version-x64-setup.exe"
    if (Test-Path $existingSetup) { $assets += Get-Item $existingSetup }
}

if ($assets.Count -eq 0) { throw "No release assets found in $releaseDir" }

$shaLines = foreach ($asset in $assets) {
    $hash = (Get-FileHash $asset.FullName -Algorithm SHA256).Hash.ToLower()
    "{0}  {1}" -f $hash, $asset.Name
}
$shaFile = Join-Path $releaseDir "SHA256SUMS-$Version.txt"
$shaLines | Set-Content $shaFile -Encoding ascii
$assets += Get-Item $shaFile

$setup = Get-Item (Join-Path $releaseDir "Onyx-Music-Desktop-$Version-x64-setup.exe") -ErrorAction SilentlyContinue
if ($setup) {
    $download = "https://github.com/$Repo/releases/download/v$Version/$($setup.Name)"
    $manifest = [ordered]@{
        version = $Version
        platforms = [ordered]@{
            "windows-x86_64" = [ordered]@{
                setup = [ordered]@{
                    name = $setup.Name
                    downloadUrl = $download
                    size = $setup.Length
                }
            }
        }
    }
    $latest = Join-Path $releaseDir "latest.json"
    $json = $manifest | ConvertTo-Json -Depth 8
    [System.IO.File]::WriteAllText($latest, $json, (New-Object System.Text.UTF8Encoding($false)))
    $assets += Get-Item $latest
}

if (-not $NotesFile) {
    $candidate = Join-Path $root "release_notes_v$($Version -replace '\.', '').md"
    if (Test-Path $candidate) { $NotesFile = $candidate }
}
if (-not $NotesFile -or -not (Test-Path $NotesFile)) {
    $NotesFile = Join-Path $releaseDir "release-notes.md"
    "Onyx Music $Version" | Set-Content $NotesFile -Encoding UTF8
}

$assetArgs = $assets | ForEach-Object { $_.FullName }
gh release create "v$Version" @assetArgs --repo $Repo --title "Onyx Music $Version" --notes-file $NotesFile --latest --target main
Write-Host "Published v$Version to $Repo"
