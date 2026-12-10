package com.oversample.x8remote.link

/* What goes over the air to and from an X8: packets, frames and the Remote code's check.
   Ported from the phone page's x8_bt.js and x8_remote.js (batchi-chime); the protocol is in
   docs/BLUETOOTH.md of the firmware repository. Plain Kotlin, tested on the PC. */

object Cobs {
    /** Consistent Overhead Byte Stuffing: the result has no zero byte. */
    fun encode(bytes: ByteArray): ByteArray {
        val out = ArrayList<Byte>(bytes.size + 2)
        out.add(0)
        var codeAt = 0
        var code = 1
        // True straight after a full run of 254: the block that would follow is left out
        // when the data ends there.
        var afterFullRun = false
        for (byte in bytes) {
            if (afterFullRun) {
                codeAt = out.size
                out.add(0)
                afterFullRun = false
            }
            if (byte.toInt() == 0) {
                out[codeAt] = code.toByte()
                codeAt = out.size
                out.add(0)
                code = 1
            } else {
                out.add(byte)
                code += 1
                if (code == 0xff) {
                    out[codeAt] = code.toByte()
                    code = 1
                    afterFullRun = true
                }
            }
        }
        if (!afterFullRun) out[codeAt] = code.toByte()
        return out.toByteArray()
    }

    /** The bytes, or null when `encoded` is not valid. */
    fun decode(encoded: ByteArray): ByteArray? {
        val out = ArrayList<Byte>(encoded.size)
        var i = 0
        while (i < encoded.size) {
            val code = encoded[i].toInt() and 0xff
            if (code == 0 || i + code > encoded.size) return null
            for (j in 1 until code) {
                if (encoded[i + j].toInt() == 0) return null
                out.add(encoded[i + j])
            }
            i += code
            if (code != 0xff && i < encoded.size) out.add(0)
        }
        return out.toByteArray()
    }

    /** One packet as it is written: 0, the encoded bytes, 0. */
    fun frame(packet: ByteArray): ByteArray {
        val encoded = encode(packet)
        val out = ByteArray(encoded.size + 2)
        encoded.copyInto(out, 1)
        return out
    }
}

/** Collects bytes as notifications bring them and gives back each whole packet. A
    notification can end anywhere in a frame. */
class FrameReader {
    private var pending = ArrayList<Byte>()

    fun push(chunk: ByteArray): List<ByteArray> {
        val packets = ArrayList<ByteArray>()
        for (byte in chunk) {
            if (byte.toInt() != 0) {
                // The X8 never sends a frame near this long: a run without a zero is noise.
                if (pending.size < MAX_FRAME) pending.add(byte)
            } else if (pending.isNotEmpty()) {
                Cobs.decode(pending.toByteArray())?.let { packets.add(it) }
                pending = ArrayList()
            }
        }
        return packets
    }

    fun reset() {
        pending = ArrayList()
    }

    private companion object {
        const val MAX_FRAME = 8192
    }
}

object SipHash {
    private fun word(bytes: ByteArray, at: Int): Long {
        var value = 0L
        for (i in 7 downTo 0) value = (value shl 8) or (bytes[at + i].toLong() and 0xff)
        return value
    }

    /** SipHash-2-4 of `message` with a 16-byte key. */
    fun hash24(key: ByteArray, message: ByteArray): Long {
        val k0 = word(key, 0)
        val k1 = word(key, 8)
        var v0 = k0 xor 0x736f6d6570736575L
        var v1 = k1 xor 0x646f72616e646f6dL
        var v2 = k0 xor 0x6c7967656e657261L
        var v3 = k1 xor 0x7465646279746573L

        fun round() {
            v0 += v1; v1 = v1.rotateLeft(13); v1 = v1 xor v0; v0 = v0.rotateLeft(32)
            v2 += v3; v3 = v3.rotateLeft(16); v3 = v3 xor v2
            v0 += v3; v3 = v3.rotateLeft(21); v3 = v3 xor v0
            v2 += v1; v1 = v1.rotateLeft(17); v1 = v1 xor v2; v2 = v2.rotateLeft(32)
        }

        val whole = message.size / 8 * 8
        var at = 0
        while (at < whole) {
            val m = word(message, at)
            v3 = v3 xor m
            round(); round()
            v0 = v0 xor m
            at += 8
        }
        var last = (message.size.toLong() and 0xff) shl 56
        for (i in whole until message.size) last = last or ((message[i].toLong() and 0xff) shl (8 * (i - whole)))
        v3 = v3 xor last
        round(); round()
        v0 = v0 xor last
        v2 = v2 xor 0xff
        round(); round(); round(); round()
        return v0 xor v1 xor v2 xor v3
    }
}

object Packets {
    const val LENGTH = 14
    const val CLASS_STATUS = 0x20
    const val CLASS_SETTING = 0x30
    const val CLASS_PAYLOAD = 0xf0
    const val KIND_SET = 0x41
    const val KIND_GET = 0x42
    const val KIND_FROM_X8 = 0x20
    const val BAT_STATUS = 0x4240
    const val BAT_COMMAND = 0x4241
    /** Power off (bat firmware B317). The X8's answer has 1 at offset 6 when it took it. */
    const val BAT_POWER_OFF = 0x4250
    const val BAT_LOCATION = 0x4242
    const val BAT_UNLOCK = 0x4243
    const val BAT_STREAM = 0x4244

    /** The X8's answers to an unlock, at offset 6. */
    const val UNLOCK_WRONG_CODE = 0
    const val UNLOCK_UNLOCKED = 1
    const val UNLOCK_TIME_NOT_LATER = 2
    const val UNLOCK_NO_CODE_NEEDED = 3

    fun u8(bytes: ByteArray, at: Int) = bytes[at].toInt() and 0xff
    fun u16(bytes: ByteArray, at: Int) = (u8(bytes, at) shl 8) or u8(bytes, at + 1)

    private fun packet(classByte: Int, kind: Int, vararg rest: Int): ByteArray {
        val bytes = ByteArray(LENGTH)
        bytes[0] = 0x44
        bytes[1] = 0x52
        bytes[2] = classByte.toByte()
        bytes[3] = kind.toByte()
        rest.forEachIndexed { i, value -> bytes[4 + i] = value.toByte() }
        return bytes
    }

    private fun isPacket(bytes: ByteArray) = bytes.size >= LENGTH && u8(bytes, 0) == 0x44 && u8(bytes, 1) == 0x52

    /** Asks for the bat firmware's status. A locked X8 answers it when it is the first
        packet of a write. */
    fun batStatus() = packet(CLASS_SETTING, KIND_GET, 0x42, 0x40)

    /** Turns the detections and the waterfall on or off: bit 0 detections, bit 1 waterfall. */
    fun batStream(bits: Int) = packet(CLASS_SETTING, KIND_SET, 0x42, 0x44, bits and 3)

    /** One press of a recorder button. TASCAM's app sends the same numbers. HOME also stops. */
    const val BUTTON_HOME = 0x08
    const val BUTTON_REC = 0x0b
    /** Asks what the recorder is doing. The page's start-up requests begin with the same packet. */
    fun transportStatus() = packet(CLASS_STATUS, KIND_GET, 0x00)

    fun pressButton(number: Int) = packet(0x10, KIND_SET, 0, number)

    /** The bat firmware's commands and their results (docs/BLUETOOTH.md, "Results"). */
    const val COMMAND_START = 1
    const val COMMAND_STOP = 2
    const val RESULT_GUIDE_ON = 5
    const val RESULT_SETTINGS_OPEN = 6
    const val RESULT_NO_RESPONSE = 7
    const val RESULT_UNKNOWN_COMMAND = 8

    /** A bat command with the phone's time. For a start, `argument` 0 uses the X8's Mute
        while recording switch, 1 mutes the headphones for the take and 2 plays them. */
    fun batCommand(command: Int, argument: Int, unixTime: Long, utcOffsetMinutes: Int) = packet(
        CLASS_SETTING, KIND_SET, 0x42, 0x41,
        (unixTime shr 24).toInt(), (unixTime shr 16).toInt(), (unixTime shr 8).toInt(), unixTime.toInt(),
        utcOffsetMinutes shr 8, utcOffsetMinutes, command, argument
    )

    /** The Remote code's 6 digits, or null when `code` is not such a code. */
    fun codeDigits(code: String?): String? {
        val digits = (code ?: "").filterNot { it.isWhitespace() }
        return if (digits.length == 6 && digits.all { it in '0'..'9' }) digits else null
    }

    /** The 16-bit check of an unlock: the one a coded command of the phone remote by sound
        has, for version 2, command 0xB and argument 7. Returned as the two bytes in the
        order they are sent. */
    fun unlockCheck(digits: String, unixTime: Long, utcOffsetMinutes: Int): ByteArray {
        val message = ByteArray(12)
        "BATX".forEachIndexed { i, c -> message[i] = c.code.toByte() }
        message[4] = 2
        message[5] = 0xb7.toByte()
        for (i in 0 until 4) message[6 + i] = (unixTime shr (8 * i)).toByte()
        message[10] = utcOffsetMinutes.toByte()
        message[11] = (utcOffsetMinutes shr 8).toByte()
        val key = ByteArray(16)
        for (i in 0 until 6) key[i] = digits[i].code.toByte()
        val hash = SipHash.hash24(key, message)
        return byteArrayOf(hash.toByte(), (hash shr 8).toByte())
    }

    /** Unlocks a connection to an X8 whose Remote code switch is on. */
    fun batUnlock(digits: String, unixTime: Long, utcOffsetMinutes: Int): ByteArray {
        val check = unlockCheck(digits, unixTime, utcOffsetMinutes)
        return packet(
            CLASS_SETTING, KIND_SET, 0x42, 0x43,
            (unixTime shr 24).toInt(), (unixTime shr 16).toInt(), (unixTime shr 8).toInt(), unixTime.toInt(),
            utcOffsetMinutes shr 8, utcOffsetMinutes, check[0].toInt(), check[1].toInt()
        )
    }

    /** Why a packet is never written to an X8, or null for a packet that may be.
        - Payload commands 0x50 to 0x57 upload data and, it is guessed, start a firmware update.
        - A payload length of 0xFFF2 makes TASCAM's firmware loop without end
          (docs/SECURITY-packet-reader.md of the firmware repository). Any length that is
          not the packet's own is refused with it. */
    fun refusal(bytes: ByteArray): String? {
        if (!isPacket(bytes)) return "Not an X8 packet."
        if (u8(bytes, 2) != CLASS_PAYLOAD) {
            return if (bytes.size == LENGTH) null else "A packet without a payload is 14 bytes."
        }
        if (u8(bytes, 4) in 0x50..0x57) return "Upload and firmware update packets are never sent."
        if (u16(bytes, 12) != bytes.size - LENGTH) return "The payload's length does not match the packet."
        return null
    }

    /** The settings-class number of a packet from the X8 or from the page, or -1. */
    fun settingNumber(bytes: ByteArray): Int =
        if (isPacket(bytes) && u8(bytes, 2) == CLASS_SETTING) u16(bytes, 4) else -1

    /** A packet the X8 sent back as refused: the kind is 0xA2, 0xA5, 0xA9 or 0xAA. */
    fun isRefusal(bytes: ByteArray) = isPacket(bytes) && u8(bytes, 3) in setOf(0xa2, 0xa5, 0xa9, 0xaa)

    /** The transport state's code from a status packet, or -1 for any other packet. */
    fun transportCode(bytes: ByteArray): Int =
        if (isPacket(bytes) && u8(bytes, 2) == CLASS_STATUS && u8(bytes, 3) == KIND_FROM_X8 && u8(bytes, 4) == 0x00) u8(bytes, 5) else -1
}

/** What the recorder is doing, from the transport status packet's byte 5. */
enum class Recorder {
    UNKNOWN, STOPPED, PLAYING, PAUSED, RECORDING, STANDBY, OTHER;

    companion object {
        fun of(code: Int): Recorder = when (code) {
            0x10 -> STOPPED
            0x11 -> PLAYING
            0x12 -> PAUSED
            0x81 -> RECORDING
            0x82 -> STANDBY
            else -> OTHER
        }
    }
}
