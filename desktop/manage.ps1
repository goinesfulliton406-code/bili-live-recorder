param(
    [Parameter(Mandatory = $true)]
    [ValidateSet("start", "start-bg", "stop", "status", "install-autostart", "uninstall-autostart")]
    [string]$Action
)

$ErrorActionPreference = "Stop"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$PyExe = Join-Path $Root ".venv\Scripts\python.exe"
$PywExe = Join-Path $Root ".venv\Scripts\pythonw.exe"
if (Test-Path -LiteralPath (Join-Path $Root "runtime\python\python.exe")) {
    $PyExe = Join-Path $Root "runtime\python\python.exe"
    $PywExe = Join-Path $Root "runtime\python\pythonw.exe"
}
$ScriptPath = Join-Path $Root "recorder.py"
$LogDir = Join-Path $Root "logs"
$PidFile = Join-Path $LogDir "recorder.pid"
$StopSignal = Join-Path $LogDir "stop.signal"
$LogFile = Join-Path $LogDir "recorder.log"
$ConfigFile = Join-Path $Root "config.json"
$StartupLink = Join-Path ([Environment]::GetFolderPath("Startup")) "BiliDanmakuRecorder.lnk"

function Get-RecorderProcess {
    if (-not (Test-Path -LiteralPath $PidFile)) {
        return $null
    }
    $raw = Get-Content -LiteralPath $PidFile -Raw -ErrorAction SilentlyContinue
    if (-not $raw) { return $null }
    $raw = $raw.Trim()
    if ($raw -notmatch '^\d+$') { return $null }
    $procId = [int]$raw
    $proc = Get-Process -Id $procId -ErrorAction SilentlyContinue
    if ($null -eq $proc) { return $null }
    if ($proc.ProcessName -notmatch '^pythonw?$') { return $null }
    return $proc
}

switch ($Action) {
    "start" {
        $existing = Get-RecorderProcess
        if ($null -ne $existing) {
            Write-Host "录制程序已在运行中 (PID: $($existing.Id))。"
            exit 1
        }
        & $PyExe -u $ScriptPath
        exit $LASTEXITCODE
    }
    "start-bg" {
        $existing = Get-RecorderProcess
        if ($null -ne $existing) {
            Write-Host "录制程序已在后台运行中 (PID: $($existing.Id))。"
            exit 0
        }
        if (-not (Test-Path -LiteralPath $LogDir)) {
            New-Item -ItemType Directory -Path $LogDir -Force | Out-Null
        }
        if (Test-Path -LiteralPath $PidFile) { Remove-Item -LiteralPath $PidFile -Force -ErrorAction SilentlyContinue }
        if (Test-Path -LiteralPath $StopSignal) { Remove-Item -LiteralPath $StopSignal -Force -ErrorAction SilentlyContinue }

        $runner = if (Test-Path -LiteralPath $PywExe) { $PywExe } else { $PyExe }
        Start-Process -FilePath $runner -ArgumentList "`"$ScriptPath`"" -WorkingDirectory $Root -WindowStyle Hidden | Out-Null

        $started = $null
        for ($i = 0; $i -lt 20; $i++) {
            Start-Sleep -Milliseconds 250
            $started = Get-RecorderProcess
            if ($null -ne $started) { break }
        }
        if ($null -ne $started) {
            Write-Host "已启动 口袋切片机 · v3.0.0 (PID: $($started.Id))"
            Write-Host "日志文件: $LogFile"
            exit 0
        }
        Write-Host "启动可能失败，请检查日志: $LogFile"
        exit 1
    }
    "stop" {
        $proc = Get-RecorderProcess
        if ($null -eq $proc) {
            if (Test-Path -LiteralPath $PidFile) { Remove-Item -LiteralPath $PidFile -Force -ErrorAction SilentlyContinue }
            if (Test-Path -LiteralPath $StopSignal) { Remove-Item -LiteralPath $StopSignal -Force -ErrorAction SilentlyContinue }
            Write-Host "录制程序当前未运行。"
            exit 0
        }
        if (-not (Test-Path -LiteralPath $LogDir)) {
            New-Item -ItemType Directory -Path $LogDir -Force | Out-Null
        }
        Set-Content -LiteralPath $StopSignal -Value "stop" -Encoding ASCII
        Write-Host "正在通知录制程序优雅退出并收尾 XML (PID: $($proc.Id))..."
        $exited = $false
        for ($i = 0; $i -lt 40; $i++) {
            Start-Sleep -Milliseconds 250
            if ($null -eq (Get-Process -Id $proc.Id -ErrorAction SilentlyContinue)) {
                $exited = $true
                break
            }
        }
        if (-not $exited) {
            Write-Host "等待超时，正在强制结束进程 (PID: $($proc.Id))..."
            Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue
        }
        if (Test-Path -LiteralPath $PidFile) { Remove-Item -LiteralPath $PidFile -Force -ErrorAction SilentlyContinue }
        if (Test-Path -LiteralPath $StopSignal) { Remove-Item -LiteralPath $StopSignal -Force -ErrorAction SilentlyContinue }
        Write-Host "录制程序已停止。"
        exit 0
    }
    "status" {
        $proc = Get-RecorderProcess
        if ($null -ne $proc) {
            $memMb = [math]::Round($proc.WorkingSet64 / 1MB, 1)
            Write-Host "运行状态: 运行中"
            Write-Host "进程 PID: $($proc.Id)"
            Write-Host "启动时间: $($proc.StartTime)"
            Write-Host "内存占用: $memMb MB"
        } else {
            Write-Host "运行状态: 未运行"
        }

        $autoState = if (Test-Path -LiteralPath $StartupLink) { "已启用 ($StartupLink)" } else { "未启用" }
        Write-Host "开机自启: $autoState"

        if (Test-Path -LiteralPath $ConfigFile) {
            $cfg = Get-Content -LiteralPath $ConfigFile -Raw -Encoding UTF8 | ConvertFrom-Json
            Write-Host "输出目录: $($cfg.output_dir)"
            Write-Host "监控房间:"
            foreach ($r in $cfg.rooms) {
                $flag = if ($r.enabled) { "启用" } else { "禁用" }
                Write-Host "  - [$flag] room_id=$($r.room_id) uid=$($r.uid) alias=$($r.alias)"
            }
        }

        if (Test-Path -LiteralPath $LogFile) {
            Write-Host "--- 最近日志 (最多 10 行) ---"
            Get-Content -LiteralPath $LogFile -Encoding UTF8 -Tail 10 | ForEach-Object { Write-Host $_ }
        } else {
            Write-Host "暂无日志文件: $LogFile"
        }
        exit 0
    }
    "install-autostart" {
        $runner = if (Test-Path -LiteralPath $PywExe) { $PywExe } else { $PyExe }
        $shell = New-Object -ComObject WScript.Shell
        $sc = $shell.CreateShortcut($StartupLink)
        $sc.TargetPath = $runner
        $sc.Arguments = "`"$ScriptPath`""
        $sc.WorkingDirectory = $Root
        $sc.Description = "口袋切片机 · v3.0.0"
        $sc.Save()
        Write-Host "已添加开机自启快捷方式: $StartupLink"
        exit 0
    }
    "uninstall-autostart" {
        if (Test-Path -LiteralPath $StartupLink) {
            Remove-Item -LiteralPath $StartupLink -Force
            Write-Host "已移除开机自启快捷方式: $StartupLink"
        } else {
            Write-Host "未检测到开机自启快捷方式。"
        }
        exit 0
    }
}
