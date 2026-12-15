<#
.SYNOPSIS
    Builds Fabricate and publishes it to Modrinth and CurseForge.

.DESCRIPTION
    Local replacement for .github/workflows/publish.yml, for when GitHub Actions
    can't run. Steps:
      1. Read the version from build.gradle.
      2. Run gradlew build (unless -SkipBuild).
      3. Find build\libs\fabricate-<version>.jar.
      4. Look up both projects and stop if Modrinth already has this version.
      5. Build the changelog from git commits (unless one is given).
      6. Upload to Modrinth, then CurseForge.

    Tokens are read from environment variables and never printed or written
    into the repo.

.SETUP
    Store the tokens once as user environment variables, then open a NEW terminal:
      setx MODRINTH_TOKEN "your-modrinth-token"
      setx CURSEFORGE_TOKEN "your-curseforge-token"
    Modrinth token: Settings -> Personal access tokens, with "Create versions" scope.
    CurseForge token: CurseForge author account -> API Tokens.

.EXAMPLES
    .\scripts\publish.ps1                          # build and publish
    .\scripts\publish.ps1 -DryRun                  # build and check, upload nothing
    .\scripts\publish.ps1 -SkipBuild               # publish the jar already in build\libs
    .\scripts\publish.ps1 -VersionType beta        # publish as a beta
    .\scripts\publish.ps1 -ChangelogFile notes.md  # changelog from a file
#>
[CmdletBinding()]
param(
    [switch]$SkipBuild,
    [switch]$DryRun,
    [ValidateSet('release', 'beta', 'alpha')]
    [string]$VersionType = 'release',
    [string]$Changelog = '',
    [string]$ChangelogFile = '',

    # Modrinth project slug (from modrinth.com/mod/<slug>).
    [string]$ModrinthProject = 'fabricate_',

    # CurseForge numeric project ID (from the "About Project" sidebar).
    [int]$CurseForgeProject = 1549672,

    [string]$GameVersion = '1.20.1',
    [string]$Loader = 'Forge',
    [string]$JavaVersionName = 'Java 17',

    # Skip the name lookup and pass CurseForge game version IDs directly,
    # e.g. -CurseForgeGameVersionIds 9990,7498,10000. Use only if the lookup fails.
    [int[]]$CurseForgeGameVersionIds = @(),

    # Dry runs only: ignore "Modrinth already has this version" so the
    # CurseForge checks can be exercised before a version bump.
    [switch]$SkipDuplicateCheck
)

$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root

$UserAgent = 'fabricate-publish-script'
$ModrinthApi = 'https://api.modrinth.com/v2'
$CurseForgeApi = 'https://minecraft.curseforge.com/api'

function Fail($message) {
    Write-Host "ERROR: $message" -ForegroundColor Red
    exit 1
}

function Step($message) {
    Write-Host "`n==> $message" -ForegroundColor Cyan
}

function Write-Utf8($path, $text) {
    [System.IO.File]::WriteAllText($path, $text, (New-Object System.Text.UTF8Encoding $false))
}

# Sends a multipart POST with curl.exe (ships with Windows 10/11). Returns status and body.
function Invoke-Multipart($url, $headers, $formParts) {
    $args_ = @('-sS', '-w', "`n%{http_code}", '-X', 'POST', $url)
    foreach ($h in $headers.GetEnumerator()) { $args_ += @('-H', "$($h.Key): $($h.Value)") }
    foreach ($f in $formParts) { $args_ += @('-F', $f) }

    $raw = & curl.exe @args_
    if ($LASTEXITCODE -ne 0) { throw "curl failed with exit code $LASTEXITCODE" }

    $lines = @($raw)
    $status = [int]$lines[-1]
    $body = ($lines[0..($lines.Count - 2)]) -join "`n"
    return [pscustomobject]@{ Status = $status; Body = $body }
}

# ---------------------------------------------------------------------------
# 1. Version
# ---------------------------------------------------------------------------
Step "Reading version from build.gradle"
$gradle = Get-Content 'build.gradle' -Raw
if ($gradle -notmatch "(?m)^version\s*=\s*'([^']+)'") {
    Fail "Could not find a version = '...' line in build.gradle"
}
$version = $Matches[1]
Write-Host "Version: $version"

# ---------------------------------------------------------------------------
# 2. Tokens
# ---------------------------------------------------------------------------
# A terminal opened before `setx` ran won't see the new variables, so fall back
# to the user's stored environment variables.
function Get-Token($name) {
    $value = [Environment]::GetEnvironmentVariable($name, 'Process')
    if (-not $value) { $value = [Environment]::GetEnvironmentVariable($name, 'User') }
    return $value
}
$modToken = Get-Token 'MODRINTH_TOKEN'
$cfToken = Get-Token 'CURSEFORGE_TOKEN'
if ($SkipDuplicateCheck -and -not $DryRun) {
    Fail "-SkipDuplicateCheck only works together with -DryRun."
}
if (-not $DryRun) {
    if (-not $modToken) { Fail "MODRINTH_TOKEN is not set. See the SETUP section at the top of this script." }
    if (-not $cfToken) { Fail "CURSEFORGE_TOKEN is not set. See the SETUP section at the top of this script." }
}

# ---------------------------------------------------------------------------
# 3. Build
# ---------------------------------------------------------------------------
if (-not $SkipBuild) {
    Step "Building with gradlew build"
    & .\gradlew.bat build
    if ($LASTEXITCODE -ne 0) { Fail "Gradle build failed (exit code $LASTEXITCODE)" }
}

# ---------------------------------------------------------------------------
# 4. Find the jar
# ---------------------------------------------------------------------------
Step "Locating the jar"
$jar = Get-ChildItem 'build\libs' -Filter "fabricate-$version.jar" -ErrorAction SilentlyContinue
if (-not $jar) {
    Fail "build\libs\fabricate-$version.jar not found. Check that build.gradle's version matches the jar you built."
}
$jarPath = $jar.FullName
Write-Host "Jar: $jarPath"

# ---------------------------------------------------------------------------
# 5. Look up projects, and refuse duplicate versions
# ---------------------------------------------------------------------------
Step "Checking Modrinth project '$ModrinthProject'"
$modHeaders = @{ 'User-Agent' = $UserAgent }
try {
    $modProject = Invoke-RestMethod -Uri "$ModrinthApi/project/$ModrinthProject" -Headers $modHeaders
} catch {
    Fail "Could not read Modrinth project '$ModrinthProject'. Is the slug right? $($_.Exception.Message)"
}
$modProjectId = $modProject.id
Write-Host "Modrinth project id: $modProjectId"

try {
    $modVersions = Invoke-RestMethod -Uri "$ModrinthApi/project/$ModrinthProject/version" -Headers $modHeaders
} catch {
    Fail "Could not list Modrinth versions: $($_.Exception.Message)"
}
if (-not $SkipDuplicateCheck -and @($modVersions | Where-Object { $_.version_number -eq $version }).Count -gt 0) {
    Fail "Modrinth already has version '$version'. Bump version in build.gradle before publishing."
}

# CurseForge game version IDs: the upload API wants numbers, not names.
$cfGameVersionIds = @()
if ($CurseForgeGameVersionIds.Count -gt 0) {
    $cfGameVersionIds = $CurseForgeGameVersionIds
} elseif ($cfToken) {
    Step "Looking up CurseForge game version IDs"
    try {
        $cfVersions = Invoke-RestMethod -Uri "$CurseForgeApi/game/versions" -Headers @{ 'X-Api-Token' = $cfToken; 'User-Agent' = $UserAgent }
    } catch {
        Fail "Could not read CurseForge game versions: $($_.Exception.Message)"
    }
    foreach ($name in @($GameVersion, $Loader, $JavaVersionName)) {
        $match = $cfVersions | Where-Object { $_.name -eq $name } | Select-Object -First 1
        if (-not $match) {
            Fail "CurseForge has no game version named '$name'. Pass -CurseForgeGameVersionIds to set the IDs by hand."
        }
        $cfGameVersionIds += [int]$match.id
        Write-Host "  $name -> $($match.id)"
    }
} elseif (-not $DryRun) {
    Fail "CURSEFORGE_TOKEN is not set."
}

# ---------------------------------------------------------------------------
# 6. Changelog
# ---------------------------------------------------------------------------
Step "Building changelog"
if ($ChangelogFile) {
    $Changelog = Get-Content $ChangelogFile -Raw
} elseif (-not $Changelog) {
    # Commits since the release before the current one. HEAD^ stops the
    # current tag (if already on HEAD) from making the range empty.
    $prevTag = (& git describe --tags --abbrev=0 HEAD^ 2>$null)
    $range = if ($prevTag) { "$prevTag..HEAD" } else { 'HEAD' }
    $Changelog = (& git log $range --no-merges --pretty=format:"- %s" 2>$null) -join "`n"
    if ($prevTag) { Write-Host "Commits since $prevTag" }
}
if (-not $Changelog) { $Changelog = "Fabricate $version" }
Write-Host $Changelog

# ---------------------------------------------------------------------------
# 7. Upload
# ---------------------------------------------------------------------------
$tmpDir = Join-Path $env:TEMP "fabricate-publish-$([guid]::NewGuid())"
New-Item -ItemType Directory -Path $tmpDir | Out-Null

try {
    # Modrinth
    $modData = @{
        name           = "Fabricate $version"
        version_number = $version
        changelog      = $Changelog
        dependencies   = @()
        game_versions  = @($GameVersion)
        version_type   = $VersionType
        loaders        = @('forge')
        featured       = $true
        status         = 'listed'
        project_id     = $modProjectId
        file_parts     = @('file')
        primary        = $true
    } | ConvertTo-Json -Depth 5
    $modDataPath = Join-Path $tmpDir 'modrinth.json'
    Write-Utf8 $modDataPath $modData

    if ($DryRun) {
        Step "DRY RUN: would upload to Modrinth ($ModrinthProject, version $version, type $VersionType)"
    } else {
        Step "Uploading to Modrinth"
        $r = Invoke-Multipart "$ModrinthApi/version" @{ Authorization = $modToken; 'User-Agent' = $UserAgent } @(
            "data=@$modDataPath;type=application/json",
            "file=@$jarPath;type=application/java-archive"
        )
        if ($r.Status -lt 200 -or $r.Status -ge 300) {
            Fail "Modrinth upload failed (HTTP $($r.Status)): $($r.Body)"
        }
        Write-Host "Modrinth: uploaded (HTTP $($r.Status))" -ForegroundColor Green
    }

    # CurseForge
    if (-not $DryRun -and $cfGameVersionIds.Count -eq 0) {
        Fail "No CurseForge game version IDs to send."
    }
    $cfMeta = @{
        changelog     = $Changelog
        changelogType = 'markdown'
        displayName   = "Fabricate $version"
        gameVersions  = @($cfGameVersionIds)
        releaseType   = $VersionType
    } | ConvertTo-Json -Depth 5
    $cfMetaPath = Join-Path $tmpDir 'curseforge.json'
    Write-Utf8 $cfMetaPath $cfMeta

    if ($DryRun) {
        Step "DRY RUN: would upload to CurseForge project $CurseForgeProject (game version IDs: $($cfGameVersionIds -join ', '))"
    } else {
        Step "Uploading to CurseForge"
        $r = Invoke-Multipart "$CurseForgeApi/projects/$CurseForgeProject/upload-file" @{ 'X-Api-Token' = $cfToken; 'User-Agent' = $UserAgent } @(
            "metadata=@$cfMetaPath;type=application/json",
            "file=@$jarPath;type=application/java-archive"
        )
        if ($r.Status -lt 200 -or $r.Status -ge 300) {
            Fail "CurseForge upload failed (HTTP $($r.Status)): $($r.Body)"
        }
        Write-Host "CurseForge: uploaded (HTTP $($r.Status))" -ForegroundColor Green
    }
} finally {
    Remove-Item -Recurse -Force $tmpDir -ErrorAction SilentlyContinue
}

Step "Done"
if ($DryRun) {
    Write-Host "Dry run only. Nothing was uploaded."
} else {
    Write-Host "https://modrinth.com/mod/$ModrinthProject/version/$version"
    Write-Host "https://www.curseforge.com/minecraft/mc-mods/fabricate-it/files"
}
