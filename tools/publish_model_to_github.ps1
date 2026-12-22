# Splits a large GGUF into <=2 GiB parts and uploads them to a GitHub Release.
# GitHub rejects release assets larger than 2 GiB, so the app downloads the
# parts sequentially and concatenates them into filesDir/models/<name>.
#
# Example:
#   .\tools\publish_model_to_github.ps1 -GgufPath C:\models\pocket-mechanic-q4_k_m.gguf
#   .\tools\publish_model_to_github.ps1 -GgufPath C:\models\pocket-mechanic-q4_k_m.gguf -Upload

param(
    [Parameter(Mandatory = $true)][string]$GgufPath,
    [string]$Repo = "Goodbrvtb/OBD-ai",
    [string]$Tag = "models",
    [long]$PartBytes = 1700000000,
    [switch]$Upload,
    [switch]$KeepParts
)

$ErrorActionPreference = "Stop"

if ($PartBytes -gt 2147483648) {
    throw "PartBytes must be <= 2 GiB (GitHub Release asset limit)."
}

$src = (Resolve-Path $GgufPath).Path
$info = Get-Item $src
$total = $info.Length
$partCount = [int][Math]::Ceiling($total / [double]$PartBytes)
if ($partCount -lt 1) { throw "Empty file: $src" }

Write-Host ("Splitting {0} ({1:N0} bytes) into {2} part(s) of {3:N0} bytes" -f $info.Name, $total, $partCount, $PartBytes)

$parts = @()
$input = [System.IO.File]::OpenRead($src)
try {
    $buf = New-Object byte[] (8MB)
    for ($i = 0; $i -lt $partCount; $i++) {
        $partPath = Join-Path $info.DirectoryName ("{0}.part{1}" -f $info.Name, ($i + 1))
        $out = [System.IO.File]::Create($partPath)
        try {
            $left = [Math]::Min($PartBytes, $total - $input.Position)
            while ($left -gt 0) {
                $want = [int][Math]::Min([long]$buf.Length, $left)
                $n = $input.Read($buf, 0, $want)
                if ($n -le 0) { throw "Unexpected end of file" }
                $out.Write($buf, 0, $n)
                $left -= $n
            }
        } finally {
            $out.Close()
        }
        $partItem = Get-Item $partPath
        $parts += $partItem
        Write-Host ("  {0}: {1:N0} bytes" -f $partItem.Name, $partItem.Length)
    }
} finally {
    $input.Close()
}

$sum = ($parts | Measure-Object Length -Sum).Sum
if ($sum -ne $total) {
    throw "Part sizes sum ($sum) != source size ($total)"
}

$partPaths = @($parts | ForEach-Object { $_.FullName })

if (-not $Upload) {
    Write-Host ""
    Write-Host "Parts are ready. Upload them to a PUBLIC GitHub Release:"
    Write-Host "  gh release create $Tag --repo $Repo --title `"On-device models`" --notes `"GGUF parts for OBD AI Scanner`""
    Write-Host ("  gh release upload {0} {1} --repo {2} --clobber" -f $Tag, ($partPaths -join " "), $Repo)
    Write-Host ""
    Write-Host "The app expects parts next to OnDeviceModelCatalog.GITHUB_MODELS_REPO/$Tag."
    exit 0
}

$gh = Get-Command gh -ErrorAction SilentlyContinue
if (-not $gh) {
    throw "GitHub CLI (gh) not found. Install it with: winget install GitHub.cli"
}

$visibility = (& gh repo view $Repo --json visibility --jq .visibility) 2>$null
if ($visibility -eq "PRIVATE") {
    Write-Warning "Repository $Repo is private: release links require auth. Make it public or pass a public -Repo."
}

& gh release view $Tag --repo $Repo *> $null
if ($LASTEXITCODE -ne 0) {
    & gh release create $Tag --repo $Repo --title "On-device models" --notes "GGUF parts for OBD AI Scanner"
    if ($LASTEXITCODE -ne 0) { throw "gh release create failed" }
}

& gh release upload $Tag @partPaths --repo $Repo --clobber
if ($LASTEXITCODE -ne 0) { throw "gh release upload failed" }

Write-Host "Uploaded: https://github.com/$Repo/releases/tag/$Tag"
if (-not $KeepParts) {
    $partPaths | ForEach-Object { Remove-Item $_ -Force }
}
