# Run from a trusted checkout with a local Spring Boot application jar and the noted Maven artifacts.
param(
    [string]$AppJar = 'target/skill-platform-0.1.0-SNAPSHOT.jar',
    [string]$MavenRepo = (Join-Path $HOME '.m2/repository')
)
$ErrorActionPreference = 'Stop'
$url = 'https://github.com/anbeime/skill.git'
$sha = '1f7a54a4e02fcd69289d7003be33ae2f10b85bc9'
$test = 'target/skill-import-check-1f7a54a4e02f'
# Keep Windows Git's read-only pack files outside Maven's clean directory.
$bare = ".skill-test-cache/$($sha.Substring(0,12))/objects.git"
function Assert-ProbeExit([string]$Action) {
    if ($LASTEXITCODE -ne 0) { throw "$Action failed ($LASTEXITCODE)" }
}
Push-Location (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..'))
try {
    $jar = (Resolve-Path -LiteralPath $AppJar).Path
    $runDir = (New-Item -ItemType Directory -Path "$test/run-$([guid]::NewGuid().ToString('N'))" -Force).FullName
    $lib = (New-Item -ItemType Directory -Path "$runDir/lib").FullName
    $classes = (New-Item -ItemType Directory -Path "$runDir/classes").FullName
    $deps = @(
        'org/eclipse/jgit/org.eclipse.jgit/6.7.0.202309050840-r/org.eclipse.jgit-6.7.0.202309050840-r.jar',
        'com/googlecode/javaewah/JavaEWAH/1.2.3/JavaEWAH-1.2.3.jar',
        'commons-codec/commons-codec/1.17.2/commons-codec-1.17.2.jar'
    )
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $archive = [System.IO.Compression.ZipFile]::OpenRead($jar)
    try {
        foreach ($entry in $archive.Entries) {
            if ($entry.FullName -match '^BOOT-INF/lib/[^/\\]+\.jar$') {
                [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry,(Join-Path $lib $entry.Name),$true)
            }
        }
    } finally { $archive.Dispose() }
    if (!(Get-ChildItem -LiteralPath $lib -Filter 'org.eclipse.jgit-*.jar')) {
        foreach ($d in $deps) { Copy-Item -LiteralPath (Join-Path $MavenRepo $d) -Destination $lib }
    }
    if (!(Test-Path -LiteralPath "$bare/HEAD")) {
        # Fetch the original main SHA even if the remote branch has moved.
        git init --bare --initial-branch=main $bare
        Assert-ProbeExit 'Init pinned fixture'
        git -C $bare remote add origin $url
        Assert-ProbeExit 'Add origin'
    }
    $origin = git --git-dir=$bare config --local --get remote.origin.url
    Assert-ProbeExit 'Read origin'
    if ($origin -ne $url) { throw 'Unexpected pinned repository origin' }
    git --git-dir=$bare show-ref --quiet --verify refs/heads/main
    if ($LASTEXITCODE -eq 1) {
        git -C $bare -c credential.helper= -c http.followRedirects=false fetch --no-tags --no-recurse-submodules --depth=1 --filter=blob:limit=40k origin "${sha}:refs/heads/main"
        Assert-ProbeExit 'Fetch pinned snapshot'
    } else {
        Assert-ProbeExit 'Check pinned ref'
    }
    $revision = git --git-dir=$bare rev-parse refs/heads/main
    Assert-ProbeExit 'Resolve main'
    if ($revision -ne $sha) { throw "Expected $sha but got $revision. Use a separate pinned snapshot for this report." }
    $files = (Get-ChildItem 'src/main/java' -Recurse -File -Filter '*.java').FullName
    javac -encoding UTF-8 -proc:none -parameters --release 21 -cp "$lib/*" -d $classes $files (Join-Path $PSScriptRoot 'VerifyGitImport.java')
    Assert-ProbeExit 'Compile'
    New-Item -ItemType Directory -Path "$classes/agent" | Out-Null
    Copy-Item -LiteralPath 'src/main/外置angent-skill配置/SKILL.md' -Destination "$classes/agent"
    $cp = "$lib/*" + [System.IO.Path]::PathSeparator + $classes
    java '-Dfile.encoding=UTF-8' -cp $cp com.melon.skill.memory.VerifyGitImport $bare "$runDir/result.json"
    Assert-ProbeExit 'Import verification'
    Write-Output "Result saved to $runDir/result.json"
} finally { Pop-Location }
