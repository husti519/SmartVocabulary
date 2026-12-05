[CmdletBinding()]
param(
    [switch] $InitializeSigningKey,
    [switch] $Offline
)

$ErrorActionPreference = 'Stop'

function Invoke-AndroidTool {
    param([string] $Tool, [string[]] $Arguments)

    & $Tool @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "$(Split-Path -Leaf $Tool) failed with exit code $LASTEXITCODE."
    }
}

$toolsDirectory = Join-Path $env:LOCALAPPDATA 'SmartVocabularyAndroid'
& (Join-Path $toolsDirectory 'Activate.ps1')
$buildTools = Join-Path $env:ANDROID_HOME 'build-tools\35.0.0'
$apksigner = Join-Path $buildTools 'apksigner.bat'
$zipalign = Join-Path $buildTools 'zipalign.exe'

$signingDirectory = Join-Path $env:LOCALAPPDATA 'SmartVocabularySigning'
$keystore = Join-Path $signingDirectory 'smartvocabulary-release.p12'
$passwordFile = Join-Path $signingDirectory 'keystore-password.dpapi'
$keyAlias = 'smartvocabulary'
$passwordVariable = 'SMARTVOCABULARY_ANDROID_SIGNING_PASSWORD'

if ($InitializeSigningKey) {
    if (Test-Path -LiteralPath $signingDirectory) {
        throw "Signing directory already exists: $signingDirectory. Reuse the original release key."
    }
} elseif (!(Test-Path -LiteralPath $keystore -PathType Leaf) -or
          !(Test-Path -LiteralPath $passwordFile -PathType Leaf)) {
    throw "The release key or its encrypted password is missing from $signingDirectory. Restore the original key for an update."
}

$gradleArguments = @(
    '--no-daemon', '--console=plain', '--max-workers=4',
    'testReleaseUnitTest', 'lintRelease', 'assembleRelease'
)
if ($Offline) {
    $gradleArguments += '--offline'
}

Push-Location -LiteralPath $PSScriptRoot
try {
    Invoke-AndroidTool '.\gradlew.bat' $gradleArguments
} finally {
    Pop-Location
}

$apkDirectory = Join-Path $PSScriptRoot 'app\build\outputs\apk\release'
$unsignedApk = Join-Path $apkDirectory 'app-release-unsigned.apk'
$releaseApk = Join-Path $apkDirectory 'app-release.apk'
$pendingApk = Join-Path $apkDirectory "app-release-$PID.apk"
Invoke-AndroidTool $zipalign @('-c', '-P', '16', '4', $unsignedApk)

$previousPassword = [Environment]::GetEnvironmentVariable($passwordVariable)
$password = $null
try {
    if ($InitializeSigningKey) {
        # Create the directory without -Force so concurrent runs cannot replace a key.
        New-Item -ItemType Directory -Path $signingDirectory | Out-Null
        $random = [Security.Cryptography.RandomNumberGenerator]::Create()
        $randomBytes = New-Object byte[] 32
        try {
            $random.GetBytes($randomBytes)
            $password = ConvertTo-SecureString ([Convert]::ToBase64String($randomBytes)) -AsPlainText -Force
        } finally {
            [Array]::Clear($randomBytes, 0, $randomBytes.Length)
            $random.Dispose()
        }
        ConvertFrom-SecureString -SecureString $password | Set-Content -LiteralPath $passwordFile -Encoding ASCII
    } else {
        $encryptedPassword = (Get-Content -LiteralPath $passwordFile -Raw).Trim()
        $password = ConvertTo-SecureString -String $encryptedPassword
    }

    $passwordText = [Net.NetworkCredential]::new('', $password).Password
    [Environment]::SetEnvironmentVariable($passwordVariable, $passwordText)
    $passwordText = $null
    if ($InitializeSigningKey) {
        $keytool = Join-Path $env:JAVA_HOME 'bin\keytool.exe'
        Invoke-AndroidTool $keytool @(
            '-genkeypair', '-alias', $keyAlias, '-dname', 'CN=Smart Vocabulary',
            '-keyalg', 'RSA', '-keysize', '3072', '-sigalg', 'SHA256withRSA',
            '-validity', '12000', '-storetype', 'PKCS12',
            '-keystore', $keystore, '-storepass:env', $passwordVariable
        )
    }

    Invoke-AndroidTool $apksigner @(
        'sign', '--ks', $keystore, '--ks-type', 'PKCS12', '--ks-key-alias', $keyAlias,
        '--ks-pass', "env:$passwordVariable", '--v4-signing-enabled', 'false', '--out', $pendingApk, $unsignedApk
    )
} finally {
    [Environment]::SetEnvironmentVariable($passwordVariable, $previousPassword)
    if ($null -ne $password) {
        $password.Dispose()
    }
}

Invoke-AndroidTool $apksigner @('verify', '--verbose', '--print-certs', $pendingApk)
Move-Item -LiteralPath $pendingApk -Destination $releaseApk -Force
Get-Item -LiteralPath $releaseApk
