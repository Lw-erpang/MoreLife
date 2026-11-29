package app.morelife.dash

import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 仪表 PXC 控制通道的 16 字节帧头：
 *   [0..3]   cmdType  (uint32 LE)
 *   [4..7]   totalLen (= 16 + payload)
 *   [8..11]  magic    (= cmdType XOR totalLen)
 *   [12..15] 保留
 *
 * 媒体通道（10921）用另一套 8 字节头，见 [MediaHeader]。
 */
data class PxcFrame(val cmd: Int, val payload: ByteArray) {

    fun write(out: OutputStream) {
        val total = 16 + payload.size
        val header = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(0, cmd)
        header.putInt(4, total)
        header.putInt(8, cmd xor total)
        header.putInt(12, 0)
        synchronized(out) {
            out.write(header.array())
            if (payload.isNotEmpty()) out.write(payload)
            out.flush()
        }
    }

    companion object {
        // 通道选择：新连接的第一帧决定这条 socket 属于哪个通道，回 cmd+1 表示接受
        const val CMD_CHANNEL_CAR_CTRL = 0x10000
        const val CMD_CHANNEL_CAR_DATA = 0x20000

        // 发现与保活
        const val CMD_PROBE = 0x70000010
        const val CMD_PROBE_ACK = 0x70000011
        const val CMD_HEARTBEAT = 0x70000000
        const val CMD_HEARTBEAT_ACK = 0x70000001

        // 应用层
        const val CMD_CLIENT_INFO = 0x10010
        const val CMD_CLIENT_INFO_ACK = 0x10011
        const val CMD_CHECK_SN = 0x103e0
        const val CMD_CHECK_SN_ACK = 0x103e1
        const val CMD_CHECK_SN_RESULT = 0x201c0
        const val CMD_QUERY_SPEED = 0x10690
        const val CMD_QUERY_SPEED_ACK = 0x10691

        // 时间同步
        const val CMD_TIME_SYNC = 0x10600
        const val CMD_TIME_SYNC_ACK = 0x10601
        const val CMD_QUERY_TIME = 0x10450
        const val CMD_QUERY_TIME_ACK = 0x10451

        // 车机单向通知类（回 cmd+1 空包即可，某些固件不回会导致链路停滞）
        const val CMD_LOG_REPORT = 0x10780
        const val CMD_OTA_FTP_INFO = 0x103a0
        const val CMD_MEDIA_FEATURE = 0x10020
        const val CMD_SOCK_SERVER_INFO = 0x104a0

        fun readFully(input: InputStream, buffer: ByteArray, length: Int): Boolean {
            var read = 0
            while (read < length) {
                val count = input.read(buffer, read, length - read)
                if (count <= 0) return false
                read += count
            }
            return true
        }

        fun read(input: InputStream): PxcFrame? {
            val header = ByteArray(16)
            if (!readFully(input, header, 16)) return null
            val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val cmd = buffer.getInt(0)
            val total = buffer.getInt(4)
            val magic = buffer.getInt(8)
            if (cmd xor total != magic) {
                throw IllegalStateException("帧头校验失败 cmd=$cmd len=$total magic=$magic")
            }
            val size = (total - 16).coerceAtLeast(0)
            if (size > 4 * 1024 * 1024) throw IllegalStateException("帧体过大 $size")
            val payload = ByteArray(size)
            if (size > 0 && !readFully(input, payload, size)) {
                throw IllegalStateException("帧体不完整 $size")
            }
            return PxcFrame(cmd, payload)
        }
    }
}

/** 媒体通道帧头：8 字节 [cmd:u16][len:u16][token:u32]，全部小端。 */
object MediaHeader {
    const val SIZE = 8

    fun read(input: InputStream, buffer: ByteArray): Pair<Int, ByteArray>? {
        if (!PxcFrame.readFully(input, buffer, SIZE)) return null
        val cmd = le16(buffer, 0)
        val length = le16(buffer, 2)
        val body = ByteArray(length)
        if (length > 0 && !PxcFrame.readFully(input, body, length)) return null
        return cmd to body
    }

    fun write(out: OutputStream, cmd: Int, body: ByteArray?) {
        val length = body?.size ?: 0
        val header = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
        header.putShort(0, cmd.toShort())
        header.putShort(2, length.toShort())
        header.putInt(4, 0)
        synchronized(out) {
            out.write(header.array())
            if (body != null && body.isNotEmpty()) out.write(body)
            out.flush()
        }
    }

    fun le16(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xff) or ((data[offset + 1].toInt() and 0xff) shl 8)
}
