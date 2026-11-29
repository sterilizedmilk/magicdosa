# Installs the Forge submodule (at the commit this repository pins) into the local Maven repository.
# Run again whenever the forge submodule moves. flatten is needed: Forge only resolves ${revision}
# in its poms at deploy time, and an unflattened pom cannot be read by magicdosa's build.
#
# The pinned commit is local-only: upstream master plus the patches in forge-patches/ (see forge-patches/README.md).
# A fresh clone cannot fetch it, so when it is missing this script fetches the upstream base named in
# forge-patches/BASE and applies the patches with git am. The committer is taken from the patch and the committer date
# from its author date, so the result is the pinned commit itself; the script stops if the hash differs.
# -CheckoutOnly: put the pinned commit into forge/ without installing.
param([switch]$CheckoutOnly)
# Native commands report through $LASTEXITCODE: with "Stop", Windows PowerShell 5.1 turns git's progress output on
# stderr into terminating errors when the output is redirected.
$ErrorActionPreference = "Continue"
$root = Split-Path -Parent $PSScriptRoot
$forge = Join-Path $root "forge"
$pinned = ((git -C $root ls-tree HEAD forge) -split "\s+")[2]

git -C $root submodule update --init forge
if ($LASTEXITCODE -ne 0) {
    Write-Host "submodule update failed (expected for the local-only pinned commit $pinned); recreating it from forge-patches/"
}
git -C $forge cat-file -e "$pinned^{commit}" 2>&1 | Out-Null
if ($LASTEXITCODE -ne 0) {
    $base = (Get-Content (Join-Path $root "forge-patches/BASE") | Where-Object { $_ -match "^[0-9a-f]{40}" } | Select-Object -First 1).Substring(0, 40)
    $patches = Get-ChildItem (Join-Path $root "forge-patches") -Filter "*.patch" | Sort-Object Name
    git -C $forge fetch --depth 1 origin $base
    if ($LASTEXITCODE -ne 0) { throw "cannot fetch the Forge base commit $base" }
    git -C $forge checkout --detach $base
    if ($LASTEXITCODE -ne 0) { throw "cannot check out $base" }
    $from = (Select-String -Path $patches[0].FullName -Pattern "^From: (.*) <(.*)>$" | Select-Object -First 1).Matches[0]
    $env:GIT_COMMITTER_NAME = $from.Groups[1].Value
    $env:GIT_COMMITTER_EMAIL = $from.Groups[2].Value
    git -C $forge -c "user.name=$($from.Groups[1].Value)" -c "user.email=$($from.Groups[2].Value)" am --committer-date-is-author-date @($patches | ForEach-Object { $_.FullName })
    if ($LASTEXITCODE -ne 0) { throw "git am failed; run 'git -C forge am --abort' and check forge-patches/" }
    $head = git -C $forge rev-parse HEAD
    if ($head -ne $pinned) { throw "recreated Forge commit $head is not the pinned $pinned" }
    Write-Host "recreated the pinned Forge commit $pinned"
}
$head = git -C $forge rev-parse HEAD
if ($head -ne $pinned) {
    git -C $forge checkout --detach $pinned
    if ($LASTEXITCODE -ne 0) { throw "cannot check out the pinned Forge commit $pinned" }
}

if ($CheckoutOnly) { return }
Push-Location $forge
try {
    mvn -pl forge-gui-desktop -am -DskipTests org.codehaus.mojo:flatten-maven-plugin:1.6.0:flatten install
    if ($LASTEXITCODE -ne 0) { throw "Forge install failed" }
} finally {
    Pop-Location
}
