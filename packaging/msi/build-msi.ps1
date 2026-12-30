<#
 Wraps the jpackage app image (`gradlew :distribution:appImage`) into an UNSIGNED .msi installer with jpackage (needs WiX 3.x on PATH).
 Per-user install (no administrator prompt), Start menu entry, desktop shortcut. Unlike the MSIX this installs by double-click.
 usage: build-msi.ps1 -AppImage <dir> -Version <lighthouse version> -Arch x64 -Out <dir>
#>
param(
    [Parameter(Mandatory)] [string]$AppImage,
    [Parameter(Mandatory)] [string]$Version,
    [Parameter(Mandatory)] [string]$Arch,
    [Parameter(Mandatory)] [string]$Out,
    # The numeric A.B.C jpackage wrote for the app image (build/packaging/jpackage-version.txt)
    [Parameter(Mandatory)] [string]$NumericVersion
)
$ErrorActionPreference = 'Stop'
# Fixed for ever: Windows uses it to recognise a newer Lighthouse MSI as an upgrade of an older one.
$upgradeUuid = 'ede9d1b7-e411-433d-9b7d-a0838d180ccc'
New-Item -ItemType Directory -Force -Path $Out | Out-Null
$work = Join-Path $env:RUNNER_TEMP 'msi-out'
if (Test-Path $work) { Remove-Item -Recurse -Force $work }
$jpackage = Join-Path $env:JAVA_HOME 'bin\jpackage.exe'
& $jpackage --type msi --name Lighthouse --app-image $AppImage --dest $work --app-version $NumericVersion --vendor K3D0 --description 'Lighthouse: API testing with a SQL query sandbox' --win-menu --win-menu-group Lighthouse --win-shortcut --win-per-user-install --win-dir-chooser --win-upgrade-uuid $upgradeUuid
if ($LASTEXITCODE -ne 0) { throw "jpackage --type msi failed ($LASTEXITCODE)" }
$built = Get-ChildItem $work -Filter *.msi | Select-Object -First 1
if (-not $built) { throw 'jpackage produced no .msi' }
$target = Join-Path (Resolve-Path $Out) "Lighthouse-$Version-$Arch.msi"
Move-Item -Force $built.FullName $target
Write-Host "built $target ($((Get-Item $target).Length) bytes)"
# Sanity check: an MSI is an OLE compound file (magic D0 CF 11 E0) of a plausible size.
$fs = [IO.File]::OpenRead($target); $head = New-Object byte[] 4; [void]$fs.Read($head, 0, 4); $fs.Close()
if (($head -join ',') -ne '208,207,17,224') { throw "not an MSI (header $($head -join ','))" }
if ((Get-Item $target).Length -lt 20MB) { throw 'MSI is implausibly small' }
