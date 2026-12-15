# PowerShell 7. Each stage carries forward the preceding regression suite.
param(
    [ValidateSet('P0-A','P0-B','P1','P2','P3')][string]$Through = 'P3',
    [string]$Maven = 'mvn',
    [switch]$OfflineMaven,
    [switch]$HostPilot,
    [switch]$InteractivePilot
)
$ErrorActionPreference = 'Stop'
function Assert-RegressionExit([string]$Task) {
    if ($LASTEXITCODE -ne 0) { throw "$Task failed with exit code $LASTEXITCODE" }
}
Push-Location (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..'))
try {
    $stage = [array]::IndexOf(@('P0-A','P0-B','P1','P2','P3'),$Through)
    python -X utf8 docs/git-import-check/package_access.py
    Assert-RegressionExit 'P0-A package and local pilot'
    $flags = @('-q')
    if ($HostPilot) { $flags += '-DhostPilot=true' }
    if ($OfflineMaven) { $flags += '-o' }
    & $Maven @flags '-DskipTests' package
    Assert-RegressionExit 'Package'
    & "$PSScriptRoot/verify.ps1" -AppJar 'target/skill-platform-0.1.0-SNAPSHOT.jar'
    $tests = @('DeliveryTest#protocol')
    if ($stage -ge 1) { $tests = @('DeliveryTest') }
    if ($stage -ge 2) {
        $tests += @('GitImportTest','BatchImportTest','ScenarioTest','LiveGitTest','SceneDirectoryTest','SceneDeliveryTest','HostSceneTest')
        $flags += @('-Dsnapshot=true','-DliveGit=true','-DuiGit=true')
        node docs/git-import-check/ui-check.cjs
        Assert-RegressionExit 'Admin DOM'
        node docs/git-import-check/scene-ui.cjs
        Assert-RegressionExit 'Scene DOM'
    }
    if ($stage -ge 3) {
        $tests += 'PilotTest'
        if ($InteractivePilot) {
            $flags += '-Dpilot=interactive'
            Write-Output 'Wait for fresh target/pilot/tasks.json and supply target/pilot/choices.json within 5 minutes.'
        }
    }
    if ($stage -ge 4) { $tests += 'PrivateGitTest'; $flags += '-DprivateGit=true' }
    $flags += "-Dtest=$($tests -join ',')"
    $flags += '-DpilotScript=target/skill-platform-access-v1/pilot/skill-platform/run_skill.py'
    & $Maven @flags test
    Assert-RegressionExit 'Cumulative integration tests'
    foreach ($name in $tests) {
        $suite = ($name -split '#')[0]
        [xml]$result = Get-Content "target/surefire-reports/TEST-com.melon.skill.memory.$suite.xml" -Raw -Encoding UTF8
        if ($result.testsuite.skipped -ne '0' -or [int]$result.testsuite.tests -lt 1) { throw "Missing test coverage in $suite" }
        Write-Output "$suite passed $($result.testsuite.tests)"
    }
    git diff --check
    Assert-RegressionExit 'Whitespace'
    Write-Output "$Through cumulative checks passed. Independent host pilots require separate evidence."
} finally { Pop-Location }
