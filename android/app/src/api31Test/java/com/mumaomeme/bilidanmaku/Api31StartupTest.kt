package com.mumaomeme.bilidanmaku

import com.mumaomeme.bilidanmaku.service.LanConnectService
import com.mumaomeme.bilidanmaku.ui.ConnectActivity
import com.mumaomeme.bilidanmaku.core.Computer
import android.app.Notification
import android.view.View
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.mumaomeme.bilidanmaku.ui.MiniSparklineView
import android.os.Looper
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.FileProvider
import com.mumaomeme.bilidanmaku.core.AppConfig
import com.mumaomeme.bilidanmaku.core.EngineSnapshot
import com.mumaomeme.bilidanmaku.service.RecorderForegroundService
import com.mumaomeme.bilidanmaku.ui.MainActivity
import com.mumaomeme.bilidanmaku.ui.UiPreferences
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], qualifiers = "zh-rCN-xxhdpi")
class Api31StartupTest {
    private val app get() = RuntimeEnvironment.getApplication() as BiliDanmakuApp

    @Test fun cookieRequiresExplicitConsent() {
        val sync = com.mumaomeme.bilidanmaku.core.PhoneSync("fixture")
        val pair = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val req = sync.begin(org.json.JSONObject().put("request_id","dialog").put("computer_name","QA")
            .put("client_pub_spki",java.util.Base64.getEncoder().encodeToString(pair.public.encoded))
            .put("want_rooms",false).put("want_cookie",true))!!
        app.configStore.saveCookies(mapOf("SESSDATA" to "fixture"))
        app.syncConsent.ask(sync,req)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(sync.pending(req))
        val controller = Robolectric.buildActivity(ConnectActivity::class.java).setup()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = requireNotNull(ShadowDialog.getLatestDialog())
            fun boxes(v: View): List<android.widget.CompoundButton> = when (v) {
                is android.widget.CompoundButton -> listOf(v)
                is android.view.ViewGroup -> (0 until v.childCount).flatMap { boxes(v.getChildAt(it)) }
                else -> emptyList()
            }
            val cookie = boxes(dialog.window!!.decorView).first { it.text.contains("Cookie") }
            assertTrue(cookie.isEnabled)
            assertFalse(cookie.isChecked)
            assertTrue(sync.pending(req))
            dialog.findViewById<View>(android.R.id.button1).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("403 Forbidden",sync.poll(req.id).first)
        } finally {
            app.configStore.saveCookies(emptyMap())
            controller.pause().stop().destroy()
        }
    }

    @Test fun lanThumbnails() {
        val root = java.nio.file.Files.createTempDirectory("lan").toFile()
        val out = File(root,"output").apply { mkdirs() }
        val video = File(root,"video").apply { mkdirs() }
        File(out,"主播_1.xml").writeText("""<i><d p="0,1">a</d><d p="1510,1">b</d></i>""")
        File(video,"bad.flv").writeText("not a video")
        val card = android.graphics.Bitmap.createBitmap(640, 1280, android.graphics.Bitmap.Config.ARGB_8888)
        File(out,"战报.png").outputStream().use { card.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
        card.recycle()
        val loop = java.net.InetAddress.getByName("127.0.0.1")
        try {
            com.mumaomeme.bilidanmaku.core.PhoneLibraryServer(out,video,root,loop,loop).start().use { server ->
                fun get(path: String, code: Int = 200): ByteArray {
                    val http = java.net.URL("http://127.0.0.1:" + server.port + path)
                        .openConnection(java.net.Proxy.NO_PROXY) as java.net.HttpURLConnection
                    http.readTimeout = 4000
                    http.setRequestProperty("Authorization","Bearer " + server.token)
                    try {
                        assertEquals(path, code, http.responseCode)
                        return http.inputStream.use { it.readBytes() }
                    } finally { http.disconnect() }
                }
                val items = org.json.JSONObject(String(get("/index"))).getJSONArray("files")
                val byKind = (0 until items.length()).associate {
                    val row = items.getJSONObject(it)
                    row.getString("kind") to ("/thumb/" + row.getString("id"))
                }
                for (kind in listOf("xml", "recap")) {
                    val path = byKind.getValue(kind)
                    val bytes = get(path)
                    assertTrue(bytes.size > 100)
                    if (kind == "xml") assertArrayEquals(byteArrayOf(-119,80,78,71,13,10,26,10),bytes.copyOf(8))
                    val image = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    assertEquals(320,image.width)
                    assertEquals(180,image.height)
                    image.recycle()
                    assertArrayEquals(bytes, get(path))
                }
                assertTrue(get(byKind.getValue("video"), 204).isEmpty())
                assertEquals(2, File(root,"lan_thumbs").listFiles()!!.size)
            }
        } finally { root.deleteRecursively() }
    }

    private fun launchAndInflate() {
        ShadowBuild.setManufacturer("HUAWEI")
        ShadowBuild.setBrand("HUAWEI")
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            for (field in R.layout::class.java.fields) {
                activity.layoutInflater.inflate(field.getInt(null), FrameLayout(activity), false)
            }
            shadowOf(Looper.getMainLooper()).idle()
            controller.recreate()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun awaitUi(message: String, ready: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        repeat(500) {
            main.idle()
            if (ready()) return
            Thread.sleep(12)
        }
        fail(message)
    }

    private fun exerciseNavigation() {
        ShadowBuild.setManufacturer("HUAWEI")
        ShadowBuild.setBrand("HUAWEI")
        app.configStore.saveConfig(AppConfig(rooms = emptyList()))
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val screen = controller.get()
            val nav = screen.findViewById<BottomNavigationView>(R.id.bottomNav)
            fun click(id: Int) = assertTrue(screen.findViewById<View>(id).performClick())
            fun dialog(id: Int): android.app.Dialog {
                val sheet = requireNotNull(ShadowDialog.getLatestDialog())
                assertTrue(sheet.isShowing)
                assertNotNull(sheet.findViewById<View>(id))
                return sheet
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("首页", "素材", "设置"), (0 until nav.menu.size()).map { nav.menu.getItem(it).title.toString() })
            assertTrue(screen.findViewById<View>(R.id.tabOverview).isShown)
            assertEquals(View.GONE, screen.findViewById<View>(R.id.metricsRow).visibility)
            assertEquals("待命中", screen.findViewById<TextView>(R.id.tvHeroState).text.toString())
            assertTrue(screen.findViewById<View>(R.id.keepAliveAlert).isShown)
            click(R.id.keepAliveAlert)
            dialog(R.id.btnBatteryIgnore).also {
                assertTrue(it.findViewById<View>(R.id.cbHuaweiManualConfirmed).isShown)
                it.dismiss()
            }
            click(R.id.btnParams)
            val params = dialog(R.id.swQuickVideo)
            params.findViewById<View>(R.id.swQuickVideo).performClick()
            params.findViewById<View>(R.id.btnQuickFmtMp4).performClick()
            assertTrue(screen.findViewById<TextView>(R.id.btnParams).text.contains("MP4"))
            params.findViewById<View>(R.id.btnReplay3).performClick()
            assertEquals(3, app.configStore.loadConfig().replayMinutes)
            params.findViewById<View>(R.id.btnReplay5).performClick()
            assertEquals(5, app.configStore.loadConfig().replayMinutes)
            assertTrue(params.findViewById<View>(R.id.btnUnlockQuality).isShown)
            params.findViewById<View>(R.id.btnUnlockQuality).performClick()
            dialog(R.id.btnStartQr).dismiss()
            params.dismiss()
            for ((tab, page) in listOf(R.id.nav_files to R.id.tabFiles, R.id.nav_settings to R.id.tabSettings,
                R.id.nav_overview to R.id.tabOverview, R.id.nav_settings to R.id.tabSettings)) {
                nav.selectedItemId = tab
                assertTrue(screen.findViewById<View>(page).isShown)
                click(R.id.btnConnect)
                assertEquals(ConnectActivity::class.java.name, shadowOf(screen).nextStartedActivity.component?.className)
            }
            click(R.id.rowAccount)
            dialog(R.id.btnStartQr).also {
                it.findViewById<View>(R.id.btnToggleManualCookie).performClick()
                assertTrue(it.findViewById<View>(R.id.etManualCookie).isShown)
                it.dismiss()
            }
            click(R.id.rowKeepAliveCheck)
            dialog(R.id.btnNotifPerm).dismiss()
            assertEquals("口袋切片机 v" + BuildConfig.VERSION_NAME, screen.findViewById<TextView>(R.id.tvSettingsVersion).text.toString())
            repeat(5) { click(R.id.tvSettingsVersion) }
            dialog(R.id.tvDiagLogs).dismiss()
            nav.selectedItemId = R.id.nav_overview
            LanConnectService.status.value = "已连接 · 192.168.1.2"
            awaitUi("sharing bar") { screen.findViewById<View>(R.id.sharingBar).isShown }
            assertEquals("已连", screen.findViewById<TextView>(R.id.btnConnect).text.toString())
            click(R.id.btnDisconnect)
            assertEquals(LanConnectService.STOP, shadowOf(app).nextStartedService.action)
            LanConnectService.status.value = "连接已断开"
            awaitUi("sharing cleared") { !screen.findViewById<View>(R.id.sharingBar).isShown }
            val render = MainActivity::class.java.getDeclaredMethod("renderEngineSnapshot", EngineSnapshot::class.java)
            render.isAccessible = true
            render.invoke(screen, EngineSnapshot(running = true, activeConfig = AppConfig(recordVideo = true, replayMinutes = 3)))
            for (id in listOf(R.id.metricsRow, R.id.btnCapture, R.id.btnMarkNow, R.id.btnSplitNow, R.id.btnRestartEngine))
                assertTrue(screen.findViewById<View>(id).isShown)
            assertEquals("停止", screen.findViewById<TextView>(R.id.btnToggleEngine).text.toString())
            render.invoke(screen, EngineSnapshot())
            assertFalse(screen.findViewById<View>(R.id.btnRestartEngine).isShown)
        } finally {
            LanConnectService.status.value = ""
            controller.pause().stop().destroy()
        }
    }

    @Test fun threeTabsAndSheets() = exerciseNavigation()

    @Test @Config(qualifiers = "zh-rCN-night-xxhdpi")
    fun nightThreeTabsAndSheets() = exerciseNavigation()

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-night-xxhdpi")
    fun smallScreenVideoCardActions() {
        app.configStore.saveConfig(AppConfig(rooms = emptyList()))
        File(app.configStore.videoDir, "first.flv").writeText("fixture")
        File(app.configStore.videoDir, "second.mp4").writeText("fixture")
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val screen = controller.get()
            screen.findViewById<BottomNavigationView>(R.id.bottomNav).selectedItemId = R.id.nav_files
            screen.findViewById<View>(R.id.btnFilterVideo).performClick()
            val list = screen.findViewById<android.widget.LinearLayout>(R.id.filesContainer)
            awaitUi("video cards") { list.childCount == 2 }
            val actions = (0 until list.childCount).associate {
                val card = list.getChildAt(it)
                assertFalse(card.findViewById<View>(R.id.btnFileRecap).isShown)
                assertFalse(card.findViewById<View>(R.id.miniSparkline).isShown)
                card.findViewById<TextView>(R.id.tvFileFormatBadge).text.toString() to
                    listOf(R.id.btnFilePrimary, R.id.btnFileSecondary).map { id -> card.findViewById<TextView>(id).text.toString() }
            }
            assertEquals(listOf("转 MP4", "导出"), actions["FLV"])
            assertEquals(listOf("存相册", "分享"), actions["MP4"])
            list.getChildAt(0).findViewById<View>(R.id.btnFileMore).performLongClick()
            awaitUi("video selection") { screen.findViewById<View>(R.id.btnBatchShare).isShown }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun materialCardsAndActions() {
        app.configStore.saveConfig(AppConfig(rooms = emptyList()))
        File(app.configStore.outputDir, "demo.xml").writeText(buildString {
            append("<i><metadata><user_name>测试</user_name></metadata>")
            repeat(70) { append("""<d p="$it,1,25,1,0,0,,-1" uid="$it">测试弹幕</d>""") }
            append("</i>")
        })
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val screen = controller.get()
            screen.findViewById<BottomNavigationView>(R.id.bottomNav).selectedItemId = R.id.nav_files
            awaitUi("sparkline density") { screen.findViewById<MiniSparklineView>(R.id.miniSparkline)?.hasData == true }
            val spark = screen.findViewById<MiniSparklineView>(R.id.miniSparkline)
            assertTrue(spark.isShown)
            spark.layout(0, 0, 640, 96)
            spark.draw(android.graphics.Canvas(android.graphics.Bitmap.createBitmap(640, 96, android.graphics.Bitmap.Config.ARGB_8888)))
            screen.findViewById<View>(R.id.quickSearch).performClick()
            requireNotNull(ShadowDialog.getLatestDialog()).also {
                assertNotNull(it.findViewById<View>(R.id.chatQuery))
                it.dismiss()
            }
            for (id in listOf(R.id.miniSparkline, R.id.btnFilePrimary)) {
                screen.findViewById<View>(id).performClick()
                val sheet = requireNotNull(ShadowDialog.getLatestDialog())
                assertTrue(sheet.findViewById<View>(R.id.viewDanmakuCurve).isShown)
                awaitUi("analysis loaded") { sheet.findViewById<TextView>(R.id.tvXmlPreviewSubtitle).text.contains("弹幕 70") }
                val chart = sheet.findViewById<View>(R.id.viewDanmakuCurve)
                chart.layout(0, 0, 690, 230)
                chart.draw(android.graphics.Canvas(android.graphics.Bitmap.createBitmap(690, 230, android.graphics.Bitmap.Config.ARGB_8888)))
                sheet.dismiss()
            }
            screen.findViewById<View>(R.id.btnFileSecondary).performClick()
            val analysis = requireNotNull(ShadowDialog.getLatestDialog())
            awaitUi("clip range") { ShadowDialog.getLatestDialog()?.findViewById<View>(R.id.clipStart) != null }
            ShadowDialog.getLatestDialog().dismiss()
            analysis.dismiss()
            screen.findViewById<View>(R.id.btnFileRecap).performClick()
            awaitUi("recap image") {
                ShadowDialog.getLatestDialog()?.findViewById<android.widget.ImageView>(R.id.recapImage)?.drawable != null
            }
            ShadowDialog.getLatestDialog().dismiss()
            assertTrue(screen.findViewById<View>(R.id.cardFileRoot).performLongClick())
            awaitUi("batch mode") { screen.findViewById<View>(R.id.layoutFileBatchBar).isShown }
            assertTrue(screen.findViewById<TextView>(R.id.tvBatchSelectSummary).text.startsWith("已选 1 项 ·"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun cleanLaunch() = launchAndInflate()

    @Test @Config(qualifiers = "zh-rCN-night-xxhdpi")
    fun upgradeWithLegacyXmlAndUnexpectedPreferenceTypes() {
        app.getSharedPreferences("bili_ui_prefs", 0).edit()
            .putInt("theme_mode", 99).putString("oem_startup_confirmed", "old").commit()
        val prefs = UiPreferences(app)
        assertEquals(UiPreferences.ThemeMode.SYSTEM, prefs.getThemeMode())
        assertFalse(prefs.isOemStartupConfirmed())
        File(app.filesDir, "config.json").writeText("""{"config_version":2,"rooms":[],"record_video":true}""")
        File(app.configStore.outputDir, "old.xml").writeText("<i><metadata/></i>")
        launchAndInflate()
    }

    @Test fun diagnosticDrawerIncludesCrashWithoutRuntimeLogs() {
        File(app.filesDir, "last_crash.log").writeText("TestException: example")
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            repeat(5) { controller.get().findViewById<TextView>(R.id.tvSettingsVersion).performClick() }
            val dialog = requireNotNull(ShadowDialog.getLatestDialog())
            assertTrue(dialog.findViewById<TextView>(R.id.tvDiagLogs).text.startsWith("【上次崩溃】"))
            assertFalse(dialog.findViewById<android.widget.CompoundButton>(R.id.swDiagLogAutoScroll).isChecked)
            assertTrue(dialog.findViewById<TextView>(R.id.btnDiagShareLogs).isEnabled)
            dialog.findViewById<TextView>(R.id.btnDiagCopyLogs).performClick()
            val clip = app.getSystemService(android.content.ClipboardManager::class.java)?.primaryClip
            assertTrue(clip!!.getItemAt(0).text.contains("TestException"))
            dialog.dismiss()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun notificationActionsAndProviderUris() {
        val controller = Robolectric.buildService(RecorderForegroundService::class.java).create()
        try {
            val snapshot = EngineSnapshot(activeConfig = AppConfig(replayMinutes = 3), isRecordingVideoAny = true)
            val method = RecorderForegroundService::class.java.getDeclaredMethod("buildNotification", EngineSnapshot::class.java)
            method.isAccessible = true
            val notification = method.invoke(controller.get(), snapshot) as Notification
            assertTrue(notification.contentIntent.isImmutable)
            assertEquals(3, notification.actions.size)
            assertTrue(notification.actions.all { it.actionIntent.isImmutable })
            for (root in listOf(app.configStore.outputDir, app.configStore.videoDir, app.configStore.logsDir,
                File(app.cacheDir, "ass"), File(app.cacheDir, "pocket"))) {
                // AndroidX appends '/' to the canonical root. Robolectric uses the host JVM's File.
                val child = if (File.separatorChar == '/') File(root, "sub/test") else object : File(root, "sub/test") {
                    override fun getCanonicalPath() = root.canonicalPath + "/sub/test"
                }
                val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", child)
                assertEquals("content", uri.scheme)
                assertEquals(listOf("sub", "test"), uri.pathSegments.drop(1))
            }
        } finally {
            controller.destroy()
        }
    }

    @Test fun scanBindingsAndRecreation() {
        LanConnectService.status.value = ""
        val controller = Robolectric.buildActivity(ConnectActivity::class.java).setup()
        try {
            val screen = controller.get()
            assertEquals("口袋切片机",screen.getString(R.string.app_name))
            assertNotNull(screen.findViewById<android.view.TextureView>(R.id.scanPreview))
            for (id in listOf(R.id.scanFrame,R.id.scanLight,R.id.changeMode,R.id.manualForm,
                R.id.relayDetail,R.id.computerCode,R.id.computerAddress,R.id.connectAction,R.id.closeScan))
                assertNotNull(screen.findViewById<android.view.View>(id))
            if (screen.findViewById<android.view.View>(R.id.manualForm).visibility!=android.view.View.VISIBLE)
                screen.findViewById<TextView>(R.id.changeMode).performClick()
            screen.findViewById<TextView>(R.id.computerAddress).text = "bad"
            screen.findViewById<TextView>(R.id.connectAction).performClick()
            assertTrue(screen.findViewById<TextView>(R.id.relayDetail).text.contains("核对"))
            assertEquals("001234",Computer.parse("bili-connect://192.168.1.2:5000?code=001234").code)
            LanConnectService.status.value = "已连接 · 192.168.1.2"
            controller.recreate()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("断开连接",controller.get().findViewById<TextView>(R.id.connectAction).text.toString())
        } finally {
            controller.pause().stop().destroy()
            LanConnectService.status.value = ""
        }
    }

    @Test fun libraryNotification() {
        val svc = Robolectric.buildService(LanConnectService::class.java).create()
        try {
            val info = app.packageManager.getServiceInfo(android.content.ComponentName(app,LanConnectService::class.java),0)
            assertFalse(info.exported)
            assertEquals(0,LanConnectService.foregroundType())
            for (connected in listOf(false,true)) {
                val note = svc.get().notification(connected)
                assertTrue(note.contentIntent.isImmutable)
                assertTrue(note.actions.single().actionIntent.isImmutable)
                assertEquals("断开连接",note.actions.single().title)
                if (connected) assertEquals("口袋切片机 · 已连接电脑",note.extras.getString(Notification.EXTRA_TITLE))
            }
        } finally { svc.destroy() }
    }
}
