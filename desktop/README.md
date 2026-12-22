# 口袋切片机 v3.0.0 · Windows 桌面端

## 桌面工作台

在 Windows 上解压便携包，双击 `burn_danmaku.cmd`。浏览器在本机打开三个工作区，断开手机后仍可剪辑本地素材。便携包内置 Python、图形界面和加密依赖。压制 MP4 另需安装带 libass、libx264 的 FFmpeg，并将它加入 PATH。

1. **手机互联**　手机点「连电脑」扫码配对。用 vivo 风格的卡片或列表浏览录播库，按主播、场次和文件类型筛选。点「下载并进入剪辑」，校验完成后工作台会载入素材。已下载的文件可直接点「载入剪辑」。
2. **电脑录制**　添加直播间，或登录后点「从 B 站关注导入」。选择弹幕 XML、直播视频或同时录制，设置画质、分卷大小和 FLV / MP4。录制中可打点、截断或从手机接力，接力时电脑写入视频后才通知手机停录。点「最近完成」中的场次直接剪辑。
3. **切片压制**　选择场次 JSON、XML 或视频。切换普通场与歌回，点击曲线或高能列表填入起止时间。跨场搜索可把前 45 秒至后 15 秒加入队列。勾选后复制 B 站空降时间轴、导出 CMX 3600 EDL 或批量压制。字号默认 60，轨道默认 8。帧率用于 EDL。点「选取整场」后可导出完整 ASS。战报预览、字幕与视频共用素材旁的「切片输出」目录。仍可用「经典 Tk 窗口」或 `burn_tool.py --tk`。

### 从手机同步房间和登录态

在可信局域网共享全部录播，电脑点「同步配置与账号」，选择合并或覆盖。Cookie 默认不勾选。手机端须在 90 秒内确认。同步包使用 ECDH P-256、HKDF-SHA256 和 AES-256-GCM，单场分享不开放配置同步。初次配对、文件目录和媒体传输使用局域网 HTTP，仅连接自己信任的设备。同步后电脑将登录态保存在本机 Cookie 文件中，请妥善保管。

便携包不含个人配置。首次运行可在电脑录制页面添加房间。若要直接使用传统录制脚本，先从 `config.example.json` 复制一份 `config.json` 并按需修改房间。

## 手机端快速操作

- **首页**　点房间右上角的加号添加直播间。点参数摘要设置弹幕、视频、画质、封装与回溯。监控中改参数，点「需重启」生效。
- **素材**　点迷你热力条看整场曲线，点「切片」调整高能选段，点「战报」预览长图。更多菜单可导出、转 ASS 或单场分享。长按进入多选。
- **设置**　顶部「B 站账号」支持扫码和手动输入 Cookie。「后台保活」可复查权限。2.5 秒内连点底部版本号 5 次打开诊断日志与崩溃记录。

## v3.0.0 · 手机录播库

1. 两端升级到 v3.0.0，连入同一可信局域网。电脑打开 `burn_danmaku.cmd`，进入「手机互联」。多网卡时选择和手机同网段的「电脑局域网地址」。
2. 手机点顶栏右上角「连电脑」，对准电脑二维码。无相机或不想授权时，点「手动输入电脑地址与 6 位码」，地址包含端口。只扫描自己电脑上的二维码。
3. 电脑按场次、弹幕 XML、直播视频或切片包筛选，也能搜索文件名。勾选场次会带上场次清单、XML 和关联视频。只需个别文件可单独勾选。选择保存目录，点「下载所选」，校验完成后可载入剪辑。每场使用独立子目录，再次续传时请选同一保存位置。
4. 暂停后点「继续下载」。网络中断时重新扫码，勾选同一文件，仍选原保存目录。文件发生变化时请刷新列表。已有同名文件不会被覆盖。

从顶栏配对后，电脑可读取应用内全部录播、弹幕及切片。从 XML 卡片的更多菜单选择「局域网单场分享」，仅共享该场。HTTP 明文传输，请勿公开二维码或配对码。手机返回、旋转或切后台后由前台服务维持共享。可从手机连接页、通知栏或电脑断开，空闲 30 分钟自动停止。若连接失败，确认两台设备能互访、路由器未开启客户端隔离、Windows 防火墙允许专用网络访问。手机系统若限制后台活动，请检查电池和通知设置。

## 搜弹幕与高能打点

- **找片段**　素材页选择「搜弹幕」，按正文、观众名或 SC 查找前后对话。手机点结果即可调整切片起止时间，电脑点「加入切片队列」后可继续添加其他场次。默认保留前 45 秒、后 15 秒。
- **看高能**　普通场按独立发言人数和重复度评分，歌回加宽平滑窗口并识别应援词。原始弹幕仍完整保留。淡紫色标记标题或分区变化，灰色斜纹表示视频缺口。跨缺口、跨分段的片段需手动调整范围。
- **抓拍刚才**　手机默认全量录制。点首页参数摘要，开启视频并切换为回溯，选择 3 或 5 分钟并启动监控。首页或通知栏点「抓拍」保存当前连续片段的 MP4、XML、ASS。视频缓存按关键帧滚动，每房上限 300 MiB，实际时长随码率、关键帧间隔和重连变化。重连后重新累计，弹幕仍全量录制。抓拍期间还需为输出文件预留空间。

```powershell
python burn_tool.py --session session.json --preset singing --highlights
python burn_tool.py --xml live.xml --search "好听" --all-xml
python burn_tool.py --xml live.xml --search "观众" --field user
python burn_tool.py --xml live.xml --search "" --field sc
python burn_tool.py --session session.json --select 1,3 --batch-burn --timeline --edl -o clips
```

预设可选 standard 或 singing。场次文件兼容 v1，v2 会为每个勾选片段匹配视频分卷并校正偏移。导出 EDL、空降文案与战报时自动带上章节。

### 标记与切片

在手机录制通知或首页点「打点」，每个正在录制的直播间各保存一条。三秒内重复点击会忽略。默认截取前 45 秒和后 15 秒。同步切段时，恰好落在边界上的标记归入新段。

在素材页点 XML 卡片上的「热力图」，可查看曲线、手动打点、Top 5 和醒目留言。点「无损切这段」可微调秒数、给手动打点命名、选择是否联网还原矢量表情。FLV 或 MP4 以关键帧为起点，实际开始时间可能更早。字幕按实际起点归零。无视频时仍能生成 XML 与 ASS。点「生成战报图」可预览、分享，或保存到 `Pictures/BiliDanmaku/`。公开分享前请检查用户名和留言内容。

「导出或分享场次文件」可带出 `session.json`、XML 和可选的视频。把文件放在电脑同一目录，拖 JSON 到 `burn_danmaku.cmd`。勾选片段后批量压制、导出空降评论或 EDL。点击一行可填入单段压制区间。压制需要本机 FFmpeg（含 libass 和 libx264）。图片表情从 B 站下载，下载失败时使用占位文字。战报使用整场数据。

```powershell
python burn_tool.py --session session.json --batch-burn --select 1,2 -o clips
python burn_tool.py --session session.json --timeline comments.txt --edl cuts.edl --fps 30
python burn_tool.py --session session.json --recap-card recap.png
python burn_tool.py --xml live.xml --recap-card recap.png
```

不指定 `--select` 时处理全部记录，编号从 1 开始，先手动打点再高能。EDL 采用 CMX 3600 非丢帧时间码，默认 30 fps，可选 24、25、30、50 或 60。请按素材设置帧率。导入剪辑软件后如需重连，请指定原始视频。录制开始时间码按 01:00:00:00 排列，源时间码从零计算。

轻量级 B 站直播纯弹幕抓取工具（不下载视频流，低 CPU / 内存 / 磁盘占用），实时落盘标准兼容 XML（含 B 站直播间图片表情 URL、醒目留言 SC、礼物及 `<metadata>`），并附带高能时刻分析与极简一键弹幕压制器（`burn_danmaku.cmd`）。

---

## 一、快速开始

### 方式 A：下载绿色便携版（推荐 Windows 用户）
直接从仓库 **[Releases](../../releases/latest)** 下载 `bili-danmaku-recorder-portable.zip`，解压后双击 `burn_danmaku.cmd` 即可打开工作台，无需额外安装 Python。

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
- **弹幕高能分析 & 一键压制成片（`v3.0.0`）**：双击 `burn_danmaku.cmd`（或把 `.xml`/`.mp4` 拖到该脚本上），自动识别 Top 5 高能时刻、一键填入切片时间区间、导出 `.ass` 字幕或调用本机 FFmpeg 压出带真实 B 站图片表情的硬弹幕 MP4

也可以在 PowerShell 中直接调用 `manage.ps1` 或命令行工具 `burn_tool.py`：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\manage.ps1 -Action start-bg
powershell -NoProfile -ExecutionPolicy Bypass -File .\manage.ps1 -Action status
powershell -NoProfile -ExecutionPolicy Bypass -File .\manage.ps1 -Action stop

# 命令行分析高能 / 仅导出 ASS / 压制片段
.\.venv\Scripts\python.exe burn_tool.py --xml "output\弹幕.xml" --highlights
.\.venv\Scripts\python.exe burn_tool.py --xml "output\弹幕.xml" --ass-only
.\.venv\Scripts\python.exe burn_tool.py --xml "output\弹幕.xml" --video "录播.mp4" --start 05:10 --end 06:40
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
