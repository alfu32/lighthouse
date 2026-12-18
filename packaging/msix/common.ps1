# Shared by build-msix.ps1 and bundle-msix.ps1.
function Find-MakeAppx {
    $roots = @("${env:ProgramFiles(x86)}\Windows Kits\10\bin", "$env:ProgramFiles\Windows Kits\10\bin") | Where-Object { Test-Path $_ }
    $found = foreach ($r in $roots) {
        foreach ($arch in 'x64', 'arm64') {
            Get-ChildItem -Path $r -Directory -Filter '10.*' -ErrorAction SilentlyContinue | ForEach-Object {
                $exe = Join-Path $_.FullName "$arch\makeappx.exe"
                if (Test-Path $exe) { [pscustomobject]@{ Version = [version]$_.Name; Arch = $arch; Path = $exe } }
            }
        }
    }
    if (-not $found) { throw "makeappx.exe not found under the Windows SDK folders $($roots -join ', ')" }
    # newest SDK first; prefer the x64 build of it (it also runs on Windows on ARM through emulation)
    ($found | Sort-Object @{ Expression = 'Version'; Descending = $true }, @{ Expression = { if ($_.Arch -eq 'x64') { 0 } else { 1 } } } | Select-Object -First 1).Path
}
