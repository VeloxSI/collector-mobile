package com.example.csicollector

internal object ClockProtocol {
    const val PORT = 47777
    const val REQUEST_SIZE = 16
    const val RESPONSE_SIZE = 36
    const val PROBE = 1
    const val DISCOVER = 2
    const val STATUS = 3
    const val LEGACY_STATUS_RESPONSE_SIZE = 164
    const val STATUS_RESPONSE_SIZE = 256
    const val CONTROL_REQUEST_SIZE = 96
    const val START = 4
    const val STOP = 5
    const val IDLE = 0
    const val STARTING = 1
    const val ACTIVE = 2
    const val STOPPING = 3
    const val ERROR = 4
    const val OK = 0
    const val PENDING = 1
    const val BUSY = 2

    data class Control(val type: Int, val bootId: Long, val id: Int,
                       val generation: Long, val name: String)
    data class Session(val state: Int, val result: Int, val generation: Long,
                       val commandId: Int, val startedUs: Long, val stoppedUs: Long,
                       val name: String)

    data class Reply(
        val type: Int,
        val sequence: Int,
        val bootId: Long,
        val receivedUs: Long,
        val sentUs: Long
    )

    data class ReceiverStatus(
        val id: Int,
        val linkValid: Boolean,
        val dataRateTenths: Long,
        val pollRateTenths: Long,
        val recordsWritten: Long,
        val recordsSynced: Long,
        val receiverDrops: Long,
        val collectorDrops: Long,
        val invalidFrames: Long,
        val writeErrors: Long,
        val lastValidAgeMs: Long
    )

    data class CollectorStatus(
        val bootId: Long,
        val receiverCount: Int,
        val mockStorage: Boolean,
        val storageReady: Boolean,
        val filesBusy: Boolean,
        val fileManagerSupported: Boolean,
        val writerQueueDepth: Int,
        val rateWindowMs: Long,
        val writerQueueCapacity: Int,
        val session: Session?,
        val receivers: List<ReceiverStatus>,
        val sampledAtPhoneUs: Long
    )

    fun request(type: Int, sequence: Int): ByteArray = ByteArray(REQUEST_SIZE).also {
        it[0] = 'E'.code.toByte()
        it[1] = 'C'.code.toByte()
        it[2] = 'L'.code.toByte()
        it[3] = 'K'.code.toByte()
        it[4] = 1
        it[5] = type.toByte()
        write32(it, 8, sequence)
    }

    fun parse(bytes: ByteArray, length: Int): Reply? {
        if (length != RESPONSE_SIZE || bytes.size < length || bytes[0] != 'E'.code.toByte() ||
            bytes[1] != 'C'.code.toByte() || bytes[2] != 'L'.code.toByte() ||
            bytes[3] != 'K'.code.toByte() || bytes[4].toInt() != 1) return null
        val type = bytes[5].toInt() and 0xff
        if (type != (PROBE or 0x80) && type != (DISCOVER or 0x80)) return null
        val received = read64(bytes, 20)
        val sent = read64(bytes, 28)
        if (received < 0 || sent < received) return null
        return Reply(type, read32(bytes, 8), read64(bytes, 12), received, sent)
    }

    fun parseStatus(bytes: ByteArray, length: Int, sequence: Int, sampledAtPhoneUs: Long,
                    responseType: Int = STATUS or 0x80): CollectorStatus? {
        if ((length != STATUS_RESPONSE_SIZE && length != LEGACY_STATUS_RESPONSE_SIZE) ||
            bytes.size < length || bytes[0] != 'E'.code.toByte() ||
            bytes[1] != 'C'.code.toByte() || bytes[2] != 'L'.code.toByte() ||
            bytes[3] != 'K'.code.toByte() || bytes[4].toInt() != 1 ||
            (bytes[5].toInt() and 0xff) != responseType || read32(bytes, 8) != sequence) return null
        if (read64(bytes, 20) < 0 || read64(bytes, 28) < read64(bytes, 20)) return null
        val session = if (length == STATUS_RESPONSE_SIZE) {
            val state = bytes[164].toInt() and 0xff
            val result = bytes[165].toInt() and 0xff
            val nameBytes = bytes.copyOfRange(192, 256)
            val end = nameBytes.indexOf(0.toByte())
            if (state !in IDLE..ERROR || result !in 0..8 || end < 0) return null
            val name = String(nameBytes, 0, end, Charsets.US_ASCII)
            if (name.isNotEmpty() && !validName(name)) return null
            Session(state, result, readUnsigned32(bytes, 168), read32(bytes, 172),
                    read64(bytes, 176), read64(bytes, 184), name)
        } else null
        val count = bytes[36].toInt() and 0xff
        if (count !in 1..3) return null
        val flags = bytes[37].toInt() and 0xff
        val receivers = (0 until count).map { i ->
            val at = 44 + i * 40
            ReceiverStatus(
                id = bytes[at].toInt() and 0xff,
                linkValid = bytes[at + 1].toInt() != 0,
                dataRateTenths = readUnsigned32(bytes, at + 4),
                pollRateTenths = readUnsigned32(bytes, at + 8),
                recordsWritten = readUnsigned32(bytes, at + 12),
                recordsSynced = readUnsigned32(bytes, at + 16),
                receiverDrops = readUnsigned32(bytes, at + 20),
                collectorDrops = readUnsigned32(bytes, at + 24),
                invalidFrames = readUnsigned32(bytes, at + 28),
                writeErrors = readUnsigned32(bytes, at + 32),
                lastValidAgeMs = readUnsigned32(bytes, at + 36)
            )
        }
        if (receivers.withIndex().any { it.value.id != it.index + 1 }) return null
        return CollectorStatus(
            bootId = read64(bytes, 12),
            receiverCount = count,
            mockStorage = flags and 1 != 0,
            storageReady = flags and 2 != 0,
            filesBusy = flags and 4 != 0,
            fileManagerSupported = flags and 8 != 0,
            writerQueueDepth = ((bytes[38].toInt() and 0xff) shl 8) or (bytes[39].toInt() and 0xff),
            rateWindowMs = readUnsigned32(bytes, 40),
            writerQueueCapacity = if (session != null) read16(bytes, 166) else 96,
            session = session,
            receivers = receivers,
            sampledAtPhoneUs = sampledAtPhoneUs
        )
    }

    fun validName(name: String): Boolean = name.length in 1..63 &&
        name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' }

    fun controlRequest(control: Control, sequence: Int): ByteArray {
        require(control.type == START || control.type == STOP)
        require(validName(control.name) && control.id != 0)
        return request(control.type, sequence).copyOf(CONTROL_REQUEST_SIZE).also {
            write64(it, 16, control.bootId)
            write32(it, 24, control.id)
            write32(it, 28, control.generation.toInt())
            control.name.toByteArray(Charsets.US_ASCII).copyInto(it, 32)
        }
    }

    private fun read16(a: ByteArray, i: Int) =
        ((a[i].toInt() and 0xff) shl 8) or (a[i + 1].toInt() and 0xff)

    private fun write64(a: ByteArray, i: Int, n: Long) {
        for (j in 0..7) a[i + j] = (n ushr (56 - 8 * j)).toByte()
    }

    private fun write32(a: ByteArray, i: Int, n: Int) {
        for (j in 0..3) a[i + j] = (n ushr (24 - 8 * j)).toByte()
    }

    private fun read32(a: ByteArray, i: Int): Int {
        var n = 0
        for (j in 0..3) n = (n shl 8) or (a[i + j].toInt() and 0xff)
        return n
    }

    private fun read64(a: ByteArray, i: Int): Long {
        var n = 0L
        for (j in 0..7) n = (n shl 8) or (a[i + j].toLong() and 0xff)
        return n
    }

    private fun readUnsigned32(a: ByteArray, i: Int) = read32(a, i).toLong() and 0xffffffffL
}
