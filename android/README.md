# B站直播录制 · Android 客户端源码说明

本目录为原生 Android 客户端源码（Kotlin + AndroidX + Material 3，`minSdk 26` / `targetSdk 35`，零 `.so` 原生库，体积约 5.5 MB）。

## 环境要求

- **JDK 17**
- **Android SDK**（`compileSdk 35`、`buildToolsVersion 35.0.0`）
- **Android Studio**（推荐 Ladybug 及以上）或 **Gradle 8.10.2**

## 本地编译与测试

### 方式一：使用 Android Studio
1. 直接在 Android Studio 中打开本 `android/` 目录。
2. 等待 Gradle 同步完成。
3. 运行单元测试或点击 `Build -> Build Bundle(s) / APK(s) -> Build APK(s)`。

### 方式二：命令行（Gradle / PowerShell）
确保已设置 `JAVA_HOME`、`ANDROID_HOME`（或 `ANDROID_SDK_ROOT`），且系统中有 `gradle`（8.10.2+）：

```powershell
# 运行全量单元测试（当前包含 82 项单测与集成测试）并构建 Release APK
.\build_apk.ps1
```

也可以直接调用 Gradle：

```bash
gradle testReleaseUnitTest assembleRelease
```

## Release 签名配置（本地自建，切勿提交到 Git）

`app/build.gradle.kts` 会自动检测 `signing/keystore.properties`：
- 若该文件不存在，构建产物为未签名 Release APK（可用于调试测试）；
- 若需生成正式签名 APK：
  1. 使用 `keytool` 生成你自己的 `signing/release.jks`；
  2. 复制 [`signing/keystore.properties.example`](./signing/keystore.properties.example) 为 `signing/keystore.properties` 并填入你的密钥信息；
  3. `.gitignore` 已默认忽略 `signing/*.jks` 与 `signing/keystore.properties`，请妥善自行备份密钥文件。

## 手机端锁屏保活提示

首次安装打开 App 后，首页顶部会自动识别手机品牌（华为、荣耀、小米/红米/POCO、OPPO/一加/真我、vivo/iQOO、三星等）并展示对应的 3 步保活引导：
1. 跳转对应品牌的后台/自启动管理页放行后台运行；
2. 放行系统电池优化（设为「不受限制」）；
3. 开启常驻通知权限（Android 13+ 前台服务必须）。

如需查看运行诊断日志排查问题，可在 **设置** 页底部 **2.5 秒内连续点击版本号 5 次** 打开隐藏的诊断日志面板。
