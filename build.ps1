#Requires -Version 7.2
param(
    [Parameter(Mandatory)] [string] $Apk,
    [Parameter(Mandatory)] [string] $JadxJar,
    [string] $JdkHome = $env:JAVA_HOME,
    [string] $AndroidSdk = $(if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { $env:ANDROID_SDK_ROOT }),
    [string] $AndroidJar,
    [string] $BuildTools,
    [string] $Node = 'node',
    [string] $SigningDirectory = (Join-Path $PSScriptRoot '.local-signing'),
    [string] $OutputApk = (Join-Path $PSScriptRoot 'dist\bili-comment-sort-9.21.0.apk')
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false

function Require-File([string] $Path, [string] $Description) {
    if (!$Path -or !(Test-Path -LiteralPath $Path -PathType Leaf)) {
        throw "找不到 $Description，请检查路径 $Path"
    }
    (Get-Item -LiteralPath $Path).FullName
}

function Invoke-Tool([string] $Program, [string[]] $Arguments, [string] $Stage) {
    & $Program @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Stage 失败，退出码 $LASTEXITCODE" }
}

function Prepare-SigningKey([string] $Directory, [string] $Keytool) {
    $keyPath = Join-Path $Directory 'local.p12'
    $secretPath = Join-Path $Directory 'store-password.secret'
    if ([IO.Directory]::Exists($Directory)) {
        Require-File $keyPath '已有签名私钥' | Out-Null
        Require-File $secretPath '已有签名密码文件' | Out-Null
        return
    }
    $parent = Split-Path -Parent $Directory
    [void][IO.Directory]::CreateDirectory($parent)
    $pending = Join-Path $parent ('.bili-signing-' + [Guid]::NewGuid().ToString('N'))
    [void][IO.Directory]::CreateDirectory($pending)
    $pendingKey = Join-Path $pending 'local.p12'
    $pendingSecret = Join-Path $pending 'store-password.secret'
    try {
        $random = [byte[]]::new(32)
        [Security.Cryptography.RandomNumberGenerator]::Fill($random)
        [IO.File]::WriteAllText($pendingSecret, [Convert]::ToHexString($random) + "`n")
        Invoke-Tool $Keytool @('-genkeypair','-storetype','PKCS12','-keystore',$pendingKey,
            '-alias','bili-comment-sort','-keyalg','RSA','-keysize','3072','-validity','9125',
            '-dname','CN=Bili Comment Sort Local','-storepass:file',$pendingSecret,'-noprompt') '生成本地签名密钥'
        try {
            [IO.Directory]::Move($pending, $Directory)
        } catch [IO.IOException] {
            Require-File $keyPath '并行构建产生的签名私钥' | Out-Null
            Require-File $secretPath '并行构建产生的签名密码文件' | Out-Null
        }
    } finally {
        if ([IO.Directory]::Exists($pending)) {
            foreach ($file in @($pendingKey, $pendingSecret)) {
                if ([IO.File]::Exists($file)) { [IO.File]::Delete($file) }
            }
            [IO.Directory]::Delete($pending)
        }
    }
}

$inputApk = Require-File $Apk '官方 APK'
$target = [IO.Path]::GetFullPath($OutputApk, $PWD.Path)
if ($target -ieq $inputApk) { throw '输出路径必须与官方 APK 路径不同' }
$expected = '7E42D4AC53C9DF36EDDF570EB610BE63BB089FE4E39B16970D2DF307E5F1991A'
if ((Get-FileHash -LiteralPath $inputApk -Algorithm SHA256).Hash -ine $expected) {
    throw '底包校验值不匹配。请查看 README 中适配的官方 9.21.0 安装包。'
}

if (!$JdkHome) { throw '请设置 JAVA_HOME 或传入 -JdkHome' }
if ((!$AndroidJar -or !$BuildTools) -and !$AndroidSdk) {
    throw '请设置 ANDROID_HOME、传入 -AndroidSdk，或直接传入 -AndroidJar 和 -BuildTools'
}
if (!$AndroidJar) { $AndroidJar = Join-Path $AndroidSdk 'platforms\android-36\android.jar' }
if (!$BuildTools) { $BuildTools = Join-Path $AndroidSdk 'build-tools\36.0.0' }
$java = Require-File (Join-Path $JdkHome 'bin\java.exe') 'JDK 的 java.exe'
$javac = Require-File (Join-Path $JdkHome 'bin\javac.exe') 'JDK 的 javac.exe'
$jar = Require-File (Join-Path $JdkHome 'bin\jar.exe') 'JDK 的 jar.exe'
$keytool = Require-File (Join-Path $JdkHome 'bin\keytool.exe') 'JDK 的 keytool.exe'
$sdkJar = Require-File $AndroidJar 'Android SDK 的 android.jar'
$jadx = Require-File $JadxJar 'JADX 1.5.7 的完整 JAR'
$d8 = Require-File (Join-Path $BuildTools 'lib\d8.jar') 'Android SDK 的 d8.jar'
$signer = Require-File (Join-Path $BuildTools 'lib\apksigner.jar') 'Android SDK 的 apksigner.jar'
$zipalign = Require-File (Join-Path $BuildTools 'zipalign.exe') 'Android SDK 的 zipalign.exe'
$aapt = Require-File (Join-Path $BuildTools 'aapt2.exe') 'Android SDK 的 aapt2.exe'

$signing = [IO.Path]::GetFullPath($SigningDirectory, $PWD.Path)
$scratch = Join-Path $PSScriptRoot ('.build\' + [Guid]::NewGuid().ToString('N'))
$classes = Join-Path $scratch 'classes'
$dex = Join-Path $scratch 'dex'
[void][IO.Directory]::CreateDirectory($classes)
[void][IO.Directory]::CreateDirectory($dex)
$manifest = Join-Path $scratch 'AndroidManifest.xml'
$helper = Join-Path $scratch 'helper.jar'
$unsigned = Join-Path $scratch 'unsigned.apk'
$aligned = Join-Path $scratch 'aligned.apk'
$signed = Join-Path $scratch 'signed.apk'
$runtime = @('CommentOrdering.java','CommentLoading.java','FoldedComments.java') |
    ForEach-Object { Join-Path $PSScriptRoot "src\android\$_" }

Invoke-Tool $Node @((Join-Path $PSScriptRoot 'tools\prepare-manifest.mjs'), $inputApk, $manifest) '准备共存应用清单'
Invoke-Tool $javac (@('--release','11','-encoding','UTF-8','-classpath',$sdkJar,'-d',$classes) + $runtime) '编译评论增强代码'
Invoke-Tool $jar @('--create','--file',$helper,'-C',$classes,'local') '打包评论增强代码'
Invoke-Tool $java @('-cp',$d8,'com.android.tools.r8.D8','--lib',$sdkJar,'--min-api','24','--output',$dex,$helper) '生成 DEX'
Invoke-Tool $java @('-Dfile.encoding=UTF-8','-cp',$jadx,(Join-Path $PSScriptRoot 'src\patcher\PatchBilibili.java'),
    $inputApk,$unsigned,(Join-Path $dex 'classes.dex'),$manifest) '应用补丁'
Invoke-Tool $zipalign @('-f','-P','16','4',$unsigned,$aligned) '对齐 APK'
Prepare-SigningKey $signing $keytool
Invoke-Tool $java @('--enable-native-access=ALL-UNNAMED','-jar',$signer,'sign','--ks',(Join-Path $signing 'local.p12'),
    '--ks-key-alias','bili-comment-sort','--ks-pass',('file:' + (Join-Path $signing 'store-password.secret')),
    '--v1-signing-enabled','false','--v2-signing-enabled','true','--v3-signing-enabled','true',
    '--v4-signing-enabled','false','--out',$signed,$aligned) '签名 APK'
Invoke-Tool $java @('--enable-native-access=ALL-UNNAMED','-jar',$signer,'verify',$signed) '检查 APK 签名'
Invoke-Tool $zipalign @('-c','-P','16','4',$signed) '检查 APK 对齐'
$badging = & $aapt dump badging $signed | Select-String '^package:' | Select-Object -First 1
if ($LASTEXITCODE -or $badging.Line -notmatch "^package: name='tv\.danmaku\.bili\.local' versionCode='9210300'") {
    throw '产物的包名或构建号与预期不符'
}

[void][IO.Directory]::CreateDirectory((Split-Path -Parent $target))
Copy-Item -LiteralPath $signed -Destination $target -Force
Remove-Item -LiteralPath $unsigned, $aligned, $signed -ErrorAction SilentlyContinue
Write-Host "已生成共存版 $target"
