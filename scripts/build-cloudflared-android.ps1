$ErrorActionPreference = 'Stop'

$version = '2026.11.2'
$expectedCommit = 'dc57315806d5faa8715f728fd37b5302c81c467b'
$source = Join-Path ([System.IO.Path]::GetTempPath()) "cloudflared-$version"
$binary = Join-Path ([System.IO.Path]::GetTempPath()) "cloudflared-$version-android-arm64"
$destination = Join-Path $PSScriptRoot '..\android\companion\src\main\assets\cloudflared\arm64-v8a\cloudflared.gz'

if (-not (Test-Path (Join-Path $source '.git'))) {
    git clone --depth 1 --branch $version https://github.com/cloudflare/cloudflared.git $source
    if ($LASTEXITCODE -ne 0) { throw 'Could not clone the pinned cloudflared release.' }
}

$actualCommit = (git -C $source rev-parse HEAD).Trim()
if ($LASTEXITCODE -ne 0 -or $actualCommit -ne $expectedCommit) {
    throw "Expected cloudflared commit $expectedCommit, found $actualCommit."
}

$previousGoos = $env:GOOS
$previousGoarch = $env:GOARCH
$previousCgo = $env:CGO_ENABLED
try {
    $env:GOOS = 'android'
    $env:GOARCH = 'arm64'
    $env:CGO_ENABLED = '0'
    Push-Location $source
    try {
        go build -trimpath -ldflags='-s -w' -o $binary ./cmd/cloudflared
        if ($LASTEXITCODE -ne 0) { throw 'The Android cloudflared build failed.' }
    } finally {
        Pop-Location
    }

    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $destination) | Out-Null
    $binaryStream = [System.IO.File]::OpenRead($binary)
    try {
        $compressedStream = [System.IO.File]::Create($destination)
        try {
            $gzipStream = [System.IO.Compression.GZipStream]::new($compressedStream, [System.IO.Compression.CompressionLevel]::Optimal)
            try { $binaryStream.CopyTo($gzipStream) } finally { $gzipStream.Dispose() }
        } finally { $compressedStream.Dispose() }
    } finally { $binaryStream.Dispose() }
} finally {
    $env:GOOS = $previousGoos
    $env:GOARCH = $previousGoarch
    $env:CGO_ENABLED = $previousCgo
}

Get-FileHash -LiteralPath $binary -Algorithm SHA256
Get-FileHash -LiteralPath $destination -Algorithm SHA256
