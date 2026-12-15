# B站直播弹幕自动录制工具 · 桌面端（Desktop）

轻量级 B 站直播纯弹幕抓取工具（不下载视频流，低 CPU / 内存 / 磁盘占用），实时落盘标准兼容 XML（含 B 站直播间图片表情 URL、醒目留言 SC、礼物及 `<metadata>`）。

---

## 一、快速开始

### 方式 A：下载绿色便携版（推荐 Windows 用户）
直接从仓库 **[Releases](../../releases/latest)** 下载 `bili-danmaku-recorder-portable.zip`，解压后按下方步骤修改 `config.json` 并双击 `start_background.cmd` 即可运行，无需额外安装 Python。

### 方式 B：从源码运行（Python 3.10+）
在当前 `desktop/` 目录打开终端：

```powershell
# 1. 创建虚拟环境并安装依赖
python -m venv .venv
.\.venv\Scripts\pip.exe install -r requirements.txt

# 2. 复制示例配置文件（按需修改 rooms 列表）
Copy-Item config.example.json config.json
Copy-Item cookie.example.txt cookie.txt

# 3. 运行单元测试（可选）
.\.venv\Scripts\python.exe -m unittest discover -s tests -p "test_*.py"
```

---

## 二、日常使用（Windows 一键脚本）

- **后台常驻启动**：双击 `start_background.cmd`（无黑框常驻运行）
- **前台启动（查看实时日志）**：双击 `start.cmd`（按 `Ctrl+C` 优雅退出）
- **查看运行状态与最近日志**：双击 `status.cmd`
- **优雅停止后台录制**：双击 `stop.cmd`（会自动补写 `<live_end_time>` 并输出完整 XML 后退出）

也可以在 PowerShell 中直接调用 `manage.ps1`：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\manage.ps1 -Action start-bg
powershell -NoProfile -ExecutionPolicy Bypass -File .\manage.ps1 -Action status
powershell -NoProfile -ExecutionPolicy Bypass -File .\manage.ps1 -Action stop
```

---

## 三、修改监控主播 / 房间号

编辑 `config.json` 中的 `"rooms"` 列表即可增删监控房间（支持长号和短号，`uid` 可留空由程序自动查询）：

```json
{
  "rooms": [
    {
      "room_id": 1967212929,
      "uid": 1848752274,
      "alias": "沐毛Meme",
      "enabled": true
    },
    {
      "room_id": 123456,
      "uid": null,
      "alias": "备用主播",
      "enabled": false
    }
  ]
}
```

修改后重启录制工具（执行 `stop.cmd` 再执行 `start_background.cmd`）即可生效。

---

## 四、可选配置本地 B 站 Cookie

- **默认无 Cookie 开箱即用**：程序会自动申请匿名 `buvid3` 与 WBI 签名连接 B 站弹幕服务器。匿名模式下 B 站会对观众用户名和 UID 脱敏（如 `张***`、`uid="0"`），但**不影响**弹幕正文、图片表情 URL、SC、颜色与时间轴的生成和视频压制。
- **如需完整未脱敏用户名，或遇到匿名风控限流**：
  1. 在浏览器登录 `https://live.bilibili.com/`，按 `F12` 打开开发者工具 → **网络 (Network)** → 刷新页面 → 复制任意请求标头中的整行 `Cookie`。
  2. 将整行 Cookie 粘贴到同目录 `cookie.txt` 的非 `#` 注释行（或填入 `config.json` 的 `"cookie"` 字段）。
  3. 重启录制程序生效。**请妥善保管 `cookie.txt`，切勿分享或上传给他人。**

---

## 五、可选开机自启

### 方法 A：一键添加 Windows 启动项（推荐，无需管理员权限）

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\manage.ps1 -Action install-autostart
```

取消开机自启：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\manage.ps1 -Action uninstall-autostart
```

### 方法 B：Windows 任务计划程序（可选）

新建基本任务，触发器选「当前用户登录时」，操作选「启动程序」：
- 程序或脚本：`<你的安装目录>\.venv\Scripts\pythonw.exe`（便携版为 `<你的解压目录>\runtime\python\pythonw.exe`）
- 参数：`recorder.py`
- 起始于：`<你的安装目录>`

---

## 六、输出文件与防丢机制

- **输出目录**：默认保存在 `output/`，命名格式为：
  `{主播名}_{UID}_{YYYYMMDD-HHMMSS}_{安全直播标题}.xml`
- **时间基准**：文件名中的时间采用北京时间（UTC+8），XML `<metadata>` 中的 `<live_start_time>`、`<record_start_time>`、`<live_end_time>` 采用 ISO-8601 UTC（`...Z`）格式，弹幕 `p[0]` 与 `<sc ts="...">` 为相对开播秒数。
- **断线重连与防崩溃**：直播期间实时追加写入 `output/.recording/*.events.part`，断线自动指数退避重连并去重；下播确认或执行 `stop.cmd` 后自动补写 `<live_end_time>` 并原子生成最终 `.xml`；若遭遇意外断电，下次启动会自动恢复并收尾未完成的缓存记录。
- **日志位置**：`logs/recorder.log`（自动轮转，单文件上限 5 MB）。
