<#
 Packs a layout folder made by `gradlew :distribution:msixLayout` into an UNSIGNED .msix (the Microsoft Store signs it) and
 checks it with an unpack round trip.
 usage: build-msix.ps1 -Layout <dir> -Version <lighthouse version> -Arch x64|arm64 -Out <dir>
#>
param(
    [Parameter(Mandatory)] [string]$Layout,
    [Parameter(Mandatory)] [string]$Version,
    [Parameter(Mandatory)] [ValidateSet('x64', 'arm64')] [string]$Arch,
    [Parameter(Mandatory)] [string]$Out
)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\common.ps1"
$makeappx = Find-MakeAppx
Write-Host "makeappx: $makeappx"
New-Item -ItemType Directory -Force -Path $Out | Out-Null
$msix = Join-Path (Resolve-Path $Out) "Lighthouse-$Version-$Arch.msix"
if (Test-Path $msix) { Remove-Item $msix }

Write-Host "== layout"
Get-ChildItem $Layout | Format-Table Name, Length -AutoSize
$manifest = Get-Content (Join-Path $Layout 'AppxManifest.xml') -Raw
Write-Host $manifest

# The manifest names logos without qualifiers (Assets\StoreLogo.png); the files carry them (StoreLogo.scale-200.png).
# resources.pri is the index that maps one to the other: MakePri builds it from the layout. Without it MakeAppx reports
# the logos as missing. If MakePri is not there or fails, plain copies of the 100% files under the unqualified names make
# the package valid (Windows then scales that one image).
$makepri = Join-Path (Split-Path $makeappx) 'makepri.exe'
$priOk = $false
if (Test-Path $makepri) {
    $priConfig = Join-Path ([IO.Path]::GetTempPath()) ("priconfig-" + [guid]::NewGuid() + ".xml")
    & $makepri createconfig /cf $priConfig /dq en-US /o
    if ($LASTEXITCODE -eq 0) {
        & $makepri new /pr $Layout /cf $priConfig /mn (Join-Path $Layout 'AppxManifest.xml') /of (Join-Path $Layout 'resources.pri') /o
        if ($LASTEXITCODE -eq 0 -and (Test-Path (Join-Path $Layout 'resources.pri'))) { $priOk = $true }
    }
    Remove-Item $priConfig -ErrorAction SilentlyContinue
}
if ($priOk) { Write-Host "resources.pri: built by MakePri" }
else {
    Write-Warning "MakePri did not produce resources.pri: using unqualified copies of the 100% logos"
    Get-ChildItem (Join-Path $Layout 'Assets') -Filter '*.scale-100.png' | ForEach-Object {
        Copy-Item $_.FullName (Join-Path $_.DirectoryName ($_.Name -replace '\.scale-100\.png$', '.png')) -Force
    }
}

# MakeAppx validates the manifest against the schema and that every referenced file exists: no /nv.
& $makeappx pack /d $Layout /p $msix /o
if ($LASTEXITCODE -ne 0) { throw "makeappx pack failed with exit code $LASTEXITCODE" }
Write-Host ("{0}: {1:N1} MB" -f $msix, ((Get-Item $msix).Length / 1MB))

Write-Host "== unpack round trip"
$check = Join-Path ([IO.Path]::GetTempPath()) ("msix-check-" + [guid]::NewGuid())
& $makeappx unpack /p $msix /d $check /o
if ($LASTEXITCODE -ne 0) { throw "makeappx unpack failed with exit code $LASTEXITCODE" }
foreach ($f in 'AppxManifest.xml', 'App\lighthouse.exe', 'App\lh.exe', 'Assets\StoreLogo.scale-100.png') {
    if (-not (Test-Path (Join-Path $check $f))) { throw "unpacked package lacks $f" }
}
[xml]$x = Get-Content (Join-Path $check 'AppxManifest.xml') -Raw
$id = $x.Package.Identity
if ($id.Name -ne 'K3D0.lighthouse-ce' -or $id.Publisher -ne 'CN=7F0CBC95-8035-4AF2-9B17-C38D58351CE5' -or $id.ProcessorArchitecture -ne $Arch) {
    throw "unexpected identity: $($id.Name) / $($id.Publisher) / $($id.ProcessorArchitecture)"
}
Write-Host "identity ok: $($id.Name) $($id.Version) $($id.ProcessorArchitecture)"
Remove-Item -Recurse -Force $check
