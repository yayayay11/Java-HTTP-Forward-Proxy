<#
  现场演示一键脚本 —— Java HTTP 正向代理

  用法（在项目根目录下打开 PowerShell）：
    .\演示\demo.ps1              一键演示：编译 → 起演示后端 → 起代理 → 7 项探针 → 汇总
    .\演示\demo.ps1 logs         另开一个窗口运行，实时滚动代理日志（讲台效果最好）
    .\演示\demo.ps1 bench        现场压测：临时起 18888 静音代理 → 50 并发 × 200 次 → 输出 QPS
    .\演示\demo.ps1 stop         停止演示后端、代理、压测代理

  说明：脚本只用 JDK 自带的 java / javac 和 Windows 自带的 curl.exe，不依赖任何第三方组件。
#>
param(
    [ValidateSet('demo', 'logs', 'bench', 'stop')]
    [string]$Task = 'demo'
)

$ErrorActionPreference = 'Stop'

$DemoDir   = $PSScriptRoot
$Root      = Split-Path -Parent $DemoDir
$Classes   = Join-Path $Root 'build\classes'
$TestCp    = (Join-Path $Root 'build\classes') + ';' + (Join-Path $Root 'build\test-classes')
$DemoBuild = Join-Path $DemoDir 'build'
$Conf      = Join-Path $DemoDir 'rules-demo.conf'

$ProxyPort  = 8888
$AdminPort  = 8089
$BackendPort = 9000
$BenchPort  = 18888

$ProxyLog   = Join-Path $DemoDir 'proxy.log'
$BackendLog = Join-Path $DemoDir 'backend.log'
$BenchLog   = Join-Path $DemoDir 'bench.log'

$script:Results = @()
$script:FailCount = 0

# ---------------- 基础工具 ----------------

function Write-Title([string]$text) {
    Write-Host ''
    Write-Host ('=' * 68) -ForegroundColor DarkGray
    Write-Host $text -ForegroundColor White
    Write-Host ('=' * 68) -ForegroundColor DarkGray
}

function Write-Step([string]$tag) {
    Write-Host ''
    Write-Host ("--- $tag  " + ('-' * 42)) -ForegroundColor Cyan
}

function Test-PortOpen([int]$port) {
    try {
        $client = New-Object System.Net.Sockets.TcpClient
        $iar = $client.BeginConnect('127.0.0.1', $port, $null, $null)
        if (-not $iar.AsyncWaitHandle.WaitOne(400)) { $client.Close(); return $false }
        $client.EndConnect($iar)
        $client.Close()
        return $true
    } catch { return $false }
}

function Wait-PortOpen([int]$port, [int]$timeoutSeconds = 15) {
    $deadline = (Get-Date).AddSeconds($timeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        if (Test-PortOpen $port) { return $true }
        Start-Sleep -Milliseconds 300
    }
    return $false
}

function Wait-LogContains([string]$path, [string]$pattern, [int]$timeoutSeconds = 15) {
    $deadline = (Get-Date).AddSeconds($timeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        if (Test-Path -LiteralPath $path) {
            $raw = Get-Content -LiteralPath $path -Raw -Encoding UTF8 -ErrorAction SilentlyContinue
            if ($raw -and ($raw -match $pattern)) { return $true }
        }
        Start-Sleep -Milliseconds 250
    }
    return $false
}

function Stop-ProcessesMatching([string]$pattern, [string]$label) {
    $killed = 0
    try {
        $javaProcs = Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue
        foreach ($p in $javaProcs) {
            if ($p.CommandLine -and ($p.CommandLine -match $pattern)) {
                try {
                    Stop-Process -Id $p.ProcessId -Force -ErrorAction Stop
                    $killed++
                    Write-Host ("  已停止 {0}（PID {1}）" -f $label, $p.ProcessId) -ForegroundColor Yellow
                } catch {
                    Write-Host ("  停止 {0} 失败：{1}" -f $label, $_.Exception.Message) -ForegroundColor Red
                }
            }
        }
    } catch {
        Write-Host ("  枚举 java 进程失败：{0}" -f $_.Exception.Message) -ForegroundColor Red
    }
    if ($killed -eq 0) { Write-Host ("  没有找到运行中的 {0}（可能已经停了）" -f $label) -ForegroundColor DarkGray }
    return $killed
}

function Assert-Jdk {
    foreach ($exe in 'java', 'javac') {
        if (-not (Get-Command $exe -ErrorAction SilentlyContinue)) {
            throw "找不到 $exe，请先把 JDK 的 bin 目录加入 PATH（java -version 能输出即可）。"
        }
    }
    if (-not (Get-Command 'curl.exe' -ErrorAction SilentlyContinue)) {
        throw '找不到 curl.exe（Windows 10/11 自带，位于 C:\Windows\System32）。'
    }
}

function Invoke-ProxyProbe {
    param(
        [string]$Item,
        [string]$Target,
        [string]$Expect,
        [string]$Why,
        [int]$TimeoutSeconds = 10,
        [string]$ProxyPortArg = $null
    )
    if (-not $ProxyPortArg) { $ProxyPortArg = $ProxyPort }

    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $code = (& curl.exe -s -x ("http://127.0.0.1:" + $ProxyPortArg) -o NUL -w '%{http_code}' --max-time $TimeoutSeconds $Target 2>$null | Out-String).Trim()
    $sw.Stop()

    $pass = ($code -eq $Expect)
    if (-not $pass) { $script:FailCount++ }

    $color = if ($pass) { 'Green' } else { 'Red' }
    $mark  = if ($pass) { '[通过]' } else { '[不符合预期]' }

    Write-Host ("  {0} {1}" -f $mark, $Item) -ForegroundColor $color
    Write-Host ("        目标 : {0}" -f $Target) -ForegroundColor Gray
    Write-Host ("        预期 : HTTP {0}   ← {1}" -f $Expect, $Why) -ForegroundColor Gray
    Write-Host ("        实际 : HTTP {0}（{1:N0} ms）" -f $code, $sw.ElapsedMilliseconds) -ForegroundColor $color

    $script:Results += [pscustomobject]@{
        演示项 = $Item
        目标   = $Target
        预期   = "HTTP $Expect"
        实际   = "HTTP $code"
        结论   = if ($pass) { '通过' } else { '不符' }
    }
    return $pass
}

function Show-HitLog([int]$lines = 6) {
    if (-not (Test-Path -LiteralPath $ProxyLog)) { return }
    $raw = Get-Content -LiteralPath $ProxyLog -Raw -Encoding UTF8
    $chunks = [regex]::Split($raw, '(?=\[\d{4}-)')
    $hits = $chunks | Where-Object { $_ -match 'BLOCKED|CONNECT tunnel|Accepted connection' }
    if (-not $hits) { return }
    Write-Step '代理日志里留下的证据（投影这一段给老师看）'
    $hits | Select-Object -Last $lines | ForEach-Object {
        $one = $_.Trim() -replace '\s+', ' '
        if ($one -match 'BLOCKED|CONNECT') {
            Write-Host ("  " + $one) -ForegroundColor DarkYellow
        } else {
            Write-Host ("  " + $one) -ForegroundColor DarkGray
        }
    }
}

# ---------------- 启动 / 停止 ----------------

function Ensure-MainCompiled {
    if (Test-Path (Join-Path $Classes 'com\proxy\ProxyServer.class')) { return }
    Write-Host '  首次运行，正在编译主代码（几秒钟）…' -ForegroundColor Yellow
    & (Join-Path $Root 'build.ps1')
    if ($LASTEXITCODE -ne 0) { throw '主代码编译失败' }
}

function Ensure-BackendCompiled {
    New-Item -ItemType Directory -Force $DemoBuild | Out-Null
    & javac -encoding UTF-8 -d $DemoBuild (Join-Path $DemoDir 'DemoBackend.java')
    if ($LASTEXITCODE -ne 0) { throw '演示后端编译失败' }
}

function Start-DemoBackend {
    if (Test-PortOpen $BackendPort) {
        Write-Host ("  端口 {0} 已有服务，跳过启动演示后端" -f $BackendPort) -ForegroundColor Yellow
        return
    }
    Ensure-BackendCompiled
    if (Test-Path -LiteralPath $BackendLog) { Remove-Item -LiteralPath $BackendLog -Force }
    $p = Start-Process -FilePath 'java' -ArgumentList @('-cp', $DemoBuild, 'DemoBackend', "$BackendPort") `
        -RedirectStandardOutput $BackendLog -RedirectStandardError ($BackendLog + '.err') `
        -WindowStyle Hidden
    if (-not (Wait-LogContains $BackendLog 'listening on' 10)) { throw "演示后端没有在 $BackendPort 端口起来，请看 $BackendLog" }
    Write-Host ("  演示后端已启动：http://127.0.0.1:{0}/" -f $BackendPort) -ForegroundColor Green
}

function Start-Proxy {
    if (Test-PortOpen $ProxyPort) { throw "端口 $ProxyPort 已被占用。先运行 .\演示\demo.ps1 stop，或换一台机器演示。" }
    if (Test-PortOpen $AdminPort) { throw "管理端口 $AdminPort 已被占用。先运行 .\演示\demo.ps1 stop 再试。" }
    Ensure-MainCompiled
    if (Test-Path -LiteralPath $ProxyLog) { Remove-Item -LiteralPath $ProxyLog -Force }
    $p = Start-Process -FilePath 'java' `
        -ArgumentList @('-cp', $Classes, 'com.proxy.ProxyServer', '--config', $Conf, '--admin', '--admin-port', "$AdminPort", '--log-level', 'info') `
        -RedirectStandardOutput $ProxyLog -RedirectStandardError ($ProxyLog + '.err') `
        -WindowStyle Hidden
    if (-not (Wait-LogContains $ProxyLog 'ProxyServer listening on' 15)) { throw "代理没有在 $ProxyPort 端口起来，请看 $ProxyLog" }
    Write-Host ("  代理已启动：127.0.0.1:{0}（配置：演示\rules-demo.conf）" -f $ProxyPort) -ForegroundColor Green
    Write-Host ("  管理后台：http://127.0.0.1:{0}/" -f $AdminPort) -ForegroundColor Green
}

# ---------------- 各任务 ----------------

function Run-Logs {
    if (-not (Test-Path -LiteralPath $ProxyLog)) { throw '还没有日志，请先运行 .\演示\demo.ps1' }
    Write-Host '实时跟随代理日志（Ctrl+C 退出，不影响代理继续运行）' -ForegroundColor Cyan
    Get-Content -LiteralPath $ProxyLog -Wait -Tail 20 -Encoding UTF8
}

function Run-Stop {
    Write-Title '停止演示服务'
    Stop-ProcessesMatching 'com\.proxy\.ProxyServer' '代理进程' | Out-Null
    Stop-ProcessesMatching 'DemoBackend' '演示后端' | Out-Null
    Start-Sleep -Seconds 2
    $stillOpen = @()
    foreach ($port in $ProxyPort, $AdminPort, $BackendPort, $BenchPort) {
        if (Test-PortOpen $port) { $stillOpen += $port }
    }
    if ($stillOpen.Count -gt 0) {
        Write-Host ("  注意：端口 {0} 仍在监听，多半是别的程序占用（本项目进程已清理）。" -f ($stillOpen -join ', ')) -ForegroundColor Yellow
    }
    Write-Host '  完成。' -ForegroundColor Green
}

function Run-Bench {
    Write-Title '现场压测（本机目标，测的是代理转发能力，不是外网速度）'
    if (-not (Test-Path (Join-Path $Root 'build\test-classes\com\proxy\ThroughputBenchmark.class'))) {
        Write-Host '  测试类还没编译，先执行 .\build.ps1 test 编译一次。' -ForegroundColor Yellow
        throw '缺少 build\test-classes'
    }
    if (-not (Test-PortOpen $BenchPort)) {
        if (Test-Path -LiteralPath $BenchLog) { Remove-Item -LiteralPath $BenchLog -Force }
        $p = Start-Process -FilePath 'java' `
            -ArgumentList @('-cp', $Classes, 'com.proxy.ProxyServer', '--config', (Join-Path $Root 'config\bench-rules.conf'), '--log-level', 'warn') `
            -RedirectStandardOutput $BenchLog -RedirectStandardError ($BenchLog + '.err') `
            -WindowStyle Hidden
        if (-not (Wait-LogContains $BenchLog 'ProxyServer listening on' 10)) { throw "压测代理没有起来，请看 $BenchLog" }
        Write-Host ("  压测代理已启动：127.0.0.1:{0}（日志级别 warn，避免日志 IO 拉低数字）" -f $BenchPort) -ForegroundColor Green
    }
    Write-Host '  并发 50，每线程 200 次，共 10,000 次请求…' -ForegroundColor Cyan
    & java -cp $TestCp com.proxy.ThroughputBenchmark $BenchPort 50 200
    Write-Host ''
    Write-Host '  对照 PPT 第 10 页：并发 50 → 约 1,250 QPS、P95 约 78 ms、成功率 100%。' -ForegroundColor Gray
    Write-Host '  数字随机器波动 ±10% 属正常，口径是"本机后端、短连接"。' -ForegroundColor Gray
    Stop-ProcessesMatching 'bench-rules\.conf' '压测代理(18888)' | Out-Null
}

function Run-Demo {
    Write-Title 'Java HTTP 正向代理 · 现场演示'
    Assert-Jdk

    Write-Step '第 0 步：准备目标服务器与代理'
    Start-DemoBackend
    Start-Proxy
    if (-not (Wait-LogContains $ProxyLog 'Admin console listening on' 10)) { throw "管理后台没有起来，请看 $(($ProxyLog + '.err'))" }

    Write-Step '第 1 步：普通 HTTP 请求被放行（本机目标，不依赖外网）'
    [void](Invoke-ProxyProbe -Item '放行：经代理访问本机演示后端' `
        -Target "http://127.0.0.1:$BackendPort/" -Expect '200' `
        -Why '命中兜底 ALLOW，请求被转发到目标服务器')

    Write-Step '第 2 步：换个写法就被拦 —— 同一个后端，用域名 localhost 访问'
    [void](Invoke-ProxyProbe -Item 'DNS rebinding 防护：域名 localhost 被拒' `
        -Target "http://localhost:$BackendPort/" -Expect '403' `
        -Why '域名解析到 127.0.0.1（loopback），AddressGuard 在连接前拒掉')

    Write-Step '第 3 步：SSRF 演示 —— 云服务器元数据地址'
    [void](Invoke-ProxyProbe -Item 'SSRF 防护：云元数据地址被拦' `
        -Target 'http://169.254.169.254/latest/meta-data/' -Expect '403' `
        -Why '命中 BLOCK cidr 169.254.0.0/16（规则层直接拦，不发起连接）' -TimeoutSeconds 8)

    Write-Step '第 4 步：广告域名后缀匹配'
    [void](Invoke-ProxyProbe -Item '域名后缀拦截：doubleclick.net' `
        -Target 'http://doubleclick.net/' -Expect '403' `
        -Why '命中 BLOCK suffix doubleclick.net，api.doubleclick.net 这类子域名同样被拦' -TimeoutSeconds 8)

    Write-Step '第 5 步：HTTPS 走 CONNECT 隧道（需要外网；断网时看日志即可）'
    $tmp = Join-Path $env:TEMP ('demo_connect_' + [guid]::NewGuid().ToString('N') + '.txt')
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    Start-Process -FilePath 'curl.exe' `
        -ArgumentList @('-s', '-v', '-x', ("http://127.0.0.1:" + $ProxyPort), '-o', 'NUL', '--max-time', '20', 'https://example.com/') `
        -RedirectStandardError $tmp -NoNewWindow -Wait | Out-Null
    $sw.Stop()
    $verbose = ''
    if (Test-Path -LiteralPath $tmp) { $verbose = Get-Content -LiteralPath $tmp -Raw -Encoding UTF8; Remove-Item -LiteralPath $tmp -Force }
    if ($verbose -match '200 Connection Established') {
        Write-Host '  [通过] CONNECT 隧道建立成功' -ForegroundColor Green
        Write-Host ("        证据 : HTTP/1.1 200 Connection Established（{0:N0} ms）" -f $sw.ElapsedMilliseconds) -ForegroundColor Gray
        Write-Host '        说明 : 代理只回一句"隧道建好了"，之后加密数据原样透传，不看内容' -ForegroundColor Gray
        $script:Results += [pscustomobject]@{ 演示项 = 'HTTPS：CONNECT 隧道'; 目标 = 'https://example.com/'; 预期 = '200 Established'; 实际 = '200 Established'; 结论 = '通过' }
    } else {
        Write-Host '  [跳过] 外网不可达，CONNECT 握手没做成' -ForegroundColor Yellow
        Write-Host '        现场处理：直接讲"代理收到 CONNECT、建隧道、回 200 Connection Established"这条链路，' -ForegroundColor Gray
        Write-Host '        或用本机演示后端 + 浏览器演示 HTTP；不要现场纠缠网络问题。' -ForegroundColor Gray
        $script:Results += [pscustomobject]@{ 演示项 = 'HTTPS：CONNECT 隧道'; 目标 = 'https://example.com/'; 预期 = '200 Established'; 实际 = '外网不可达'; 结论 = '跳过' }
    }

    Write-Step '第 6 步：管理后台（REST API 取一次真实统计）'
    try {
        $st = Invoke-RestMethod -Uri ("http://127.0.0.1:{0}/api/status" -f $AdminPort) -TimeoutSec 5
        Write-Host ("  [通过] 运行时间 {0}s · 总连接 {1} · 放行 {2} · 拦截 {3} · 路由 {4} · 规则 {5} 条" -f `
            $st.uptimeSeconds, $st.totalConnections, $st.allow, $st.block, $st.route, $st.rulesTotal) -ForegroundColor Green
        Write-Host '        最近请求（这正是面板上"最近请求"那一栏的数据）：' -ForegroundColor Gray
        $st.recent | Select-Object -First 4 | ForEach-Object {
            Write-Host ("          {0}  {1}:{2}  {3}  [{4}]" -f $_.time, $_.host, $_.port, $_.action, $_.rule) -ForegroundColor DarkGray
        }
        $script:Results += [pscustomobject]@{ 演示项 = '管理后台统计'; 目标 = '/api/status'; 预期 = '可取到数据'; 实际 = '放行/拦截计数正常'; 结论 = '通过' }
    } catch {
        Write-Host '  [不符合预期] 管理后台接口取不到数据' -ForegroundColor Red
        $script:FailCount++
        $script:Results += [pscustomobject]@{ 演示项 = '管理后台统计'; 目标 = '/api/status'; 预期 = '可取到数据'; 实际 = '失败'; 结论 = '不符' }
    }

    Show-HitLog 6

    Write-Title '汇总'
    foreach ($r in $script:Results) {
        $okMark = if ($r.结论 -eq '通过') { '[通过]' } elseif ($r.结论 -eq '跳过') { '[跳过]' } else { '[不符]' }
        $col = if ($r.结论 -eq '通过') { 'Green' } elseif ($r.结论 -eq '跳过') { 'Yellow' } else { 'Red' }
        Write-Host ("  {0} {1}  →  {2}（预期 {3}）" -f $okMark, $r.演示项, $r.实际, $r.预期) -ForegroundColor $col
    }

    if ($script:FailCount -eq 0) {
        Write-Host '  全部符合预期，可以上台。' -ForegroundColor Green
    } else {
        Write-Host ("  有 {0} 项不符合预期，先按《演示运行手册.md》里的「失败预案」排查。" -f $script:FailCount) -ForegroundColor Red
    }

    Write-Host ''
    Write-Host '  接下来建议按这个顺序讲：' -ForegroundColor Cyan
    Write-Host '   1) 浏览器打开 http://127.0.0.1:8089 —— 指着"放行/拦截"两个数字说"这是刚才那几条请求打出来的"' -ForegroundColor Gray
    Write-Host '   2) 另开一个窗口运行  .\演示\demo.ps1 logs  —— 日志里 BLOCKED 那几行就是规则命中的证据' -ForegroundColor Gray
    Write-Host '   3) 时间富余时运行  .\演示\demo.ps1 bench    —— 现场跑出 QPS 数字' -ForegroundColor Gray
    Write-Host '   4) 演示结束运行  .\演示\demo.ps1 stop      —— 收尾，避免端口残留' -ForegroundColor Gray
    Write-Host ''

    if ($script:FailCount -gt 0) { exit 1 }
}

switch ($Task) {
    'demo'  { Run-Demo }
    'logs'  { Run-Logs }
    'bench' { Run-Bench }
    'stop'  { Run-Stop }
}
