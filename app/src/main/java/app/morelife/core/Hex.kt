package app.morelife.core

/**
 * 十六进制小工具。
 *
 * 只为一件事存在：把仪表发来的未知指令载荷打出来。没有这段 hex，
 * 日志里就只有一个数字，既猜不出是 HUD、车况还是按键，也没法拿去做协议比对。
 */
object Hex {
    private const val DIGITS = "0123456789abcdef"

    fun dump(data: ByteArray, limit: Int = 24): String {
        if (data.isEmpty()) return "（空载荷）"
        val take = minOf(data.size, limit)
        val builder = StringBuilder(take * 3)
        for (index in 0 until take) {
            if (index > 0) builder.append(' ')
            val value = data[index].toInt() and 0xff
            builder.append(DIGITS[value ushr 4]).append(DIGITS[value and 0x0f])
        }
        if (data.size > take) builder.append(" …共 ").append(data.size).append('B')
        return builder.toString()
    }
}
