package com.mumaomeme.bilidanmaku.core

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import javax.xml.parsers.DocumentBuilderFactory
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.w3c.dom.Element

class StartupRegressionTest {
    @get:Rule val temp = TemporaryFolder()
    private val src = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
    private val kotlin = File(src, "java/com/mumaomeme/bilidanmaku")
    private fun elements(file: File): List<Element> {
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("*")
        return List(nodes.length) { nodes.item(it) as Element }
    }

    @Test fun allMainViewsBoundBeforeListeners() {
        val code = File(kotlin, "ui/MainActivity.kt").readText()
        val byRoot = mapOf(
            "findViewById" to "activity_main", "paramsSheet.child" to "sheet_record_params",
            "accountSheet.child" to "sheet_account", "keepAliveSheet.child" to "sheet_keep_alive",
        ).mapValues { (_, file) ->
            elements(File(src, "res/layout/$file.xml")).associate {
                it.getAttribute("android:id").substringAfterLast('/') to it.tagName.substringAfterLast('.')
            }
        }
        val bind = code.substringAfter("private fun bindViews()").substringBefore("\n    }")
        val creation = code.substringAfter("override fun onCreate(").substringBefore("\n    }")
        assertTrue(creation.indexOf("bindViews()") in 0 until creation.indexOf("setupListeners()"))
        val fields = Regex("""lateinit var (\w+): (\w+)""").findAll(code).filter { it.groupValues[2] != "UiPreferences" }
        for (match in fields) {
            val (name, type) = match.destructured
            val binding = Regex("""\b$name = ([\w.]+)\(R.id.(\w+)\)""").find(bind)
            assertNotNull("unbound view: $name", binding)
            val (owner, id) = binding!!.destructured
            val views = byRoot.getValue(owner)
            assertTrue("missing id: $id", id in views)
            if (type != "View") assertEquals(name, type, views[id])
        }
    }

    @Test fun layoutsStylesAndNightColors() {
        val res = File(src, "res")
        val styles = File(res, "values").listFiles()!!.filter { it.extension == "xml" }
            .flatMap(::elements).filter { it.tagName == "style" }.associateBy { it.getAttribute("name") }
        assertTrue(styles.getValue("Theme.BiliDanmaku").getAttribute("parent").startsWith("Theme.Material3."))
        for (style in styles.values) {
            val parent = style.getAttribute("parent")
            if (parent.startsWith("Widget.Bili.")) assertTrue(parent, parent in styles)
        }
        for (file in File(res, "layout").listFiles()!!) {
            for (view in elements(file)) {
                val key = file.name + " " + view.getAttribute("android:id")
                assertTrue(key, view.hasAttribute("android:layout_width") && view.hasAttribute("android:layout_height"))
                val name = view.getAttribute("style").removePrefix("@style/")
                if (name.startsWith("Widget.Bili.")) assertTrue(key, name in styles)
            }
        }
        fun colors(dir: String) = elements(File(res, "$dir/colors.xml")).filter { it.tagName == "color" }
            .map { it.getAttribute("name") }.toSet()
        assertTrue(colors("values").containsAll(colors("values-night")))
    }

    @Test fun notificationAndProviderContract() {
        val manifest = elements(File(src, "AndroidManifest.xml"))
        for (filter in manifest.filter { it.tagName == "intent-filter" }) {
            assertTrue((filter.parentNode as Element).hasAttribute("android:exported"))
        }
        val services = manifest.filter { it.tagName == "service" }
        assertEquals(setOf(".service.LanConnectService",".service.RecorderForegroundService"),
            services.map { it.getAttribute("android:name") }.toSet())
        for (service in services) {
            assertEquals("specialUse", service.getAttribute("android:foregroundServiceType"))
            assertEquals("false", service.getAttribute("android:exported"))
        }
        assertTrue(manifest.any { it.getAttribute("android:name")=="android.hardware.camera.any" &&
            it.getAttribute("android:required")=="false" })
        for (permission in listOf("CAMERA","FOREGROUND_SERVICE", "FOREGROUND_SERVICE_SPECIAL_USE", "POST_NOTIFICATIONS")) {
            assertTrue(manifest.any { it.getAttribute("android:name") == "android.permission.$permission" })
        }
        val provider = manifest.single { it.tagName == "provider" }
        assertEquals("false", provider.getAttribute("android:exported"))
        assertEquals("true", provider.getAttribute("android:grantUriPermissions"))
        assertEquals("${'$'}{applicationId}.fileprovider", provider.getAttribute("android:authorities"))
        val paths = elements(File(src, "res/xml/file_paths.xml")).drop(1).map { it.tagName + ":" + it.getAttribute("path") }
        assertEquals(setOf("files-path:output/", "files-path:logs/", "files-path:video/", "cache-path:ass/", "cache-path:pocket/"), paths.toSet())
        val code = File(kotlin, "service/RecorderForegroundService.kt").readText()
        val calls = Regex("""PendingIntent\.get(?:Activity|Service|Broadcast)\(""").findAll(code).toList()
        assertEquals(4, calls.size)
        for (call in calls) {
            var depth = 1
            var end = call.range.last + 1
            while (depth > 0) when (code[end++]) { '(' -> depth++; ')' -> depth-- }
            assertTrue(code.substring(call.range.first, end).contains("PendingIntent.FLAG_IMMUTABLE"))
        }
        val alarm = File(kotlin, "service/KeepAliveAlarmReceiver.kt").readText()
        for (flag in listOf("FLAG_UPDATE_CURRENT", "FLAG_NO_CREATE")) {
            assertTrue(alarm.contains("PendingIntent.$flag or PendingIntent.FLAG_IMMUTABLE"))
        }
    }

    @Test fun legacyConfigStagingAndOldXml() {
        val store = ConfigStore(temp.root)
        val config = temp.newFile("config.json")
        config.writeText("""{"config_version":2,"rooms":[null,{"room_id":7,"alias":"legacy"}]}""")
        assertEquals("legacy", store.loadConfig().rooms.single().alias)
        assertEquals(0, store.loadConfig().replayMinutes)
        config.writeText("""{"replay_minutes":"invalid","rooms":"?"}""")
        assertEquals(0, store.loadConfig().replayMinutes)
        config.writeText("{")
        assertEquals(AppConfig(), store.loadConfig())
        val old = SessionMetadata.fromJson(JSONObject("""{"room_id":7}"""), "legacy")
        assertTrue(old.marks.isEmpty() && old.chapters.isEmpty() && old.spans.isEmpty())
        val damaged = SessionMetadata.fromJson(JSONObject("""{"marks_ms":[null,"bad",101],"spans":[{},null],"chapters":[null,{"ms":200}]}"""), "legacy")
        assertEquals(listOf(101L), damaged.marks)
        assertEquals(200L, damaged.chapters.single().ms)
        assertTrue(damaged.spans.isEmpty())
        val xml = temp.newFile("legacy.xml")
        xml.writeText("""<i><d p="10,1,25,1,0,0,,-1">旧版</d></i>""")
        val doc = DanmakuXmlReader.parse(xml)
        assertTrue(PocketSession.refresh(xml, doc, DanmakuHighlightAnalyzer.analyze(doc)).isEmpty())
        assertTrue(Timeline.files(xml).isEmpty())
        for (data in listOf("""{"segments":[{}]}""", """{"segments":[null]}""", """{"gaps":[{}]}""")) {
            assertTrue(Timeline.route(xml, JSONObject(data), 1.0, 2.0, 0.0).warning.isNotBlank())
        }
        assertNull(Timeline.resolve(xml, ""))
        assertNull(Timeline.resolve(xml, "../test.mp4"))
        val longReport = DanmakuHighlightAnalyzer.analyze(doc.copy(durationSec = 1.7e12))
        assertTrue(longReport.durationSec / longReport.bucketSec <= 16_384)
        assertEquals(1, longReport.totalDanmaku)
    }

    @Test fun crashIsBoundedRedactedAndAlwaysDelegated() {
        val count = AtomicInteger()
        val original = IllegalStateException("Cookie: synthetic-secret", IllegalArgumentException("cause"))
        val previous = Thread.UncaughtExceptionHandler { thread, error ->
            assertSame(Thread.currentThread(), thread)
            assertSame(original, error)
            count.incrementAndGet()
        }
        val log = LastCrashLog(temp.root, "Test Model", 31, "1.9.1 (18)", previous)
        log.uncaughtException(Thread.currentThread(), original)
        val text = requireNotNull(log.read())
        assertTrue(File(temp.root, "last_crash.log").isFile)
        for (expected in listOf("Test Model", "SDK 31", "1.9.1 (18)", "IllegalStateException", "Caused by:", "StartupRegressionTest")) {
            assertTrue(expected, expected in text)
        }
        assertFalse(text.contains("synthetic-secret"))
        val threads = List(4) { Thread { log.uncaughtException(Thread.currentThread(), original) } }
        threads.forEach(Thread::start)
        threads.forEach(Thread::join)
        assertEquals(text.lines().size, log.read()!!.lines().size)
        assertTrue(log.clear())
        assertNull(log.read())
        LastCrashLog(temp.newFile("not-a-directory"), "", 31, "", previous).uncaughtException(Thread.currentThread(), original)
        assertEquals(6, count.get())
        LastCrashLog(temp.root, "", 31, "") { _, _ -> }.uncaughtException(Thread.currentThread(), Error("x".repeat(50000)))
        assertTrue(log.read()!!.length <= 32768)
    }
}
