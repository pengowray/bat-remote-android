package com.oversample.x8remote.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun hex(text: String): ByteArray =
    if (text == "-") ByteArray(0) else text.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

private fun hexBytes(text: String) = hex(text)

private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }

/* The lines of vectors.txt, which tools/make_vectors.mjs writes from the page's JavaScript. */
private val vectors: List<List<String>> by lazy {
    WireTest::class.java.getResource("/vectors.txt")!!.readText().lines().filter { it.isNotBlank() }.map { it.split(" ") }
}

class WireTest {
    @Test fun cobsMatchesThePage() {
        val cases = vectors.filter { it[0] == "cobs" }
        assertTrue(cases.size >= 10)
        for (case in cases) {
            assertEquals(case[2], Cobs.encode(hex(case[1])).hex().ifEmpty { "-" })
            assertArrayEquals(hex(case[1]), Cobs.decode(hex(case[2])))
        }
    }

    @Test fun cobsRefusesBadInput() {
        assertNull(Cobs.decode(hex("00")))
        assertNull(Cobs.decode(hex("0501")))
        assertNull(Cobs.decode(hex("030100")))
    }

    @Test fun unlockPacketsMatchThePage() {
        val cases = vectors.filter { it[0] == "unlock" }
        assertEquals(5, cases.size)
        for (case in cases) assertEquals(case[4], Packets.batUnlock(case[1], case[2].toLong(), case[3].toInt()).hex())
    }

    /* docs/BLUETOOTH.md of the firmware repository, "0x4243, set: unlock". */
    @Test fun unlockPacketMatchesTheFirmwareDocument() {
        assertEquals("4452304142436adf02400294" + "9d3f", Packets.batUnlock("493817", 1793000000, 660).hex())
    }

    @Test fun statusAndStreamMatchThePage() {
        assertEquals(vectors.first { it[0] == "status" }[1], Packets.batStatus().hex())
        for (case in vectors.filter { it[0] == "stream" }) assertEquals(case[2], Packets.batStream(case[1].toInt()).hex())
    }

    @Test fun startUpWriteMatchesThePage() {
        val case = vectors.first { it[0] == "startup" }
        val packets = case[1].split(",").map { hex(it) }
        assertEquals(13, packets.size)
        packets.forEach { assertNull(Packets.refusal(it)) }
        val write = packets.map { Cobs.frame(it) }.reduce { all, frame -> all + frame }
        assertEquals(221, write.size)
        assertEquals(case[2], write.hex())
        assertEquals(packets.map { it.hex() }, FrameReader().push(write).map { it.hex() })
    }

    @Test fun frameReaderJoinsSplitFrames() {
        val reader = FrameReader()
        val frame = Cobs.frame(Packets.batStatus())
        val got = ArrayList<ByteArray>()
        for (byte in frame + frame) got += reader.push(byteArrayOf(byte))
        assertEquals(2, got.size)
        assertArrayEquals(Packets.batStatus(), got[1])
    }

    @Test fun codeDigits() {
        assertEquals("493817", Packets.codeDigits("493 817"))
        assertNull(Packets.codeDigits("49381"))
        assertNull(Packets.codeDigits(""))
        assertNull(Packets.codeDigits(null))
    }

    @Test fun uploadAndBadLengthPacketsAreRefused() {
        for (command in 0x50..0x57) {
            assertNotNull(Packets.refusal(hex("4452f041%02x000000000000000000".format(command))))
        }
        /* A payload length of 0xFFF2, with and without that many bytes after it. */
        assertNotNull(Packets.refusal(hex("4452f0413200000000000000fff2")))
        assertNotNull(Packets.refusal(hex("4452f04132000000000000000001")))
        assertNull(Packets.refusal(hex("4452f0413200000000000000000155")))
        assertNotNull(Packets.refusal(hex("4452304242400000000000000000ff")))
        assertNotNull(Packets.refusal(hex("0000304242400000000000000000")))
        assertNotNull(Packets.refusal(hex("4452")))
        assertNull(Packets.refusal(Packets.batStatus()))
    }

    @Test fun transport() {
        assertEquals(Recorder.RECORDING, Recorder.of(Packets.transportCode(hex("445220200081000000000000000000000000"))))
        assertEquals(Recorder.STANDBY, Recorder.of(Packets.transportCode(hex("44522020008200000000000000000000"))))
        assertEquals(-1, Packets.transportCode(Packets.batStatus()))
    }
}

/** A clock the test moves. */
private class TestClock : Clock {
    var now = 1_796_800_000_000L
    private class Timer(val at: Long, val run: () -> Unit)
    private val timers = ArrayList<Timer>()

    override fun wallMs() = now
    override fun utcOffsetMinutes() = 600
    override fun after(ms: Long, run: () -> Unit): () -> Unit {
        val timer = Timer(now + ms, run)
        timers += timer
        return { timers.remove(timer) }
    }

    fun advance(ms: Long) {
        val end = now + ms
        while (true) {
            val next = timers.filter { it.at <= end }.minByOrNull { it.at } ?: break
            timers.remove(next)
            now = maxOf(now, next.at)
            next.run()
        }
        now = end
    }
}

/** A radio and an X8 in one. `reachable` false: connects are never answered, as when the
    X8 is out of range. The X8 answers the status request and the unlock as the bat firmware
    does, with Remote code `code` (null: the switch is off). */
private class FakeX8(private val clock: TestClock) : Radio {
    lateinit var core: LinkCore
    var reachable = true
    var code: String? = null
    var grantsCredits = true
    var silent = false
    var stock = false
    var locked = false
    var lastUnlock = 0L
    var connected = false
    var detectorOpen = true
    var nextResult = 0
    var transport = 0x10
    private var result = 0
    private var resultCount = 7
    val connects = ArrayList<Pair<String, Boolean>>()
    val fifoWrites = ArrayList<ByteArray>()
    val creditWrites = ArrayList<Int>()
    var closes = 0
    private var granted = false

    override fun connect(address: String, auto: Boolean) {
        connects += address to auto
        if (!reachable) return
        connected = true
        granted = false
        locked = code != null
        clock.after(10) { if (connected) core.radioUp() }
    }

    override fun close() {
        closes += 1
        connected = false
    }

    override fun write(toCredits: Boolean, bytes: ByteArray) {
        clock.after(5) {
            if (!connected) return@after
            core.writeDone(true)
            if (toCredits) {
                creditWrites += bytes[0].toInt() and 0xff
                if (!granted && grantsCredits && !silent) core.notifiedCredits(byteArrayOf(0x10))
                granted = true
                return@after
            }
            fifoWrites += bytes
            if (grantsCredits) core.notifiedCredits(byteArrayOf(1))
            val packets = FrameReader().push(bytes)
            /* A locked X8 reads only the first packet of a write. */
            for (packet in if (locked) packets.take(1) else packets) answer(packet)
        }
    }

    fun fromX8(packet: ByteArray) = core.notifiedFifo(Cobs.frame(packet))

    private fun reply(packet: ByteArray, kind: Int, vararg at6: Int): ByteArray {
        val out = packet.copyOf(Packets.LENGTH)
        out[3] = kind.toByte()
        for (i in 6 until Packets.LENGTH) out[i] = 0
        at6.forEachIndexed { i, value -> out[6 + i] = value.toByte() }
        return out
    }

    private fun answer(packet: ByteArray) {
        if (silent) return
        if (packet.contentEquals(Packets.transportStatus())) {
            return fromX8(hexBytes("445220200000000000000000000000000000").also { it[5] = transport.toByte() })
        }
        val number = Packets.settingNumber(packet)
        if (stock && number in 0x4240..0x424f) return fromX8(reply(packet, 0xa5))
        when (number) {
            Packets.BAT_STATUS -> fromX8(reply(packet, 0x20, 0x01, 0x3b, (if (locked) 2 else 0) or (if (code != null) 4 else 0), 1, result, resultCount))
            Packets.BAT_COMMAND -> if (!locked) {
                fromX8(reply(packet, 0x20, if (detectorOpen) 1 else 0))
                val start = Packets.u8(packet, 12) == Packets.COMMAND_START
                if (detectorOpen) clock.after(700) {
                    result = if (nextResult != 0) nextResult else if (start) 1 else 3
                    resultCount = (resultCount + 1) and 0xff
                    if (nextResult == 0 && connected) {
                        transport = if (start) 0x81 else 0x10
                        fromX8(hexBytes("445220200000000000000000000000000000").also { it[5] = transport.toByte() })
                    }
                }
            }
            Packets.BAT_POWER_OFF -> fromX8(reply(packet, 0x20, 1))
            Packets.BAT_UNLOCK -> {
                val time = (Packets.u16(packet, 6).toLong() shl 16) or Packets.u16(packet, 8).toLong()
                val offset = Packets.u16(packet, 10).toShort().toInt()
                val right = code?.let { Packets.batUnlock(it, time, offset).contentEquals(packet) }
                val result = when {
                    right == null -> Packets.UNLOCK_NO_CODE_NEEDED
                    !right -> Packets.UNLOCK_WRONG_CODE
                    time <= lastUnlock -> Packets.UNLOCK_TIME_NOT_LATER
                    else -> Packets.UNLOCK_UNLOCKED
                }
                if (result == Packets.UNLOCK_UNLOCKED) {
                    locked = false
                    lastUnlock = time
                }
                fromX8(reply(packet, 0x20, result))
            }
            else -> if (Packets.u8(packet, 2) == 0x10) {
                /* A button: REC starts, HOME stops. */
                transport = if (Packets.u8(packet, 5) == Packets.BUTTON_REC) 0x81 else 0x10
                fromX8(hexBytes("445220200000000000000000000000000000").also { it[5] = transport.toByte() })
            } else if (!locked) fromX8(reply(packet, 0x20))
        }
    }

    /** The connection drops, as when the X8 goes out of range. */
    fun drop() {
        connected = false
        core.radioDown("out of range")
    }
}

private class Setup {
    val clock = TestClock()
    val x8 = FakeX8(clock)
    val states = ArrayList<LinkState>()
    val toPage = ArrayList<ByteArray>()
    val log = ArrayList<String>()
    val core = LinkCore(x8, clock, object : LinkEvents {
        override fun state(state: LinkState) { states += state }
        override fun packet(bytes: ByteArray) { toPage += bytes }
        override fun log(line: String) { log += line }
    })

    init {
        x8.core = core
    }

    fun connect(): Setup {
        core.start(ADDRESS)
        clock.advance(200)
        return this
    }

    fun send(vararg packets: ByteArray): String? {
        var result: String? = "not answered"
        core.send(packets.toList()) { result = it }
        clock.advance(100)
        return result
    }

    companion object {
        const val ADDRESS = "AA:BB:CC:DD:EE:FF"
    }
}

class LinkCoreTest {
    @Test fun connectsToAnX8WithoutALock() {
        val s = Setup().connect()
        assertEquals(Phase.READY, s.core.state.phase)
        assertEquals(Lock.OPEN, s.core.state.lock)
        assertEquals(1, s.core.state.epoch)
        assertEquals(listOf(0xfe), s.x8.creditWrites)
        /* The status request went alone, as the first write. */
        assertArrayEquals(Cobs.frame(Packets.batStatus()), s.x8.fifoWrites[0])
        assertEquals(1, s.x8.fifoWrites.size)
    }

    @Test fun stockFirmwareHasNoLock() {
        val s = Setup()
        s.x8.stock = true
        s.connect()
        assertEquals(Phase.READY, s.core.state.phase)
        assertEquals(Lock.OPEN, s.core.state.lock)
    }

    @Test fun unlocksWithThePagesCode() {
        val s = Setup()
        s.x8.code = "493817"
        s.core.setCodes(null, mapOf("aa:bb:cc:dd:ee:ff" to "493 817"))
        s.connect()
        assertEquals(Lock.OPEN, s.core.state.lock)
        assertEquals(2, s.x8.fifoWrites.size)
        assertEquals(Cobs.frame(Packets.batUnlock("493817", 1_796_800_000, 600)).hex(), s.x8.fifoWrites[1].hex())
    }

    @Test fun wrongCodeIsSentOnce() {
        val s = Setup()
        s.x8.code = "493817"
        s.core.setCodes("111111", emptyMap())
        s.connect()
        s.clock.advance(60_000)
        assertEquals(Phase.READY, s.core.state.phase)
        assertEquals(Lock.WRONG_CODE, s.core.state.lock)
        assertEquals(2, s.x8.fifoWrites.size)
    }

    @Test fun noCodeLeavesTheConnectionLocked() {
        val s = Setup()
        s.x8.code = "493817"
        s.connect()
        assertEquals(Lock.NEEDS_CODE, s.core.state.lock)
        assertEquals(1, s.x8.fifoWrites.size)
        /* The page then unlocks, and its next status request shows the lock open. */
        assertNull(s.send(Packets.batUnlock("493817", 1_796_800_050, 600)))
        assertNull(s.send(Packets.batStatus()))
        assertEquals(Lock.OPEN, s.core.state.lock)
    }

    @Test fun unlockTimeIsLaterThanThePagesLastUnlock() {
        val s = Setup()
        s.x8.code = "493817"
        s.connect()
        /* The page's clock is ahead of this one by an hour. */
        val pageTime = 1_796_803_600L
        assertNull(s.send(Packets.batUnlock("493817", pageTime, 600)))
        s.core.setCodes("493817", emptyMap())
        s.x8.drop()
        s.clock.advance(5_000)
        assertEquals(Lock.OPEN, s.core.state.lock)
        assertEquals(pageTime + 1, s.x8.lastUnlock)
    }

    @Test fun reconnectsAndUnlocksAfterADrop() {
        val s = Setup()
        s.x8.code = "493817"
        s.core.setCodes("493817", emptyMap())
        s.connect()
        s.x8.drop()
        assertEquals(Phase.RECONNECTING, s.core.state.phase)
        s.clock.advance(3_000)
        assertEquals(Phase.READY, s.core.state.phase)
        assertEquals(Lock.OPEN, s.core.state.lock)
        assertEquals(2, s.core.state.epoch)
        /* A new connection starts its credits again. */
        assertEquals(listOf(0xfe, 0xfe), s.x8.creditWrites)
    }

    @Test fun keepsTryingWhileTheX8IsAway() {
        val s = Setup().connect()
        s.x8.reachable = false
        s.x8.drop()
        s.clock.advance(3 * 60 * 60 * 1000L)
        assertEquals(Phase.RECONNECTING, s.core.state.phase)
        /* Short tries and long waits both. */
        assertTrue(s.x8.connects.any { it.second })
        assertTrue(s.x8.connects.count { !it.second } > 6)
        /* At most a few tries a minute over the three hours. */
        assertTrue(s.x8.connects.size < 200)
        s.x8.reachable = true
        s.clock.advance(11 * 60 * 1000L)
        assertEquals(Phase.READY, s.core.state.phase)
    }

    @Test fun aPressThatDoesNotReachTheX8Fails() {
        val s = Setup()
        s.x8.reachable = false
        s.core.start(Setup.ADDRESS)
        s.clock.advance(60_000)
        assertEquals(Phase.IDLE, s.core.state.phase)
        assertNotNull(s.core.state.failure)
        assertEquals(3, s.x8.connects.size)
        s.clock.advance(3_600_000)
        assertEquals(3, s.x8.connects.size)
    }

    @Test fun disconnectStopsEverything() {
        val s = Setup().connect()
        s.core.stop()
        assertEquals(Phase.IDLE, s.core.state.phase)
        s.clock.advance(3_600_000)
        assertEquals(1, s.x8.connects.size)
        assertEquals("Not connected to the X8.", s.send(Packets.batStatus()))
    }

    @Test fun aConnectionThatSendsNothingIsReplaced() {
        val s = Setup()
        s.x8.silent = true
        s.core.start(Setup.ADDRESS)
        s.clock.advance(2_600)
        assertEquals(2, s.x8.connects.size)
    }

    @Test fun noCreditsFailsTheSend() {
        val s = Setup().connect()
        s.x8.grantsCredits = false
        /* The connect left 16 credits less the one the status request used, plus its 1 back. */
        repeat(16) { assertNull(s.send(Packets.batStatus())) }
        var result: String? = "not answered"
        s.core.send(listOf(Packets.batStatus())) { result = it }
        s.clock.advance(4_900)
        assertEquals("not answered", result)
        s.clock.advance(200)
        assertEquals("No credits from the X8.", result)
    }

    @Test fun oneSendIsOneWrite() {
        val s = Setup().connect()
        val before = s.x8.fifoWrites.size
        assertNull(s.send(Packets.batStatus(), Packets.batStream(3), Packets.batStatus()))
        assertEquals(before + 1, s.x8.fifoWrites.size)
        assertEquals(3, FrameReader().push(s.x8.fifoWrites.last()).size)
    }

    @Test fun refusedPacketsAreNotWritten() {
        val s = Setup().connect()
        val before = s.x8.fifoWrites.size
        assertNotNull(s.send(Packets.batStatus(), hex("4452f04157000000000000000000")))
        assertNotNull(s.send(hex("4452f0413200000000000000fff2")))
        assertEquals(before, s.x8.fifoWrites.size)
    }

    @Test fun grantsMoreCreditsAsNotificationsArrive() {
        val s = Setup().connect()
        repeat(400) { s.x8.fromX8(hex("44522020001000000000000000000000")) }
        s.clock.advance(100)
        /* 0xFE at the start, then 0x7F each time 0x7F or fewer are left. */
        assertEquals(0xfe, s.x8.creditWrites[0])
        assertTrue(s.x8.creditWrites.drop(1).all { it == 0x7f })
        assertEquals(1 + (400 + 1 - 0x7f + 0x7e) / 0x7f, s.x8.creditWrites.size)
    }

    @Test fun recorderStateFollowsTheTransportStatus() {
        val s = Setup().connect()
        s.x8.fromX8(hex("44522020008100000000000000000000"))
        assertEquals(Recorder.RECORDING, s.core.state.recorder)
        s.x8.fromX8(hex("44522020001000000000000000000000"))
        assertEquals(Recorder.STOPPED, s.core.state.recorder)
    }

    @Test fun aHiddenPageGetsNoPacketsAndNoStream() {
        val s = Setup().connect()
        assertNull(s.send(Packets.batStream(3)))
        val transports = { s.toPage.count { Packets.transportCode(it) >= 0 } }
        val shown = transports()
        s.core.pageShown(false)
        s.clock.advance(100)
        assertEquals(Cobs.frame(Packets.batStream(0)).hex(), s.x8.fifoWrites.last().hex())
        s.x8.fromX8(hex("44522020008100000000000000000000"))
        assertEquals(shown, transports())
        /* The state is still followed, for the notification. */
        assertEquals(Recorder.RECORDING, s.core.state.recorder)
        s.core.pageShown(true)
        s.clock.advance(100)
        assertEquals(Cobs.frame(Packets.batStream(3)).hex(), s.x8.fifoWrites.last().hex())
        s.x8.fromX8(hex("44522020001000000000000000000000"))
        assertEquals(shown + 1, transports())
    }

    @Test fun afterAReconnectWithThePageHiddenTheRecordersStateIsAskedFor() {
        val s = Setup().connect()
        s.core.pageShown(false)
        s.clock.advance(100)
        s.x8.drop()
        assertEquals(Recorder.UNKNOWN, s.core.state.recorder)
        s.clock.advance(5000)
        assertEquals(Phase.READY, s.core.state.phase)
        assertEquals(Recorder.STOPPED, s.core.state.recorder)
    }

    private fun powerOffPacket() = hexBytes("4452304142500100000000000000")

    @Test fun aDropSoonAfterPowerOffStopsTheApp() {
        val s = Setup().connect()
        assertNull(s.send(powerOffPacket()))
        s.clock.advance(3000)
        val connects = s.x8.connects.size
        s.x8.drop()
        assertEquals(Phase.IDLE, s.core.state.phase)
        assertNull(s.core.state.failure)
        s.clock.advance(600_000)
        assertEquals(connects, s.x8.connects.size)
    }

    @Test fun aDropLongAfterPowerOffIsAnOrdinaryDrop() {
        val s = Setup().connect()
        assertNull(s.send(powerOffPacket()))
        s.clock.advance(11_000)
        s.x8.drop()
        assertEquals(Phase.RECONNECTING, s.core.state.phase)
        s.clock.advance(5000)
        assertEquals(Phase.READY, s.core.state.phase)
    }

    @Test fun bluetoothOffAndOn() {
        val s = Setup().connect()
        s.core.bluetooth(false)
        assertEquals(Phase.BLUETOOTH_OFF, s.core.state.phase)
        s.clock.advance(600_000)
        assertEquals(1, s.x8.connects.size)
        s.core.bluetooth(true)
        s.clock.advance(3_000)
        assertEquals(Phase.READY, s.core.state.phase)
    }

    @Test fun sendsWaitingAtADropFail() {
        val s = Setup().connect()
        var result: String? = "not answered"
        s.core.send(listOf(Packets.batStatus())) { result = it }
        s.x8.drop()
        assertEquals("The connection to the X8 ended.", result)
    }

    /* Record and Stop from the notification. */

    private fun Setup.sentPackets(from: Int) = x8.fifoWrites.drop(from).flatMap { FrameReader().push(it) }

    @Test fun recordOnBatFirmwareSendsTheCommandAndWaitsForItsResult() {
        val s = Setup().connect()
        val before = s.x8.fifoWrites.size
        s.core.record()
        assertEquals(Command(start = true), s.core.state.command)
        /* A second press while the first is under way does nothing. */
        s.core.record()
        s.clock.advance(3_000)
        assertNull(s.core.state.command)
        assertEquals(Recorder.RECORDING, s.core.state.recorder)
        val sent = s.sentPackets(before)
        assertEquals(Packets.batStatus().hex(), sent[0].hex())
        assertEquals(Packets.batCommand(Packets.COMMAND_START, 0, 1_796_800_000, 600).hex(), sent[1].hex())
        assertEquals(1, sent.count { Packets.settingNumber(it) == Packets.BAT_COMMAND })
        /* Each packet went in a write of its own. */
        assertEquals(sent.size, s.x8.fifoWrites.size - before)
    }

    @Test fun recordUsesThePagesLastLocationAndHeadphonesChoice() {
        val s = Setup().connect()
        val location = hex("4452304142420102030405060709")
        assertNull(s.send(location))
        assertNull(s.send(Packets.batCommand(Packets.COMMAND_START, 2, 1_796_700_000, 600)))
        s.clock.advance(3_000)
        s.core.stopRecording()
        s.clock.advance(3_000)
        assertEquals(Recorder.STOPPED, s.core.state.recorder)
        val before = s.x8.fifoWrites.size
        s.core.record()
        s.clock.advance(3_000)
        val sent = s.sentPackets(before)
        assertEquals(location.hex(), sent[1].hex())
        assertEquals(Packets.batCommand(Packets.COMMAND_START, 2, s.clock.now / 1000 - 3, 600).hex(), sent[2].hex())
    }

    @Test fun recordWithBatDetectorClosedSaysSo() {
        val s = Setup().connect()
        s.x8.detectorOpen = false
        s.core.record()
        s.clock.advance(1_000)
        assertEquals(Command(start = true, fault = CommandFault.NOT_OPEN), s.core.state.command)
        s.clock.advance(60_000)
        assertNull(s.core.state.command)
    }

    @Test fun aResultThatIsAFailureIsShown() {
        val s = Setup().connect()
        s.x8.nextResult = Packets.RESULT_SETTINGS_OPEN
        s.core.record()
        s.clock.advance(3_000)
        assertEquals(Command(start = true, fault = CommandFault.SETTINGS_OPEN), s.core.state.command)
        /* The next command replaces the line. */
        s.x8.nextResult = 0
        s.core.record()
        s.clock.advance(3_000)
        assertNull(s.core.state.command)
    }

    @Test fun noResultInTimeIsNoAnswer() {
        val s = Setup().connect()
        s.core.record()
        s.clock.advance(300)
        s.x8.silent = true
        s.clock.advance(60_000)
        assertEquals(Command(start = true, fault = CommandFault.NO_ANSWER), s.core.state.command)
    }

    @Test fun stockFirmwareGetsTheRecAndHomeButtons() {
        val s = Setup()
        s.x8.stock = true
        s.connect()
        val before = s.x8.fifoWrites.size
        s.core.record()
        s.clock.advance(500)
        assertEquals(Recorder.RECORDING, s.core.state.recorder)
        s.core.stopRecording()
        s.clock.advance(500)
        assertEquals(Recorder.STOPPED, s.core.state.recorder)
        assertEquals(listOf("4452104100" + "0b0000000000000000", "44521041000800" + "00000000000000"), s.sentPackets(before).map { it.hex() })
        assertNull(s.core.state.command)
    }

    @Test fun stopInStandbyIsTheHomeButton() {
        val s = Setup().connect()
        s.x8.fromX8(hex("44522020008200000000000000000000"))
        val before = s.x8.fifoWrites.size
        s.core.stopRecording()
        s.clock.advance(500)
        assertEquals(listOf(Packets.pressButton(Packets.BUTTON_HOME).hex()), s.sentPackets(before).map { it.hex() })
    }

    @Test fun recordDoesNothingWhileLockedOrNotConnected() {
        val s = Setup()
        s.core.record()
        assertNull(s.core.state.command)
        s.x8.code = "493817"
        s.connect()
        val before = s.x8.fifoWrites.size
        s.core.record()
        s.clock.advance(1_000)
        assertNull(s.core.state.command)
        assertEquals(before, s.x8.fifoWrites.size)
    }

    @Test fun aDropEndsACommandUnderWay() {
        val s = Setup().connect()
        s.core.record()
        s.x8.drop()
        assertNull(s.core.state.command)
        s.clock.advance(60_000)
        assertNull(s.core.state.command)
    }

    @Test fun commandPacketsMatchThePage() {
        for (case in vectors.filter { it[0] == "command" }) {
            assertEquals(case[5], Packets.batCommand(case[1].toInt(), case[2].toInt(), case[3].toLong(), case[4].toInt()).hex())
        }
        for (case in vectors.filter { it[0] == "button" }) assertEquals(case[2], Packets.pressButton(case[1].toInt()).hex())
        assertEquals(3, vectors.count { it[0] == "command" })
        assertEquals(2, vectors.count { it[0] == "button" })
    }
}
