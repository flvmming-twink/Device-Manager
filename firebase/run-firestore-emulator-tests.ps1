param(
    [Parameter(Mandatory = $true)]
    [ValidatePattern('^[A-Za-z0-9._:-]+$')]
    [string]$Serial
)

$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
Push-Location $repo

try {
    $adbCommand = Get-Command adb -ErrorAction Stop
    $adb = $adbCommand.Source
    $env:PATH = "$(Split-Path $adb);$env:PATH"

    $api = (& $adb -s $Serial shell getprop ro.build.version.sdk | Out-String).Trim()
    if (-not $api -or [int]$api -lt 28) {
        throw "Device $Serial must be connected and use Android API 28 or newer. Detected API: '$api'."
    }

    & .\gradlew.bat --no-daemon --max-workers=1 '-Dorg.gradle.jvmargs=-Xmx512m' '-Dkotlin.daemon.jvmargs=-Xmx512m' `
        :app:assembleDebug :app:assembleEmulatorTest :app:assembleEmulatorTestAndroidTest
    if ($LASTEXITCODE -ne 0) { throw 'Gradle failed to build the app or tests.' }

    & $adb -s $Serial install -r 'app/build/outputs/apk/emulatorTest/app-emulatorTest.apk'
    if ($LASTEXITCODE -ne 0) { throw "Could not install emulatorTest on $Serial." }
    & $adb -s $Serial install -r 'app/build/outputs/apk/androidTest/emulatorTest/app-emulatorTest-androidTest.apk'
    if ($LASTEXITCODE -ne 0) { throw "Could not install the instrumentation APK on $Serial." }

    $firebase = Join-Path $repo 'node_modules/.bin/firebase.cmd'
    if (-not (Test-Path -LiteralPath $firebase)) {
        throw 'Firebase CLI was not found. Run npm ci in the repository root.'
    }

    $remoteCommand = "adb -s $Serial shell am instrument -w -r ru.misis.devicemanager.test/.EmulatorSafeAndroidJUnitRunner"
    $output = @(& $firebase emulators:exec --project demo-device-manager --only auth,firestore --non-interactive $remoteCommand 2>&1)
    $firebaseExit = $LASTEXITCODE
    $lines = @($output | ForEach-Object { $_.ToString() })

    $resultsDir = Join-Path $repo 'app/build/outputs/androidTest-results/connected/emulatorTest'
    New-Item -ItemType Directory -Force -Path $resultsDir | Out-Null
    $textReport = Join-Path $resultsDir 'api28-instrumentation-output.txt'
    $xmlReport = Join-Path $resultsDir 'TEST-DeviceManagerApi28Runtime.xml'
    $lines | Set-Content -LiteralPath $textReport -Encoding utf8

    $cases = [System.Collections.Generic.List[object]]::new()
    $currentClass = ''
    $currentTest = ''
    $skippedCases = 0
    foreach ($line in $lines) {
        if ($line -match '^INSTRUMENTATION_STATUS: class=(.+)$') { $currentClass = $Matches[1] }
        if ($line -match '^INSTRUMENTATION_STATUS: test=(.+)$') { $currentTest = $Matches[1] }
        if ($line -match '^INSTRUMENTATION_STATUS_CODE: (-?\d+)$') {
            $code = [int]$Matches[1]
            if ($code -eq -3) {
                $skippedCases++
            } elseif (($code -eq 0 -or $code -eq -2) -and $currentClass -and $currentTest) {
                $cases.Add([pscustomobject]@{
                    Class = $currentClass
                    Name = $currentTest
                    Failed = ($code -eq -2)
                })
            }
        }
    }

    $testRun = $lines | Where-Object { $_ -match '^OK \(\d+ tests?\)$' } | Select-Object -Last 1
    $failedText = $lines -match 'FAILURES!!!'
    $failedCases = @($cases | Where-Object Failed).Count
    $xml = [System.Xml.XmlDocument]::new()
    $suite = $xml.CreateElement('testsuite')
    $suite.SetAttribute('name', 'DeviceManagerApi28Runtime')
    $suite.SetAttribute('tests', $cases.Count.ToString())
    $suite.SetAttribute('failures', $failedCases.ToString())
    $suite.SetAttribute('errors', '0')
    $suite.SetAttribute('skipped', $skippedCases.ToString())
    $suite.SetAttribute('timestamp', (Get-Date).ToString('s'))
    $xml.AppendChild($suite) | Out-Null

    $properties = $xml.CreateElement('properties')
    foreach ($property in @{
        deviceSerial = $Serial
        androidApi = $api
        firebaseProject = 'demo-device-manager'
        appVersion = '1.3.2g'
    }.GetEnumerator()) {
        $node = $xml.CreateElement('property')
        $node.SetAttribute('name', $property.Key)
        $node.SetAttribute('value', [string]$property.Value)
        $properties.AppendChild($node) | Out-Null
    }
    $suite.AppendChild($properties) | Out-Null

    foreach ($case in $cases) {
        $node = $xml.CreateElement('testcase')
        $node.SetAttribute('classname', $case.Class)
        $node.SetAttribute('name', $case.Name)
        $suite.AppendChild($node) | Out-Null
        if ($case.Failed) {
            $failure = $xml.CreateElement('failure')
            $failure.SetAttribute('message', 'Instrumentation test failed; see api28-instrumentation-output.txt.')
            $node.AppendChild($failure) | Out-Null
        }
    }
    $xml.Save($xmlReport)

    if ($firebaseExit -ne 0 -or $failedText -or -not $testRun -or $cases.Count -eq 0 -or $failedCases -gt 0 -or $skippedCases -gt 0) {
        Write-Host "Instrumentation failed. Output: $textReport"
        Write-Host "XML report: $xmlReport"
        exit 1
    }

    Write-Host "Firebase Emulator tests passed on API ${api}: $testRun"
    Write-Host "XML report: $xmlReport"
    Write-Host "Raw output: $textReport"
}
finally {
    Pop-Location
}
