package com.mumaomeme.bilidanmaku.core

import java.util.Locale

enum class OemBrand {
    HUAWEI,
    HONOR,
    XIAOMI,
    OPPO_FAMILY,
    VIVO,
    SAMSUNG,
    MEIZU,
    GENERIC,
}

data class OemIntentTarget(
    val packageName: String,
    val className: String? = null,
    val extras: Map<String, String> = emptyMap(),
)

data class OemSettingsAction(
    val label: String,
    val hint: String,
    val launchToastText: String,
    val fallbackToastText: String,
    val fallbackSnackbarText: String,
    val targets: List<OemIntentTarget>,
)

data class OemKeepAliveProfile(
    val brand: OemBrand,
    val brandDisplayName: String,
    val needsOemManual: Boolean,
    val settingsRowLabel: String,
    val readyCardTitle: String,
    val readyStartupLabel: String,
    val readyStartupDesc: String,
    val readyOpenButtonText: String,
    val warnSummary: String,
    val stepTitle: String,
    val stepSubtitle: String,
    val confirmCheckboxText: String,
    val confirmSnackbarText: String,
    val launchToastText: String,
    val fallbackToastText: String,
    val fallbackSnackbarText: String,
    val actions: List<OemSettingsAction>,
) {
    val targets: List<OemIntentTarget>
        get() = actions.flatMap { it.targets }
}

object OemKeepAliveGuide {

    const val TOKEN_APP_PACKAGE = "__APP_PACKAGE__"
    const val TOKEN_APP_LABEL = "__APP_LABEL__"

    private val TOKEN_SPLIT_REGEX = Regex("[^a-z0-9]+")

    private val HUAWEI_TARGETS = listOf(
        OemIntentTarget(
            packageName = "com.huawei.systemmanager",
            className = "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        ),
        OemIntentTarget(
            packageName = "com.huawei.systemmanager",
            className = "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity",
        ),
        OemIntentTarget(
            packageName = "com.huawei.systemmanager",
            className = "com.huawei.systemmanager.optimize.process.ProtectActivity",
        ),
    )

    private val HONOR_TARGETS = listOf(
        OemIntentTarget(
            packageName = "com.hihonor.systemmanager",
            className = "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        ),
        OemIntentTarget(
            packageName = "com.hihonor.systemmanager",
            className = "com.hihonor.systemmanager.appcontrol.activity.StartupAppControlActivity",
        ),
    ) + HUAWEI_TARGETS.take(2)

    private val XIAOMI_AUTOSTART_TARGETS = listOf(
        OemIntentTarget(
            packageName = "com.miui.securitycenter",
            className = "com.miui.permcenter.autostart.AutoStartManagementActivity",
        ),
    )

    private val XIAOMI_POWER_TARGETS = listOf(
        OemIntentTarget(
            packageName = "com.miui.powerkeeper",
            className = "com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
            extras = mapOf(
                "package_name" to TOKEN_APP_PACKAGE,
                "package_label" to TOKEN_APP_LABEL,
            ),
        ),
        OemIntentTarget(
            packageName = "com.miui.powerkeeper",
            className = "com.miui.powerkeeper.ui.HiddenAppsContainerManagementActivity",
        ),
        OemIntentTarget(
            packageName = "com.miui.securitycenter",
            className = "com.miui.powercenter.PowerSettings",
        ),
    )

    private val OPPO_BATTERY_TARGETS = listOf(
        OemIntentTarget(
            packageName = "com.oplus.battery",
            className = "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity",
        ),
        OemIntentTarget(
            packageName = "com.coloros.oppoguardelf",
            className = "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity",
        ),
    )

    private val OPPO_AUTOSTART_TARGETS = listOf(
        OemIntentTarget(
            packageName = "com.coloros.safecenter",
            className = "com.coloros.safecenter.permission.startup.StartupAppListActivity",
        ),
        OemIntentTarget(
            packageName = "com.coloros.safecenter",
            className = "com.coloros.safecenter.startupapp.StartupAppListActivity",
        ),
        OemIntentTarget(
            packageName = "com.oppo.safe",
            className = "com.oppo.safe.permission.startup.StartupAppListActivity",
        ),
    )

    private val VIVO_AUTOSTART_TARGETS = listOf(
        OemIntentTarget(
            packageName = "com.iqoo.secure",
            className = "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
        ),
        OemIntentTarget(
            packageName = "com.vivo.permissionmanager",
            className = "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
        ),
        OemIntentTarget(
            packageName = "com.iqoo.secure",
            className = "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
        ),
    )

    private val VIVO_BATTERY_TARGETS = listOf(
        OemIntentTarget(
            packageName = "com.vivo.abe",
            className = "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity",
        ),
    )

    private val SAMSUNG_TARGETS = listOf(
        OemIntentTarget(
            packageName = "com.samsung.android.lool",
            className = "com.samsung.android.sm.battery.ui.BatteryActivity",
        ),
        OemIntentTarget(
            packageName = "com.samsung.android.sm_cn",
            className = "com.samsung.android.sm.battery.ui.BatteryActivity",
        ),
        OemIntentTarget(
            packageName = "com.samsung.android.sm",
            className = "com.samsung.android.sm.battery.ui.BatteryActivity",
        ),
    )

    private val MEIZU_TARGETS = listOf(
        OemIntentTarget(
            packageName = "com.meizu.safe",
            className = "com.meizu.safe.permission.SmartBGActivity",
        ),
        OemIntentTarget(
            packageName = "com.meizu.safe",
            className = "com.meizu.safe.powerui.PowerAppPermissionActivity",
        ),
    )

    val ALL_QUERIED_OEM_PACKAGES: Set<String> = (
        HUAWEI_TARGETS +
            HONOR_TARGETS +
            XIAOMI_AUTOSTART_TARGETS +
            XIAOMI_POWER_TARGETS +
            OPPO_BATTERY_TARGETS +
            OPPO_AUTOSTART_TARGETS +
            VIVO_AUTOSTART_TARGETS +
            VIVO_BATTERY_TARGETS +
            SAMSUNG_TARGETS +
            MEIZU_TARGETS
        ).mapTo(linkedSetOf()) { it.packageName }

    internal fun tokenize(raw: String?): List<String> =
        raw.orEmpty()
            .trim()
            .lowercase(Locale.US)
            .split(TOKEN_SPLIT_REGEX)
            .filter { it.isNotEmpty() }

    private fun matchAlias(raw: String?): OemKeepAliveProfile? {
        val tokens = tokenize(raw).toSet()
        if (tokens.isEmpty()) return null
        return when {
            "honor" in tokens || "hihonor" in tokens -> buildHonorProfile()
            "huawei" in tokens -> buildHuaweiProfile()
            "redmi" in tokens -> buildXiaomiProfile("红米")
            "poco" in tokens -> buildXiaomiProfile("POCO")
            "xiaomi" in tokens || "blackshark" in tokens -> buildXiaomiProfile("小米")
            "oneplus" in tokens -> buildOppoFamilyProfile("一加")
            "realme" in tokens -> buildOppoFamilyProfile("真我")
            "oppo" in tokens -> buildOppoFamilyProfile("OPPO")
            "iqoo" in tokens -> buildVivoProfile("iQOO")
            "vivo" in tokens -> buildVivoProfile("vivo")
            "samsung" in tokens -> buildSamsungProfile()
            "meizu" in tokens -> buildMeizuProfile()
            else -> null
        }
    }

    fun detectProfile(manufacturer: String?, brand: String?): OemKeepAliveProfile =
        matchAlias(brand) ?: matchAlias(manufacturer) ?: buildGenericProfile()

    fun resolveExtras(target: OemIntentTarget, appPackageName: String, appLabel: String): Map<String, String> {
        if (target.extras.isEmpty()) return emptyMap()
        return target.extras.mapValues { (_, raw) ->
            when (raw) {
                TOKEN_APP_PACKAGE -> appPackageName
                TOKEN_APP_LABEL -> appLabel
                else -> raw
            }
        }
    }

    fun formatSettingsVersionFooter(versionName: String?): String {
        val clean = versionName.orEmpty().trim().trimStart('v', 'V')
        return if (clean.isEmpty()) {
            "修改即时保存 · 录制中修改将提示重启"
        } else {
            "v$clean · 修改即时保存 · 录制中修改将提示重启"
        }
    }

    private fun buildHuaweiProfile() = OemKeepAliveProfile(
        brand = OemBrand.HUAWEI,
        brandDisplayName = "华为",
        needsOemManual = true,
        settingsRowLabel = "华为锁屏保活检查",
        readyCardTitle = "华为保活已就绪",
        readyStartupLabel = "应用启动管理",
        readyStartupDesc = "手动管理 · 自启动 / 关联启动 / 后台活动",
        readyOpenButtonText = "打开启动管理",
        warnSummary = "华为「手机管家」会在锁屏后清理自动管理的应用，录制将中断。",
        stepTitle = "应用启动管理设为手动",
        stepSubtitle = "关闭「自动管理」，三项全开（建议多任务卡片下拉加锁）",
        confirmCheckboxText = "我已在「应用启动管理」中设为手动（系统无法自动检测）",
        confirmSnackbarText = "已确认「应用启动管理」设为手动",
        launchToastText = "找到「B站直播录制」，关闭自动管理并三项全开",
        fallbackToastText = "请在应用信息 → 耗电/启动管理中允许后台运行",
        fallbackSnackbarText = "请手动打开「手机管家 → 应用启动管理」设为手动三项全开",
        actions = listOf(
            OemSettingsAction(
                label = "打开应用启动管理",
                hint = "关闭「自动管理」，开启允许自启动 / 关联启动 / 后台活动",
                launchToastText = "找到「B站直播录制」，关闭自动管理并三项全开",
                fallbackToastText = "请在应用信息 → 耗电/启动管理中允许后台运行",
                fallbackSnackbarText = "请手动打开「手机管家 → 应用启动管理」设为手动三项全开",
                targets = HUAWEI_TARGETS,
            ),
        ),
    )

    private fun buildHonorProfile() = OemKeepAliveProfile(
        brand = OemBrand.HONOR,
        brandDisplayName = "荣耀",
        needsOemManual = true,
        settingsRowLabel = "荣耀锁屏保活检查",
        readyCardTitle = "荣耀保活已就绪",
        readyStartupLabel = "应用启动管理",
        readyStartupDesc = "手动管理 · 自启动 / 关联启动 / 后台活动",
        readyOpenButtonText = "打开启动管理",
        warnSummary = "荣耀「荣耀手机管家」会在锁屏后限制自动管理的应用，录制将中断。",
        stepTitle = "应用启动管理设为手动",
        stepSubtitle = "关闭「自动管理」，三项全开（建议多任务卡片下拉加锁）",
        confirmCheckboxText = "我已在「应用启动管理」中设为手动（系统无法自动检测）",
        confirmSnackbarText = "已确认荣耀「应用启动管理」设为手动",
        launchToastText = "找到「B站直播录制」，关闭自动管理并三项全开",
        fallbackToastText = "请在应用信息 → 耗电/应用启动管理中改为手动三项全开",
        fallbackSnackbarText = "请手动打开「荣耀手机管家 → 应用启动管理」设为手动三项全开",
        actions = listOf(
            OemSettingsAction(
                label = "打开应用启动管理",
                hint = "关闭「自动管理」，开启允许自启动 / 关联启动 / 后台活动",
                launchToastText = "找到「B站直播录制」，关闭自动管理并三项全开",
                fallbackToastText = "请在应用信息 → 耗电/应用启动管理中改为手动三项全开",
                fallbackSnackbarText = "请手动打开「荣耀手机管家 → 应用启动管理」设为手动三项全开",
                targets = HONOR_TARGETS,
            ),
        ),
    )

    private fun buildXiaomiProfile(displayName: String) = OemKeepAliveProfile(
        brand = OemBrand.XIAOMI,
        brandDisplayName = displayName,
        needsOemManual = true,
        settingsRowLabel = "${displayName}锁屏保活检查",
        readyCardTitle = "${displayName}保活已就绪",
        readyStartupLabel = "自启动与省电策略",
        readyStartupDesc = "允许自启动 · 省电策略设为「无限制」",
        readyOpenButtonText = "打开系统放行项",
        warnSummary = "${displayName}系统默认会在熄屏约 10 分钟后限制后台联网，需开启自启动并将省电设为无限制。",
        stepTitle = "开启自启动并设省电为无限制",
        stepSubtitle = "点击「去设置」可分别进入「自启动」与「省电策略无限制」（建议多任务加锁）",
        confirmCheckboxText = "我已开启自启动并将省电策略设为「无限制」（系统无法自动检测）",
        confirmSnackbarText = "已确认${displayName}自启动与省电无限制设置",
        launchToastText = "找到「B站直播录制」开启自启动，并在省电策略选择「无限制」",
        fallbackToastText = "请在应用信息 → 省电策略选「无限制」并开启自启动",
        fallbackSnackbarText = "请手动打开「手机管家 → 自启动」及省电策略「无限制」",
        actions = listOf(
            OemSettingsAction(
                label = "开启「自启动」",
                hint = "在安全中心 → 授权管理 / 自启动管理中放行本应用",
                launchToastText = "找到「B站直播录制」并开启「自启动」",
                fallbackToastText = "请在安全中心 → 应用管理 → 权限中开启自启动",
                fallbackSnackbarText = "请手动打开「手机管家 / 安全中心 → 自启动管理」放行本应用",
                targets = XIAOMI_AUTOSTART_TARGETS,
            ),
            OemSettingsAction(
                label = "省电策略设为「无限制」",
                hint = "在电量和性能 → 省电策略中设为无限制，防止熄屏断网",
                launchToastText = "请将「B站直播录制」的省电策略设为「无限制」",
                fallbackToastText = "请在应用信息 → 省电策略中选「无限制」",
                fallbackSnackbarText = "请手动打开「应用信息 → 省电策略」设为「无限制」",
                targets = XIAOMI_POWER_TARGETS,
            ),
        ),
    )

    private fun buildOppoFamilyProfile(displayName: String) = OemKeepAliveProfile(
        brand = OemBrand.OPPO_FAMILY,
        brandDisplayName = displayName,
        needsOemManual = true,
        settingsRowLabel = "${displayName}锁屏保活检查",
        readyCardTitle = "${displayName}保活已就绪",
        readyStartupLabel = "后台运行与自启动",
        readyStartupDesc = "允许完全后台行为 / 允许自启动",
        readyOpenButtonText = "打开系统放行项",
        warnSummary = "${displayName} / ColorOS 的墓碑机制会在熄屏冻结后台连接，需允许后台行为与自启动。",
        stepTitle = "允许完全后台行为与自启动",
        stepSubtitle = "点击「去设置」可分别打开耗电管理「允许完全后台行为」与「自启动」",
        confirmCheckboxText = "我已在「电池 / 权限管理」中允许后台行为与自启动（系统无法自动检测）",
        confirmSnackbarText = "已确认${displayName}完全后台行为与自启动设置",
        launchToastText = "找到「B站直播录制」开启「允许完全后台行为」与「允许自启动」",
        fallbackToastText = "请在应用信息 → 耗电管理允许完全后台行为，并开启自启动",
        fallbackSnackbarText = "请手动在「设置 → 电池 / 应用管理」允许完全后台行为与自启动",
        actions = listOf(
            OemSettingsAction(
                label = "允许「完全后台行为」",
                hint = "在电池 / 耗电管理中选择「允许完全后台行为」或「不优化」",
                launchToastText = "找到「B站直播录制」，选择「允许完全后台行为」",
                fallbackToastText = "请在应用信息 → 耗电管理中允许完全后台行为",
                fallbackSnackbarText = "请手动打开「设置 → 电池 → 应用耗电管理」允许完全后台行为",
                targets = OPPO_BATTERY_TARGETS,
            ),
            OemSettingsAction(
                label = "开启「允许自启动」",
                hint = "在手机管家 / 权限隐私中允许本应用后台自启动",
                launchToastText = "找到「B站直播录制」并开启「允许自启动」",
                fallbackToastText = "请在应用信息 → 权限管理中开启「允许自启动」",
                fallbackSnackbarText = "请手动打开「手机管家 → 权限隐私 → 自启动」放行本应用",
                targets = OPPO_AUTOSTART_TARGETS,
            ),
        ),
    )

    private fun buildVivoProfile(displayName: String) = OemKeepAliveProfile(
        brand = OemBrand.VIVO,
        brandDisplayName = displayName,
        needsOemManual = true,
        settingsRowLabel = "${displayName}锁屏保活检查",
        readyCardTitle = "${displayName}保活已就绪",
        readyStartupLabel = "后台高耗电与自启动",
        readyStartupDesc = "允许自启动 · 允许后台高耗电",
        readyOpenButtonText = "打开系统放行项",
        warnSummary = "${displayName} / OriginOS 需允许自启动与后台高耗电，并在多任务卡片下拉加锁。",
        stepTitle = "开启自启动与后台高耗电",
        stepSubtitle = "点击「去设置」可分别打开「自启动」与「允许后台高耗电」（建议加锁）",
        confirmCheckboxText = "我已在「i 管家」中完成自启动与后台高耗电设置（系统无法自动检测）",
        confirmSnackbarText = "已确认${displayName}自启动与后台高耗电设置",
        launchToastText = "找到「B站直播录制」开启允许自启动，并允许后台高耗电",
        fallbackToastText = "请在应用信息 → 耗电管理中允许「后台高耗电」并开启自启动",
        fallbackSnackbarText = "请手动打开「i 管家 → 应用管理」开启自启动与后台高耗电",
        actions = listOf(
            OemSettingsAction(
                label = "开启「允许自启动」",
                hint = "在 i 管家 → 权限管理中允许本应用自启动",
                launchToastText = "找到「B站直播录制」并开启「自启动」",
                fallbackToastText = "请在应用信息 → 权限管理中允许自启动",
                fallbackSnackbarText = "请手动打开「i 管家 → 应用管理 → 权限管理」开启自启动",
                targets = VIVO_AUTOSTART_TARGETS,
            ),
            OemSettingsAction(
                label = "允许「后台高耗电」",
                hint = "在电池 / 后台高耗电管理中放行本应用，避免熄屏被限制",
                launchToastText = "找到「B站直播录制」并开启「允许后台高耗电」",
                fallbackToastText = "请在应用信息 → 耗电中开启「允许后台高耗电」",
                fallbackSnackbarText = "请手动打开「设置 → 电池 → 后台高耗电」放行本应用",
                targets = VIVO_BATTERY_TARGETS,
            ),
        ),
    )

    private fun buildSamsungProfile() = OemKeepAliveProfile(
        brand = OemBrand.SAMSUNG,
        brandDisplayName = "三星",
        needsOemManual = true,
        settingsRowLabel = "三星锁屏保活检查",
        readyCardTitle = "三星保活已就绪",
        readyStartupLabel = "从不自动休眠名单",
        readyStartupDesc = "电池设为「不受限制」并关闭后台自动休眠",
        readyOpenButtonText = "打开电池管理",
        warnSummary = "三星 One UI 会在后台自动休眠长期运行的录制任务，需加入「从不自动休眠的应用」。",
        stepTitle = "加入「从不自动休眠的应用」",
        stepSubtitle = "在设备维护 → 电池 → 后台使用限制中，将本应用加入从不休眠",
        confirmCheckboxText = "我已在「电池 / 后台使用限制」中关闭自动休眠（系统无法自动检测）",
        confirmSnackbarText = "已确认三星电池不休眠设置",
        launchToastText = "在电池 → 后台使用限制中将「B站直播录制」加入「从不自动休眠的应用」",
        fallbackToastText = "请在应用信息 → 电池设为「不受限制」，并加入从不自动休眠列表",
        fallbackSnackbarText = "请手动打开「设置 → 设备维护 → 电池 → 后台使用限制」添加白名单",
        actions = listOf(
            OemSettingsAction(
                label = "打开电池与后台限制",
                hint = "在电池 → 后台使用限制中将本应用加入「从不自动休眠的应用」",
                launchToastText = "在电池 → 后台使用限制中将「B站直播录制」加入「从不自动休眠的应用」",
                fallbackToastText = "请在应用信息 → 电池设为「不受限制」，并加入从不自动休眠列表",
                fallbackSnackbarText = "请手动打开「设置 → 设备维护 → 电池 → 后台使用限制」添加白名单",
                targets = SAMSUNG_TARGETS,
            ),
        ),
    )

    private fun buildMeizuProfile() = OemKeepAliveProfile(
        brand = OemBrand.MEIZU,
        brandDisplayName = "魅族",
        needsOemManual = true,
        settingsRowLabel = "魅族锁屏保活检查",
        readyCardTitle = "魅族保活已就绪",
        readyStartupLabel = "后台保护与自启动",
        readyStartupDesc = "保持后台运行 · 允许自启动",
        readyOpenButtonText = "打开手机管家",
        warnSummary = "魅族 Flyme 默认会在熄屏后清理智能后台管理的应用，需设为保持后台运行。",
        stepTitle = "开启「保持后台运行」",
        stepSubtitle = "在手机管家 → 权限管理中设为保持后台运行并允许自启动",
        confirmCheckboxText = "我已在「手机管家」中设为保持后台运行（系统无法自动检测）",
        confirmSnackbarText = "已确认魅族后台保活设置",
        launchToastText = "找到「B站直播录制」，设为「保持后台运行」并允许自启动",
        fallbackToastText = "请在应用信息 → 权限/省电中设为允许后台运行",
        fallbackSnackbarText = "请手动打开「手机管家 → 权限管理」设为保持后台运行",
        actions = listOf(
            OemSettingsAction(
                label = "打开手机管家后台保护",
                hint = "在手机管家 → 权限管理中设为「保持后台运行」并允许自启动",
                launchToastText = "找到「B站直播录制」，设为「保持后台运行」并允许自启动",
                fallbackToastText = "请在应用信息 → 权限/省电中设为允许后台运行",
                fallbackSnackbarText = "请手动打开「手机管家 → 权限管理」设为保持后台运行",
                targets = MEIZU_TARGETS,
            ),
        ),
    )

    private fun buildGenericProfile() = OemKeepAliveProfile(
        brand = OemBrand.GENERIC,
        brandDisplayName = "后台",
        needsOemManual = false,
        settingsRowLabel = "后台锁屏保活检查",
        readyCardTitle = "后台保活已就绪",
        readyStartupLabel = "后台运行策略",
        readyStartupDesc = "系统应用权限与后台限制已检查",
        readyOpenButtonText = "打开应用设置",
        warnSummary = "建议关闭电池优化并保持常驻通知，确保熄屏后网络与心跳稳定。",
        stepTitle = "后台自启动与限制检查",
        stepSubtitle = "允许应用后台运行与网络保活",
        confirmCheckboxText = "我已完成后台保活设置",
        confirmSnackbarText = "已确认后台保活设置",
        launchToastText = "请在应用信息中允许后台运行与不受电池限制",
        fallbackToastText = "请在应用信息 → 耗电管理中设为不受限制",
        fallbackSnackbarText = "请手动在系统设置 → 应用 → 耗电管理中设为不受限制",
        actions = emptyList(),
    )
}
