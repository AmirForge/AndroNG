package com.v2ray.ang.ui.logcat

// Native and system messages can include addresses even when the app did not log them itself.
private val Url = Regex("""(?i)\b[a-z][a-z0-9+.-]*://[^\s"'<>]+""")
private val Ipv4 = Regex("""(?<![\w.])(?:[0-9]{1,3}\.){3}[0-9]{1,3}(?::[0-9]{1,5})?(?![\w.])""")
private val Ipv6 = Regex(
    """(?i)\[[0-9a-f:.]+(?:%[\w.-]+)?](?::[0-9]{1,5})?|(?<![\w:])(?:[0-9a-f]{0,4}:){0,7}[0-9a-f]{0,4}::(?:[0-9a-f]{1,4}:){0,6}(?:[0-9a-f]{1,4}|(?:[0-9]{1,3}\.){3}[0-9]{1,3})?(?:%[\w.-]+)?(?![\w:])|(?<![\w:])(?:[0-9a-f]{1,4}:){7}[0-9a-f]{1,4}(?:%[\w.-]+)?(?![\w:])""",
)
private val Host = Regex("""(?i)(?<![\w.-])(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\.)+(?:[a-z]{2,63}|xn--[a-z0-9-]+)(?::[0-9]{1,5})?(?![\w-])""")
private const val HiddenAddress = "[redacted]"
private val LogcatPrefix = Regex("""^\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d+ [VDIWEAF]/[^\r\n(]+\(\s*\d+\):\s*""")
private val InstagramHost = Regex("""(?i)(?<![\w.-])(?:[a-z0-9-]+\.)*(instagram\.com|cdninstagram\.com|fbcdn\.net)(?![\w.-])""")

internal fun redactLogAddresses(line: String, annotateInstagram: Boolean = false): String {
    val prefix = LogcatPrefix.find(line)?.value.orEmpty()
    val message = line.substring(prefix.length)
    val target = if (annotateInstagram && "/GoLog" in prefix) {
        when (InstagramHost.find(message)?.groupValues?.get(1)?.lowercase()) {
            "instagram.com" -> "instagram"
            "cdninstagram.com" -> "instagram_cdn"
            "fbcdn.net" -> "meta_cdn"
            else -> null
        }
    } else null
    val withoutUrls = Url.replace(message, HiddenAddress)
    val withoutIps = Ipv4.replace(Ipv6.replace(withoutUrls, HiddenAddress), HiddenAddress)
    return prefix + (target?.let { "[destination=$it] " } ?: "") + Host.replace(withoutIps, HiddenAddress)
}
