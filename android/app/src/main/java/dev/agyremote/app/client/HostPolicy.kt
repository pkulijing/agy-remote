package dev.agyremote.app.client

/**
 * App 只连这几类地址：tailnet（100.64.0.0/10）、*.ts.net、回环（adb reverse 开发用）。
 *
 * 桥接是明文 ws://，Android 的网络安全配置无法按 CIDR 放行，只能整体允许明文，
 * 所以由这里在代码里把目标限制在 Tailscale 的加密链路内，防止误连公网地址。
 */
object HostPolicy {
    fun isAllowed(raw: String): Boolean {
        val host = raw.trim().removePrefix("[").removeSuffix("]").lowercase()
        if (host.isEmpty()) return false
        if (host == "localhost" || host == "::1") return true
        parseIpv4(host)?.let { (a, b, _, _) -> return a == 127 || (a == 100 && b in 64..127) }
        if (host.endsWith(".ts.net")) {
            val label = host.removeSuffix(".ts.net")
            // 按 DNS 标签规则校验：每段 1..63 个字符，只含 ASCII 字母数字与连字符，且不以连字符开头或结尾。
            // 宽松放行会让 OkHttp 在建连时抛异常。
            return label.split('.').all { l ->
                l.length in 1..63 && l.all { it in 'a'..'z' || it in '0'..'9' || it == '-' } &&
                    !l.startsWith("-") && !l.endsWith("-")
            }
        }
        return false
    }

    private fun parseIpv4(host: String): List<Int>? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val nums = parts.map { p ->
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return null
            // 前导零：有的解析器把 064 当八进制（52），100.064.0.1 会实际连到 100.52.0.1，直接拒绝
            if (p.length > 1 && p[0] == '0') return null
            p.toInt().also { if (it > 255) return null }
        }
        return nums
    }
}
