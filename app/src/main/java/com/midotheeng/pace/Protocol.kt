/*
 * Pace — CMF Watch Pro 2 companion.
 * The watch protocol here is ported from Gadgetbridge (CMF Watch Pro support by José Rebelo),
 * licensed under the GNU AGPL v3 or later. This app is distributed under the same license.
 */
package com.midotheeng.pace

import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object Uuids {
    val SERVICE_CMD: UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
    val CMD_READ: UUID = UUID.fromString("0000fff1-0000-1000-8000-00805f9b34fb")
    val CMD_WRITE: UUID = UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb")
    val SERVICE_DATA: UUID = UUID.fromString("02f00000-0000-0000-0000-00000000ffe0")
    val DATA_WRITE: UUID = UUID.fromString("02f00000-0000-0000-0000-00000000ffe1")
    val DATA_READ: UUID = UUID.fromString("02f00000-0000-0000-0000-00000000ffe2")
    val SERVICE_SHELL: UUID = UUID.fromString("77d4e67c-2fe2-2334-0d35-9ccd078f529c")
    val SHELL_WRITE: UUID = UUID.fromString("77d4ff01-2fe2-2334-0d35-9ccd078f529c")
    val SHELL_READ: UUID = UUID.fromString("77d4ff02-2fe2-2334-0d35-9ccd078f529c")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
}

enum class Cmd(val c1: Int, val c2: Int) {
    ACTIVITY_DATA(0x0056, 0x0001),
    ACTIVITY_FETCH_1(0xffff, 0x8005),
    ACTIVITY_FETCH_2(0xffff, 0x9057),
    ACTIVITY_FETCH_ACK_1(0xffff, 0x0005),
    ACTIVITY_FETCH_ACK_2(0xffff, 0xa057),
    APP_NOTIFICATION(0x0065, 0x0001),
    AUTH_NONCE_REPLY(0xffff, 0x004c),
    AUTH_NONCE_REQUEST(0xffff, 0x804b),
    AUTH_PAIR_REPLY(0xffff, 0x0048),
    AUTH_PAIR_REQUEST(0xffff, 0x8047),
    AUTH_PHONE_NAME(0xffff, 0x8049),
    AUTH_WATCH_MAC(0xffff, 0x0049),
    AUTH_FAILED(0xffff, 0xa061),
    AUTHENTICATED_CONFIRM_REPLY(0xffff, 0x0004),
    AUTHENTICATED_CONFIRM_REQUEST(0xffff, 0x804d),
    BATTERY(0x005c, 0x0001),
    FIND_PHONE(0x005b, 0x0001),
    FIND_WATCH(0x005d, 0x0001),
    FIRMWARE_VERSION_GET(0xffff, 0x8006),
    FIRMWARE_VERSION_RET(0xffff, 0x0006),
    GPS_COORDS(0xffff, 0x906a),
    HEART_MONITORING_ENABLED_SET(0x009b, 0x0001),
    HEART_RATE_RESTING(0x00da, 0x0001),
    HEART_RATE_MANUAL_AUTO(0x0053, 0x0001),
    HEART_RATE_WORKOUT(0x00e0, 0x0001),
    MUSIC_BUTTON(0xffff, 0xa05d),
    MUSIC_INFO_ACK(0xffff, 0xa05c),
    MUSIC_INFO_SET(0xffff, 0x905c),
    SLEEP_DATA(0x0058, 0x0001),
    SPO2(0x0055, 0x0001),
    STRESS(0x009d, 0x0001),
    TIME(0xffff, 0x8004),
    TIME_FORMAT(0x005f, 0x0001), // 0 = 24-hour, 1 = 12-hour (from Gadgetbridge)
    WORKOUT_GPS(0xffff, 0xa05a),
    WORKOUT_SUMMARY(0x0057, 0x0001),
    // watch face upload (data channel)
    FACE_INIT_1_REQUEST(0xffff, 0x8052),
    FACE_INIT_1_REPLY(0xffff, 0x0052),
    FACE_INIT_2_REQUEST(0xffff, 0x9063),
    FACE_INIT_2_REPLY(0xffff, 0xa063),
    FACE_INIT_3_REQUEST(0xffff, 0x9075), // Watch Pro 2 / 3 Pro: [3] + LE old id, new id, size
    FACE_INIT_3_REPLY(0xffff, 0xa075),
    FACE_CHUNK_REQUEST(0xffff, 0xa064),
    FACE_LIST(0xffff, 0xa055), // installed faces, sent by the watch after login
    FACE_FINISH_ACK_1(0xffff, 0xa065),
    FACE_FINISH_ACK_2(0xffff, 0x9065),
    // sent unencrypted
    DATA_CHUNK_WRITE_AGPS(0xffff, 0x905f),
    DATA_CHUNK_WRITE_WATCHFACE(0xffff, 0x9064);

    companion object {
        fun from(c1: Int, c2: Int): Cmd? = entries.firstOrNull { it.c1 == c1 && it.c2 == c2 }
    }
}

const val A5: Byte = 0xa5.toByte()

/** Frames, chunks, encrypts and reassembles CMF packets. One instance per characteristic direction. */
class CmfCodec {
    var sessionKey: ByteArray? = null
    var mtu: Int = 247

    private val buffers = HashMap<Cmd, Pair<Int, ByteArrayOutputStream>>()

    private fun shouldEncrypt(cmd: Cmd?) = when (cmd) {
        Cmd.AUTH_PAIR_REQUEST, Cmd.AUTH_PAIR_REPLY, Cmd.AUTH_FAILED,
        Cmd.DATA_CHUNK_WRITE_AGPS, Cmd.DATA_CHUNK_WRITE_WATCHFACE -> false
        else -> true
    }

    /** Returns the BLE packets to write, in order. */
    fun encode(cmd: Cmd, payload: ByteArray): List<ByteArray> {
        val chunks: List<ByteArray> = if (shouldEncrypt(cmd)) encChunks(payload) else plainChunks(payload)
        return chunks.mapIndexed { i, chunk ->
            ByteBuffer.allocate(chunk.size + 11).order(ByteOrder.BIG_ENDIAN).apply {
                put(0xf5.toByte())
                putShort(chunk.size.toShort())
                putShort(cmd.c1.toShort())
                putShort(chunks.size.toShort())
                putShort((i + 1).toShort())
                putShort(cmd.c2.toShort())
                put(chunk)
            }.array()
        }
    }

    private fun plainChunks(payload: ByteArray): List<ByteArray> {
        val size = mtu - 20
        val n = maxOf(1, (payload.size + size - 1) / size)
        return (0 until n).map { i ->
            val c = payload.copyOfRange(i * size, minOf((i + 1) * size, payload.size))
            c + le32(crc(c))
        }
    }

    private fun encChunks(payload: ByteArray): List<ByteArray> {
        if (payload.isEmpty()) return listOf(ByteArray(0))
        val maxEnc = ((mtu - 11) / 16) * 16
        val maxPlain = maxEnc - 4 - 1
        val n = (payload.size + maxPlain - 1) / maxPlain
        return (0 until n).map { i ->
            val c = payload.copyOfRange(i * maxPlain, minOf((i + 1) * maxPlain, payload.size))
            aes(Cipher.ENCRYPT_MODE, c + le32(crc(c)))
        }
    }

    /** Feed one notification value. Returns a full (cmd, payload) when complete, else null. */
    fun decode(value: ByteArray): Pair<Cmd, ByteArray>? {
        if (value.size < 11) return null
        val buf = ByteBuffer.wrap(value).order(ByteOrder.BIG_ENDIAN)
        if (buf.get() != 0xf5.toByte()) return null
        val len = buf.short.toInt() and 0xffff
        val c1 = buf.short.toInt() and 0xffff
        val count = buf.short.toInt()
        val index = buf.short.toInt()
        val c2 = buf.short.toInt() and 0xffff
        val cmd = Cmd.from(c1, c2)

        val payload: ByteArray = if (len > 0) {
            if (shouldEncrypt(cmd)) {
                try {
                    val enc = ByteArray(minOf(len, buf.remaining())); buf.get(enc)
                    val dec = aes(Cipher.DECRYPT_MODE, enc)
                    val body = dec.copyOfRange(0, dec.size - 4)
                    if (crc(body) != readLe32(dec, dec.size - 4)) {
                        Log.w(TAG, "CRC mismatch for $cmd"); cmd?.let { buffers.remove(it) }; return null
                    }
                    body
                } catch (e: Exception) {
                    Log.w(TAG, "decrypt failed for $cmd (${"%04x/%04x".format(c1, c2)})")
                    cmd?.let { buffers.remove(it) }
                    return if (cmd == Cmd.AUTH_FAILED) Cmd.AUTH_FAILED to ByteArray(0) else null
                }
            } else {
                ByteArray(buf.remaining()).also { buf.get(it) }
            }
        } else ByteArray(0)

        if (cmd == null) {
            Log.d(TAG, "unknown cmd %04x/%04x".format(c1, c2)); return null
        }
        if (count <= 1) return cmd to payload

        var entry = buffers[cmd] ?: (1 to ByteArrayOutputStream())
        if (index != entry.first) {
            if (index != 1) return null
            entry = 1 to ByteArrayOutputStream()
        }
        entry.second.write(payload)
        if (index != count) {
            buffers[cmd] = (index + 1) to entry.second
            return null
        }
        buffers.remove(cmd)
        return cmd to entry.second.toByteArray()
    }

    private fun aes(mode: Int, data: ByteArray): ByteArray {
        val key = sessionKey ?: throw IllegalStateException("no key")
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(IV))
        return c.doFinal(data)
    }

    companion object {
        const val TAG = "PaceCodec"
        private val IV = byteArrayOf(0x50, 0x51, 0x52, 0x53, 0x54, 0x55, 0x56, 0x57, 0x60, 0x61, 0x62, 0x63, 0x64, 0x65, 0x66, 0x5a)
        fun crc(b: ByteArray): Int = CRC32().apply { update(b) }.value.toInt()
        fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
        fun readLe32(b: ByteArray, o: Int) =
            (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or
                ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)
        fun sha256(vararg parts: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").apply { parts.forEach { update(it) } }.digest()
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        fun unhex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}

/** Truncate a string to at most [max] UTF-8 bytes without splitting a character. */
fun String.utf8Max(max: Int): ByteArray {
    val out = ByteArrayOutputStream()
    var i = 0
    while (i < length) {
        val cp = codePointAt(i)
        val b = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
        if (out.size() + b.size > max) break
        out.write(b)
        i += Character.charCount(cp)
    }
    return out.toByteArray()
}
