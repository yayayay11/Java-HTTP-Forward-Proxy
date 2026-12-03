# HTTP Proxy 构建脚本（仅依赖 JDK，无第三方构建工具）
#
#   .\build.ps1                编译主代码到 build\classes
#   .\build.ps1 test           编译主代码 + 测试代码，并逐个运行自测
#   .\build.ps1 run            编译并启动代理，可继续追加参数
#                              例如：.\build.ps1 run --config config\rules.conf
param(
    [ValidateSet('compile', 'test', 'run')]
    [string]$Task = 'compile',

    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$AppArgs
)

$ErrorActionPreference = 'Stop'

$root    = $PSScriptRoot
$out     = Join-Path $root 'build\classes'
$testOut = Join-Path $root 'build\test-classes'

function Compile-Main {
    New-Item -ItemType Directory -Force $out | Out-Null
    $files = Get-ChildItem -Recurse -Filter *.java (Join-Path $root 'src\main\java') | ForEach-Object FullName
    & javac -encoding UTF-8 -d $out @files
    if ($LASTEXITCODE -ne 0) { throw '主代码编译失败' }

    # 复制管理后台前端资源到 classes（AdminServer 从 classpath /web/index.html 加载）
    $webSrc = Join-Path $root 'src\main\resources\web'
    if (Test-Path $webSrc) {
        $webDst = Join-Path $out 'web'
        New-Item -ItemType Directory -Force $webDst | Out-Null
        Copy-Item -Path (Join-Path $webSrc '*') -Destination $webDst -Force
    }
    Write-Host "主代码编译完成 -> $out"
}

function Compile-Tests {
    New-Item -ItemType Directory -Force $testOut | Out-Null
    $files = Get-ChildItem -Recurse -Filter *.java (Join-Path $root 'src\test\java') | ForEach-Object FullName
    & javac -encoding UTF-8 -cp $out -d $testOut @files
    if ($LASTEXITCODE -ne 0) { throw '测试代码编译失败' }
    Write-Host "测试代码编译完成 -> $testOut"
}

function Run-Tests {
    $cp = "$out;$testOut"
    foreach ($t in 'RuleEngineTest', 'RuleConfigLoaderTest', 'ProxyServerTest', 'StressTest', 'AddressGuardTest') {
        Write-Host ""
        Write-Host "=== com.proxy.$t ==="
        & java -cp $cp "com.proxy.$t"
        if ($LASTEXITCODE -ne 0) { throw "$t 未通过" }
    }
    Write-Host ""
    Write-Host "全部自测通过"
}

switch ($Task) {
    'compile' {
        Compile-Main
    }
    'test' {
        Compile-Main
        Compile-Tests
        Run-Tests
    }
    'run' {
        Compile-Main
        $runArgs = @('-cp', $out, 'com.proxy.ProxyServer') + $AppArgs
        & java @runArgs
    }
}
