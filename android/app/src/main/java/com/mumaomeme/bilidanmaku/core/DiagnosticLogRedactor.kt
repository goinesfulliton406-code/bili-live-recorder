package com.mumaomeme.bilidanmaku.core

internal object DiagnosticLogRedactor {
    private val headers = Regex("""(?i)\b(cookie|set-cookie|authorization)\s*[:=].*$""")
    private val values = Regex(
        """(?i)(\b(?:sessdata|bili_jct|dedeuserid(?:__ckmd5)?|buvid[34]|(?:access|refresh|auth)[_-]?token|token|auth_key|w_rid|wsSecret|password|cookie|authorization)["']?\s*[:=]\s*)(?:"[^"]*"|'[^']*'|[^\s;&,}]+)"""
    )

    fun redact(line: String): String {
        val sanitizedHeaders = headers.replace(line) { "${it.groupValues[1]}: [已隐藏]" }
        return values.replace(sanitizedHeaders) { "${it.groupValues[1]}[已隐藏]" }
    }
}
