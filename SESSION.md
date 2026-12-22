# 口袋切片机 · 场次文件与局域网协议 v3.0.0

Android 和桌面录制器在 XML 旁写入同名的 `*.session.json`。Android 分享时使用 `session.json`。每场放在独立目录内，UTF-8 编码，文件引用只允许同目录文件名。Android 本地另可解析应用自有的 video 目录。读端支持 v1 和 v2，忽略未知字段。v1 无新增数组时沿用单视频逻辑，尝试同名视频、首卷和手动关联。没有视频也可以阅读、搜索、转字幕和制作战报。

## 时间基准

- 时间戳为 UTC ISO 8601。秒数支持小数，区间左闭右开。XML 秒数 X 从本段 live_start_time 起算。场次秒数 T 从 record_start_time 起算，包含断流等待时间。顶层 record_offset_sec 为两者起点差，X = T + record_offset_sec。
- bookmarks、highlights、super_chats、chapters 的 time_sec 与切片边界都用 T。手动同步切段仍保留各段 XML，segment_index 从 1 递增，未切段为 0。切段时恰好位于边界的事件归入后一段。每份场次 JSON 描述对应 XML 所覆盖的所有视频卷，含视频独立切段和断流重连。首卷前的等待和中间缺失区间保留在原时间轴。
- segments 按开始时间排序。xml_start_sec 和 xml_end_sec 是该文件在本 XML 中的覆盖区间，video_duration_sec 是视频媒体时钟估计时长。分段 record_offset_sec 是该视频零点对应的 X，单独切 XML 时可以为负。视频内秒数 V = X − 分段 record_offset_sec。先找完整覆盖请求的分段，再用 V 裁视频、用分段偏移选字幕。回退关键帧后按真实起点归零。
- gaps 的 start_sec / end_sec 使用 X，video_start_sec / video_end_sec 使用 T。与缺口相交、缺文件或跨多卷的单个片段不会拼接压制，请缩短区间或分别导出。互不跨界的多个切片可一次批量路由到各自的视频。
- ROOM_CHANGE 或直播中状态更新引起标题、分区实际变化时生成 chapters。analysis_preset 缺省为 standard，歌回使用 singing。原始弹幕数和峰值保留，热度排名对重复发言降权。

```json
{
  "schema_version": 2,
  "room_id": 123, "uid": 456, "user_name": "主播", "room_title": "直播测试",
  "live_start_time": "2026-01-01T00:00:00.000Z",
  "record_start_time": "2026-01-01T00:00:10.000Z",
  "record_offset_sec": 10, "segment_index": 0,
  "xml_file": "live.xml", "video_file": "live_p01.mp4", "analysis_preset": "singing",
  "segments": [
    {"index":1,"video_file":"live_p01.mp4","xml_start_sec":10,"xml_end_sec":70,"video_duration_sec":60,"record_offset_sec":10},
    {"index":2,"video_file":"live_p02.mp4","xml_start_sec":75,"xml_end_sec":135,"video_duration_sec":60,"record_offset_sec":75}
  ],
  "gaps": [{"start_sec":70,"end_sec":75,"video_start_sec":60,"video_end_sec":65,"reason":"断流重连"}],
  "chapters": [{"time_sec":68,"title":"听众点歌","area":"唱见","parent_area":"音乐"}],
  "bookmarks": [{"time_sec": 55, "start_sec": 10, "end_sec": 60, "title": "精彩回合"}],
  "highlights": [{"time_sec": 82, "start_sec": 70, "end_sec": 90, "title": "好听", "danmaku_count": 30, "peak_per_min": 54}],
  "super_chats": [{"time_sec": 22, "price": 30, "user": "观众", "uid": "789", "message": "加油"}]
}
```

示例中的高能区间 70–90 秒落在第二卷，对应 XML 的 80–100 秒和该卷的 5–25 秒。

## 扫码连接与手机录播库

仅在可信局域网使用。两端都使用临时 TCP 端口，HTTP 明文直连，不经过系统代理。新协议不兼容旧版 UDP 发现和手机出码流程。

1. 电脑在所选私有 IPv4 上监听。二维码为 `bili-connect://<ip>:<port>?code=<六位数字>`，手动输入使用相同字段。手机向 `POST /handshake` 提交 JSON 字段 code、ip、port、device、token。token 由手机随机生成，为 64 个十六进制字符。电脑校验来源 IP、口令和字段，成功一次或错误六次后关闭临时监听。
2. 手机前台服务只接受配对电脑 IP 与 `Authorization: Bearer <token>`。电脑 `GET /library` 获取 files 数组，字段为 id、group_key、group_title、name、kind、size、modified_ms。kind 包括 session、xml、video、ass、clip。id 由组、文件名、类型、长度及修改时间派生。仅扫描应用私有输出、视频和指定切片目录及场次元数据，未读取视频正文。虚拟 session.json 的 size 为 0，下载时才生成，实际长度以 Content-Length 为准。
3. `GET /file/<id>` 仅允许索引里的文件。普通文件支持单范围 `Range: bytes=N-`，续传必须返回 206 和正确的 Content-Range。文件变化时刷新清单。完整传输时双端同步计算 SHA-256，电脑用 `GET /hash/<id>` 比对后将 .part 改名。续传会读本地前缀，手机没有完整摘要时只补算这一文件。完整摘要不能保证不可信网络中的传输安全。
4. `GET /ping` 只检查连接，不重置空闲时钟。刷新、传输和校验会续期。电脑 `GET /disconnect`、手机通知栏或连接页断开，或空闲 30 分钟后关闭服务。

## 回归测试

桌面在 desktop 运行 `python -m unittest discover -s tests -v`。Android 在 android 运行 `gradle testReleaseUnitTest lintRelease`。可选真实 XML 统一通过 BILI_SAMPLE_XML 指定。将 FFmpeg 加入 PATH 后可运行 JVM 中的音视频拼接与解码测试。

跨端回环测试需要 JDK 17，设置 JAVA_HOME 和 POCKET_TEST_CP。后者为 JVM 类路径，包含 Android 编译后的 release 和 releaseUnitTest 类目录，以及 Kotlin stdlib、ZXing core 和 org.json 测试 JAR。运行桌面单测时，test_kotlin_qr_library 将直接解码桌面二维码像素并验证整场与分段续传。

单场分享沿用相同协议。手机仅向清单和下载接口提供所选 XML 对应的场次组，断开后才能重新选择共享范围。

## v3.0.0 配置同步与电脑接力

使用可信局域网和全部录播共享模式。单场分享只提供录播访问。配对沿用前述局域网 HTTP 握手，传输中的同步包单独加密。初次配对和公钥交换依赖局域网可信，无法抵御能篡改配对流量的主动中间人。电脑端按现有配置把登录态保存在本机 Cookie 文件中，注意限制文件访问权限。

- 电脑发送带 Bearer 的 `POST /sync/request`，提交请求 ID、电脑名、P-256 公钥和房间、登录态选择。手机需显式确认，登录态默认不勾选。请求有效期 90 秒。手机后台提示需要通知权限，回到应用内也可确认。
- `GET /sync/bundle/{request_id}` 返回 202 等待、403 拒绝、410 过期或 404 未知。成功时返回 200 和一次性加密包。公钥是 Base64 编码的 DER SPKI。ECDH P-256 共享秘密经 HKDF-SHA256 派生 32 字节密钥，盐为 Bearer 令牌的 UTF-8 字节，info 为 `pocket-sync-v3`。AES-256-GCM 使用 12 字节随机 nonce，请求 ID 的 UTF-8 字节作 AAD，密文包含 16 字节认证标签。
- `rooms_included` 区分授权空列表与未授权房间同步。合并时保留原有房间的备注和开关。覆盖时仅在授权房间后替换列表。录制参数随房间同步，电脑保存目录保持不变。登录态使用 nav 验证。
- 电脑接力先等待本机视频写入，再发送 `POST /control/handoff`。手机收尾指定房间并关闭该房间的监控开关，其他房间继续。电脑等待超时时手机继续录制。
- 电脑工作台按场次保存到独立子目录。手动截断与大小分段均在下一视频关键帧生效。MP4 模式在该场结束时调用 FFmpeg 无损转封装，转换失败保留 FLV。意外退出后，下次启动工作台会恢复未上锁的桌面场次。
