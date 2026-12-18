<#
 Makes Lighthouse-<version>.msixbundle (x64 + arm64) and Lighthouse-<version>.msixupload (the bundle in a zip) from the two .msix files in <Dir>.
 usage: bundle-msix.ps1 -Dir <dir with Lighthouse-<version>-x64.msix and -arm64.msix> -Version <lighthouse version> -MsixVersion <A.B.C.0>
#>
param(
    [Parameter(Mandatory)] [string]$Dir,
    [Parameter(Mandatory)] [string]$Version,
    [Parameter(Mandatory)] [string]$MsixVersion
)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\common.ps1"
$makeappx = Find-MakeAppx
$Dir = (Resolve-Path $Dir).Path
$stage = Join-Path ([IO.Path]::GetTempPath()) ("msix-bundle-" + [guid]::NewGuid())
New-Item -ItemType Directory -Path $stage | Out-Null
foreach ($a in 'x64', 'arm64') {
    $f = Join-Path $Dir "Lighthouse-$Version-$a.msix"
    if (-not (Test-Path $f)) { throw "missing $f" }
    Copy-Item $f $stage
}
$bundle = Join-Path $Dir "Lighthouse-$Version.msixbundle"
if (Test-Path $bundle) { Remove-Item $bundle }
& $makeappx bundle /d $stage /p $bundle /bv $MsixVersion /o
if ($LASTEXITCODE -ne 0) { throw "makeappx bundle failed with exit code $LASTEXITCODE" }
# Partner Center accepts a .msixupload: a zip holding the bundle (symbols are optional).
$upload = Join-Path $Dir "Lighthouse-$Version.msixupload"
if (Test-Path $upload) { Remove-Item $upload }
$zip = "$upload.zip"
Compress-Archive -Path $bundle -DestinationPath $zip -Force
Move-Item $zip $upload
Get-ChildItem $Dir | Format-Table Name, Length -AutoSize
Remove-Item -Recurse -Force $stage
