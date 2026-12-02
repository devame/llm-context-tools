$ErrorActionPreference = "Stop"

$Repository = "devame/llm-context-tools"
$Version = if ($env:LLM_CONTEXT_VERSION) { $env:LLM_CONTEXT_VERSION } else { "latest" }
$InstallDir = if ($env:LLM_CONTEXT_INSTALL_DIR) {
    $env:LLM_CONTEXT_INSTALL_DIR
} else {
    Join-Path $env:LOCALAPPDATA "Programs\llm-context"
}

if ($env:LLM_CONTEXT_RELEASE_URL) {
    $ReleaseUrl = $env:LLM_CONTEXT_RELEASE_URL.TrimEnd("/")
} elseif ($Version -eq "latest") {
    $ReleaseUrl = "https://github.com/$Repository/releases/latest/download"
} else {
    $ReleaseUrl = "https://github.com/$Repository/releases/download/v$Version"
}

try {
    $JavaLine = (& java -version 2>&1 | Select-Object -First 1).ToString()
} catch {
    throw "Java 23 or newer is required but java was not found on PATH"
}
if ($JavaLine -notmatch 'version "(?:1\.)?(\d+)') {
    throw "Could not determine the Java version from: $JavaLine"
}
if ([int]$Matches[1] -lt 23) {
    throw "Java 23 or newer is required; found Java $($Matches[1])"
}

$TempDir = Join-Path ([System.IO.Path]::GetTempPath()) ("llm-context-install-" + [guid]::NewGuid())
New-Item -ItemType Directory -Path $TempDir | Out-Null

function Receive-File([string]$Source, [string]$Destination) {
    $Uri = [uri]$Source
    if ($Uri.IsFile) {
        Copy-Item -LiteralPath $Uri.LocalPath -Destination $Destination
    } else {
        Invoke-WebRequest -UseBasicParsing -Uri $Source -OutFile $Destination
    }
}

try {
    $JarDownload = Join-Path $TempDir "llm-context.jar"
    $ChecksumDownload = Join-Path $TempDir "llm-context.jar.sha256"
    $GuideDownload = Join-Path $TempDir "USER-GUIDE.md"
    $GuideChecksumDownload = Join-Path $TempDir "USER-GUIDE.md.sha256"
    Write-Host "Downloading llm-context $Version..."
    Receive-File "$ReleaseUrl/llm-context.jar" $JarDownload
    Receive-File "$ReleaseUrl/llm-context.jar.sha256" $ChecksumDownload
    Receive-File "$ReleaseUrl/USER-GUIDE.md" $GuideDownload
    Receive-File "$ReleaseUrl/USER-GUIDE.md.sha256" $GuideChecksumDownload

    $ExpectedHash = ((Get-Content -Raw $ChecksumDownload).Trim() -split '\s+')[0].ToLowerInvariant()
    $ActualHash = (Get-FileHash -Algorithm SHA256 $JarDownload).Hash.ToLowerInvariant()
    if (-not $ExpectedHash -or $ExpectedHash -ne $ActualHash) {
        throw "Release checksum verification failed"
    }
    $ExpectedGuideHash = ((Get-Content -Raw $GuideChecksumDownload).Trim() -split '\s+')[0].ToLowerInvariant()
    $ActualGuideHash = (Get-FileHash -Algorithm SHA256 $GuideDownload).Hash.ToLowerInvariant()
    if (-not $ExpectedGuideHash -or $ExpectedGuideHash -ne $ActualGuideHash) {
        throw "User guide checksum verification failed"
    }

    if (-not (Test-Path $InstallDir)) {
        New-Item -ItemType Directory -Path $InstallDir | Out-Null
    }
    Copy-Item -LiteralPath $JarDownload -Destination (Join-Path $InstallDir "llm-context.jar") -Force
    Copy-Item -LiteralPath $GuideDownload -Destination (Join-Path $InstallDir "USER-GUIDE.md") -Force

    $Launcher = Join-Path $InstallDir "llm-context.cmd"
    $LauncherBody = "@echo off`r`nset `"LLM_CONTEXT_INSTALL_DIR=%~dp0`"`r`njava --enable-native-access=ALL-UNNAMED -XX:TieredStopAtLevel=1 -jar `"%~dp0llm-context.jar`" %*`r`n"
    Set-Content -Encoding Ascii -NoNewline -Path $Launcher -Value $LauncherBody

    if ($env:LLM_CONTEXT_SKIP_PATH_UPDATE -notmatch '^(1|true|yes)$') {
        $UserPath = [Environment]::GetEnvironmentVariable("Path", "User")
        $PathEntries = @($UserPath -split ';' | Where-Object { $_ })
        if ($PathEntries -notcontains $InstallDir) {
            $NewPath = (@($PathEntries) + $InstallDir) -join ';'
            [Environment]::SetEnvironmentVariable("Path", $NewPath, "User")
        }
        if (($env:Path -split ';') -notcontains $InstallDir) {
            $env:Path = "$InstallDir;$env:Path"
        }
    }

    $InstalledVersion = & $Launcher version
    if ($LASTEXITCODE -ne 0) {
        throw "Installed launcher failed its version check"
    }
    Write-Host "Installed llm-context $InstalledVersion at $Launcher"
    Write-Host "Installed user guide at $(Join-Path $InstallDir 'USER-GUIDE.md')"
    Write-Host "Run 'llm-context doctor' to check runtime capabilities."
} finally {
    if (Test-Path -LiteralPath $TempDir) {
        Remove-Item -Recurse -Force -LiteralPath $TempDir
    }
}
