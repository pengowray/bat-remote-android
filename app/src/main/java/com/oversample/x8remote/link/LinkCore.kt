package com.oversample.x8remote.link

/** The phone's Bluetooth as the link uses it. On the phone this is AndroidRadio; the tests
    use a fake. Every call and every answer is on one thread. */
interface Radio {
    /** Connects, finds the serial port service and turns on its notifications (Credits,
        then FIFO). Answered once with LinkCore.radioUp or LinkCore.radioDown. `auto` asks
        the phone to connect whenever it next hears the X8, however long that takes. */
    fun connect(address: String, auto: Boolean)

    /** Ends the connection, or the try to connect. Not answered. */
    fun close()

    /** One write with response to Credits or to FIFO. Answered with LinkCore.writeDone. */
    fun write(toCredits: Boolean, bytes: ByteArray)
}

interface Clock {
    /** Milliseconds since 1970. */
    fun wallMs(): Long
    fun utcOffsetMinutes(): Int

    /** Runs `run` after `ms`. The result cancels it. */
    fun after(ms: Long, run: () -> Unit): () -> Unit
}

enum class Phase { IDLE, CONNECTING, READY, RECONNECTING, BLUETOOTH_OFF }

/** Whether the X8 lets this connection in. UNKNOWN: the X8 did not answer the question
    (TASCAM's firmware and bat firmware before B298 have no lock and refuse it, which is OPEN). */
enum class Lock { UNKNOWN, OPEN, NEEDS_CODE, WRONG_CODE }

/** Why a Record or Stop from the notification did not do it. */
enum class CommandFault { NOT_OPEN, GUIDE_ON, SETTINGS_OPEN, NO_RESPONSE, NO_ANSWER, UNKNOWN_COMMAND, NOT_SENT }

/** A Record (`start`) or Stop from the notification that is under way (`fault` null) or
    that failed. */
data class Command(val start: Boolean, val fault: CommandFault? = null)

data class LinkState(
    val phase: Phase = Phase.IDLE,
    val lock: Lock = Lock.UNKNOWN,
    val recorder: Recorder = Recorder.UNKNOWN,
    val address: String? = null,
    /** Goes up by one each time a connection becomes READY. */
    val epoch: Int = 0,
    /** Why the last press of Connect did not reach the X8, or null. */
    val failure: String? = null,
    /** The notification's Record or Stop while it is under way, and after it failed until
        the recorder's state changes or COMMAND_FAULT_MS pass. */
    val command: Command? = null,
)

interface LinkEvents {
    fun state(state: LinkState)

    /** One packet from the X8 for the page, sent only while the page is shown. */
    fun packet(bytes: ByteArray)
    fun log(line: String)
}

/** One X8's connection: the serial port service's flow control, one write at a time, the
    Remote code's unlock after each connect, and connecting again after a drop until stop().
    None of it needs the page, so it goes on with the screen off. */
class LinkCore(private val radio: Radio, private val clock: Clock, private val events: LinkEvents) {
    private class Write(val toCredits: Boolean, val bytes: ByteArray, val done: (String?) -> Unit) {
        var cancelWait: (() -> Unit)? = null
    }

    var state = LinkState()
        private set

    private var selectedCode: String? = null
    private var codes: Map<String, String> = emptyMap()
    private var pageShown = true
    private var bluetoothOn = true

    /* One connection. */
    private var up = false
    private var txCredits = 0
    private var rxCredits = 0
    private val writes = ArrayDeque<Write>()
    private var writing: Write? = null
    private val reader = FrameReader()
    private var heard = false
    private var opening: ((ByteArray) -> Boolean)? = null
    private var streamBits = 0
    private var lastUnlockTime = 0L

    /* Record and Stop from the notification. */
    private var batFirmware = false
    private var locationPacket: ByteArray? = null
    private var startArgument = 0
    private var watching: ((ByteArray) -> Unit)? = null
    private var cancelCommandTimer: (() -> Unit)? = null
    private var commandRun = 0

    /* Tries to connect. */
    private var triesLeft = 0
    private var step = 0
    private var cancelTimer: (() -> Unit)? = null
    private var wasReady = false

    private fun set(next: LinkState) {
        if (next == state) return
        state = next
        events.state(next)
    }

    private fun timer(ms: Long, run: () -> Unit) {
        cancelTimer?.invoke()
        var cancelled = false
        val cancel = clock.after(ms) { if (!cancelled) run() }
        cancelTimer = { cancelled = true; cancel() }
    }

    private fun noTimer() {
        cancelTimer?.invoke()
        cancelTimer = null
    }

    /** The Remote codes the page holds: the selected X8's, and each remembered X8's by its
        Bluetooth address. */
    fun setCodes(selected: String?, byAddress: Map<String, String>) {
        selectedCode = Packets.codeDigits(selected)
        codes = byAddress.mapNotNull { (address, code) -> Packets.codeDigits(code)?.let { address.uppercase() to it } }.toMap()
    }

    private fun codeFor(address: String): String? = codes[address.uppercase()] ?: selectedCode

    /** A press of Connect. A try that fails is made again at once, CONNECT_TRIES times in
        all, and then the state is IDLE with the reason. */
    fun start(address: String) {
        endConnection("a new connection was asked for")
        noTimer()
        wasReady = false
        triesLeft = CONNECT_TRIES
        set(LinkState(phase = if (bluetoothOn) Phase.CONNECTING else Phase.BLUETOOTH_OFF, address = address, epoch = state.epoch))
        if (bluetoothOn) tryDirect()
    }

    /** A press of Disconnect. */
    fun stop() {
        events.log("Disconnect")
        endConnection("Disconnect was pressed")
        noTimer()
        set(LinkState(epoch = state.epoch))
    }

    /** The phone's Bluetooth was turned on or off. */
    fun bluetooth(on: Boolean) {
        if (on == bluetoothOn) return
        bluetoothOn = on
        val address = state.address ?: return
        if (!on) {
            events.log("The phone's Bluetooth is off")
            endConnection("the phone's Bluetooth was turned off")
            noTimer()
            set(state.copy(phase = Phase.BLUETOOTH_OFF, lock = Lock.UNKNOWN, recorder = Recorder.UNKNOWN, command = null))
        } else if (state.phase == Phase.BLUETOOTH_OFF) {
            events.log("The phone's Bluetooth is on")
            if (wasReady) {
                step = 0
                set(state.copy(phase = Phase.RECONNECTING))
                nextReconnectStep()
            } else {
                start(address)
            }
        }
    }

    /** Whether the page is on screen. A hidden page gets no packets, and the detections
        and waterfall are turned off for as long: nothing reads them. */
    fun pageShown(shown: Boolean) {
        if (shown == pageShown) return
        pageShown = shown
        if (state.phase == Phase.READY && streamBits != 0) {
            enqueueFifo(listOf(Packets.batStream(if (shown) streamBits else 0))) {}
        }
    }

    /** Packets from the page, in one write. `done` gets null, or why they were not sent. */
    fun send(packets: List<ByteArray>, done: (String?) -> Unit) {
        if (state.phase != Phase.READY) return done("Not connected to the X8.")
        if (packets.isEmpty()) return done(null)
        packets.forEach { packet ->
            Packets.refusal(packet)?.let { return done(it) }
        }
        for (packet in packets) {
            when (Packets.settingNumber(packet)) {
                Packets.BAT_STREAM -> if (Packets.u8(packet, 3) == Packets.KIND_SET) streamBits = Packets.u8(packet, 6) and 3
                /* What the page last sent with a command goes with the notification's too:
                   the location, and whether the headphones are muted for the take. */
                Packets.BAT_LOCATION -> if (Packets.u8(packet, 3) == Packets.KIND_SET) locationPacket = packet.copyOf()
                Packets.BAT_COMMAND -> if (Packets.u8(packet, 3) == Packets.KIND_SET && Packets.u8(packet, 12) == Packets.COMMAND_START) {
                    startArgument = Packets.u8(packet, 13)
                }
                Packets.BAT_UNLOCK -> if (Packets.u8(packet, 3) == Packets.KIND_SET) {
                    val time = (Packets.u16(packet, 6).toLong() shl 16) or Packets.u16(packet, 8).toLong()
                    lastUnlockTime = maxOf(lastUnlockTime, time)
                }
            }
        }
        enqueueFifo(packets, done)
    }

    /* Writes: one at a time. A grant of credits goes before waiting packets. Each FIFO
       write uses one of the credits the X8's adapter gave, however many packets it holds. */

    private fun enqueueFifo(packets: List<ByteArray>, done: (String?) -> Unit) {
        val frames = packets.map { Cobs.frame(it) }
        val bytes = ByteArray(frames.sumOf { it.size })
        var at = 0
        frames.forEach { it.copyInto(bytes, at); at += it.size }
        val write = Write(false, bytes, done)
        var cancelled = false
        val cancel = clock.after(CREDIT_WAIT_MS) {
            if (!cancelled && writes.remove(write)) write.done("No credits from the X8.")
        }
        write.cancelWait = { cancelled = true; cancel() }
        writes.addLast(write)
        pump()
    }

    private fun pump() {
        if (!up || writing != null) return
        val next = writes.firstOrNull { it.toCredits } ?: writes.firstOrNull().takeIf { txCredits > 0 } ?: return
        writes.remove(next)
        next.cancelWait?.invoke()
        if (!next.toCredits) txCredits -= 1
        writing = next
        radio.write(next.toCredits, next.bytes)
    }

    fun writeDone(ok: Boolean) {
        val done = writing ?: return
        writing = null
        done.done(if (ok) null else "The phone could not write to the X8.")
        pump()
    }

    fun notifiedCredits(chunk: ByteArray) {
        if (!up || chunk.isEmpty()) return
        heard = true
        txCredits += Packets.u8(chunk, 0)
        pump()
    }

    fun notifiedFifo(chunk: ByteArray) {
        if (!up) return
        heard = true
        rxCredits -= 1
        if (rxCredits <= LATER_GRANT) {
            rxCredits += LATER_GRANT
            writes.addLast(Write(true, byteArrayOf(LATER_GRANT.toByte())) {})
            pump()
        }
        for (packet in reader.push(chunk)) {
            val code = Packets.transportCode(packet)
            if (code >= 0 && Recorder.of(code) != state.recorder) {
                /* A failed command's line gives way to the recorder's new state. */
                set(state.copy(recorder = Recorder.of(code), command = state.command?.takeIf { it.fault == null }))
            }
            if (opening?.invoke(packet) == true) continue
            watching?.invoke(packet)
            /* The page unlocks with a code typed or given later, and asks for the status
               every 2 s, so the status keeps the lock's state current. */
            if (state.phase == Phase.READY && Packets.settingNumber(packet) == Packets.BAT_STATUS && Packets.u8(packet, 3) == Packets.KIND_FROM_X8) {
                val locked = Packets.u8(packet, 8) and 2 != 0
                if (!locked && state.lock != Lock.OPEN) set(state.copy(lock = Lock.OPEN))
                if (locked && state.lock == Lock.OPEN) set(state.copy(lock = Lock.NEEDS_CODE))
            }
            if (state.phase == Phase.READY && pageShown) events.packet(packet)
        }
    }

    /* Connecting. */

    private fun tryDirect() {
        val address = state.address ?: return
        events.log("Connecting to $address")
        radio.connect(address, false)
        timer(DIRECT_WAIT_MS) {
            events.log("No connection after ${DIRECT_WAIT_MS / 1000} s")
            radio.close()
            connectFailed("The X8 did not answer.")
        }
    }

    fun radioDown(reason: String) {
        events.log(if (up) "Connection lost: $reason" else "Could not connect: $reason")
        endConnection(reason)
        connectFailed(reason)
    }

    /* Each cycle is DIRECT_STEPS tries that each wait a short time for the X8, then one
       long wait in which the phone connects whenever it hears the X8. The long wait
       doubles each cycle up to AUTO_WAIT_MAX_MS. */
    private fun nextReconnectStep() {
        val address = state.address ?: return
        val cycle = step / (DIRECT_STEPS + 1)
        val inCycle = step % (DIRECT_STEPS + 1)
        step += 1
        if (inCycle < DIRECT_STEPS) {
            timer(RECONNECT_GAP_MS) { tryDirect() }
        } else {
            val wait = minOf(AUTO_WAIT_MS shl minOf(cycle, 8), AUTO_WAIT_MAX_MS)
            events.log("Waiting up to ${wait / 60000} min for the X8 to be heard")
            radio.connect(address, true)
            timer(wait) {
                radio.close()
                nextReconnectStep()
            }
        }
    }

    private fun connectFailed(reason: String) {
        if (state.address == null || !bluetoothOn) return
        if (wasReady) {
            set(state.copy(phase = Phase.RECONNECTING, lock = Lock.UNKNOWN, recorder = Recorder.UNKNOWN, command = null))
            nextReconnectStep()
            return
        }
        triesLeft -= 1
        if (triesLeft > 0) {
            tryDirect()
        } else {
            noTimer()
            /* Shown by the page after "Could not connect: ". The log has each try's reason. */
            set(LinkState(epoch = state.epoch, failure = "The X8 did not respond to $CONNECT_TRIES tries."))
        }
    }

    private fun endConnection(reason: String) {
        if (up || state.phase != Phase.IDLE) radio.close()
        up = false
        opening = null
        watching = null
        commandRun += 1
        cancelCommandTimer?.invoke()
        cancelCommandTimer = null
        batFirmware = false
        locationPacket = null
        writing?.done?.invoke("The connection to the X8 ended.")
        writing = null
        writes.toList().forEach {
            it.cancelWait?.invoke()
            it.done("The connection to the X8 ended.")
        }
        writes.clear()
        reader.reset()
        txCredits = 0
        rxCredits = 0
        streamBits = 0
    }

    /** The radio is connected and both notifications are on. */
    fun radioUp() {
        noTimer()
        up = true
        heard = false
        txCredits = 0
        rxCredits = FIRST_GRANT
        events.log("Connected, asking for credits")
        writes.addLast(Write(true, byteArrayOf(FIRST_GRANT.toByte())) {})
        pump()
        /* An X8 sends its status twice a second without being asked, and its adapter
           answers the first grant with credits. */
        timer(FIRST_NOTIFICATION_MS) {
            if (!heard) radioDown("the X8 sent nothing in ${FIRST_NOTIFICATION_MS} ms")
        }
        askStatus()
    }

    /* The first packet of a connection: a status request in a write of its own, because a
       locked X8 reads only the first packet of a write. */
    private fun askStatus() {
        ask(Packets.batStatus(), Packets.BAT_STATUS, sendFailed = { radioDown(it) }) { reply ->
            batFirmware = reply != null && !Packets.isRefusal(reply)
            when {
                reply == null -> ready(Lock.UNKNOWN, "The X8 did not answer the status request")
                Packets.isRefusal(reply) -> ready(Lock.OPEN, "This firmware has no Remote code lock")
                Packets.u8(reply, 8) and 2 == 0 -> ready(Lock.OPEN, "Not locked")
                else -> unlock(1)
            }
        }
    }

    private fun unlock(attempt: Int) {
        val address = state.address ?: return
        val code = codeFor(address) ?: return ready(Lock.NEEDS_CODE, "Locked, and the page holds no Remote code for this X8")
        /* Never the same second twice: the X8 refuses a time that is not later. */
        lastUnlockTime = maxOf(clock.wallMs() / 1000, lastUnlockTime + 1)
        ask(Packets.batUnlock(code, lastUnlockTime, clock.utcOffsetMinutes()), Packets.BAT_UNLOCK, sendFailed = { radioDown(it) }) { reply ->
            when {
                reply == null -> ready(Lock.UNKNOWN, "The X8 did not answer the unlock")
                Packets.isRefusal(reply) -> ready(Lock.OPEN, "The X8 refused the unlock packet")
                else -> when (Packets.u8(reply, 6)) {
                    Packets.UNLOCK_UNLOCKED -> ready(Lock.OPEN, "Unlocked with the Remote code")
                    Packets.UNLOCK_NO_CODE_NEEDED -> ready(Lock.OPEN, "No Remote code needed")
                    Packets.UNLOCK_TIME_NOT_LATER ->
                        if (attempt < 2) timer(1000) { unlock(attempt + 1) }
                        else ready(Lock.UNKNOWN, "The X8 refused the unlock's time twice")
                    /* A wrong code is not sent again: the X8 answers none for 1 s after it. */
                    else -> ready(Lock.WRONG_CODE, "The X8 refused the Remote code")
                }
            }
        }
    }

    /* Sends one packet in a write of its own and gives `then` the X8's answer to setting
       `number`, or null after REPLY_WAIT_MS. */
    private fun ask(packet: ByteArray, number: Int, sendFailed: (String) -> Unit, then: (ByteArray?) -> Unit) {
        enqueueFifo(listOf(packet)) { error ->
            if (error != null) {
                if (up) sendFailed(error)
                return@enqueueFifo
            }
            opening = { reply ->
                if (Packets.settingNumber(reply) == number) {
                    opening = null
                    noTimer()
                    then(reply)
                    true
                } else false
            }
            timer(REPLY_WAIT_MS) {
                opening = null
                then(null)
            }
        }
    }

    private fun ready(lock: Lock, note: String) {
        events.log(note)
        wasReady = true
        step = 0
        set(state.copy(phase = Phase.READY, lock = lock, epoch = state.epoch + 1, failure = null, command = null))
    }

    /* Record and Stop from the notification, done as the page's Record and Stop buttons do
       them (command() in x8_bt_tab.js):
       - On bat firmware: a status request for the count of results, the location the page
         last sent, the command with the time now, then status requests every
         RESULT_POLL_MS until the count changes. Stop in standby is the X8's HOME button,
         because the bat firmware's stop answers "already stopped" there.
       - On other firmware: the X8's REC or HOME button.
       The answers are watched as they pass to the page, and are not taken from it. */

    fun record() = command(true)
    fun stopRecording() = command(false)

    private fun command(start: Boolean) {
        if (state.phase != Phase.READY || state.lock != Lock.OPEN || state.command?.fault == null && state.command != null) return
        events.log(if (start) "Record, from the notification" else "Stop, from the notification")
        commandRun += 1
        val run = commandRun
        cancelCommandTimer?.invoke()
        set(state.copy(command = Command(start)))
        val button = when {
            !batFirmware -> if (start) Packets.BUTTON_REC else Packets.BUTTON_HOME
            !start && state.recorder == Recorder.STANDBY -> Packets.BUTTON_HOME
            else -> null
        }
        if (button != null) {
            enqueueFifo(listOf(Packets.pressButton(button))) { error ->
                if (run == commandRun) finishCommand(start, if (error == null) null else CommandFault.NOT_SENT)
            }
            return
        }
        commandStep(run, start, Packets.batStatus(), Packets.BAT_STATUS) { before ->
            if (before == null || Packets.isRefusal(before)) return@commandStep finishCommand(start, CommandFault.NO_ANSWER)
            val count = Packets.u8(before, 11)
            locationPacket?.let { enqueueFifo(listOf(it)) {} }
            val packet = Packets.batCommand(
                if (start) Packets.COMMAND_START else Packets.COMMAND_STOP, if (start) startArgument else 0,
                (clock.wallMs() + 500) / 1000, clock.utcOffsetMinutes()
            )
            commandStep(run, start, packet, Packets.BAT_COMMAND) { reply ->
                when {
                    reply == null -> finishCommand(start, CommandFault.NO_ANSWER)
                    Packets.isRefusal(reply) -> finishCommand(start, CommandFault.UNKNOWN_COMMAND)
                    Packets.u8(reply, 6) != 1 -> finishCommand(start, CommandFault.NOT_OPEN)
                    else -> pollResult(run, start, count, RESULT_POLLS)
                }
            }
        }
    }

    private fun commandTimer(run: Int, ms: Long, then: () -> Unit) {
        cancelCommandTimer?.invoke()
        cancelCommandTimer = clock.after(ms) { if (run == commandRun) then() }
    }

    /* Sends one packet and gives `then` the X8's answer to setting `number`, or null. */
    private fun commandStep(run: Int, start: Boolean, packet: ByteArray, number: Int, then: (ByteArray?) -> Unit) {
        enqueueFifo(listOf(packet)) { error ->
            if (run != commandRun) return@enqueueFifo
            if (error != null) return@enqueueFifo finishCommand(start, CommandFault.NOT_SENT)
            watching = { reply ->
                if (Packets.settingNumber(reply) == number && (Packets.u8(reply, 3) == Packets.KIND_FROM_X8 || Packets.isRefusal(reply))) {
                    watching = null
                    cancelCommandTimer?.invoke()
                    then(reply)
                }
            }
            commandTimer(run, REPLY_WAIT_MS) {
                watching = null
                then(null)
            }
        }
    }

    private fun pollResult(run: Int, start: Boolean, countBefore: Int, pollsLeft: Int) {
        if (pollsLeft == 0) return finishCommand(start, CommandFault.NO_ANSWER)
        commandTimer(run, RESULT_POLL_MS) {
            commandStep(run, start, Packets.batStatus(), Packets.BAT_STATUS) { status ->
                if (status == null || Packets.isRefusal(status) || Packets.u8(status, 11) == countBefore) {
                    pollResult(run, start, countBefore, pollsLeft - 1)
                } else {
                    finishCommand(start, when (Packets.u8(status, 10)) {
                        Packets.RESULT_GUIDE_ON -> CommandFault.GUIDE_ON
                        Packets.RESULT_SETTINGS_OPEN -> CommandFault.SETTINGS_OPEN
                        Packets.RESULT_NO_RESPONSE -> CommandFault.NO_RESPONSE
                        Packets.RESULT_UNKNOWN_COMMAND -> CommandFault.UNKNOWN_COMMAND
                        /* Started, stopped, or already so. */
                        else -> null
                    })
                }
            }
        }
    }

    private fun finishCommand(start: Boolean, fault: CommandFault?) {
        commandRun += 1
        val run = commandRun
        watching = null
        cancelCommandTimer?.invoke()
        cancelCommandTimer = null
        events.log((if (start) "Record" else "Stop") + (fault?.let { " failed: $it" } ?: " done"))
        if (state.phase != Phase.READY) return
        set(state.copy(command = fault?.let { Command(start, it) }))
        if (fault != null) commandTimer(run, COMMAND_FAULT_MS) { set(state.copy(command = null)) }
    }

    companion object {
        /* The serial port service's flow control, with the numbers TASCAM's app uses. */
        const val FIRST_GRANT = 0xfe
        const val LATER_GRANT = 0x7f
        const val CREDIT_WAIT_MS = 5000L
        const val FIRST_NOTIFICATION_MS = 2500L
        const val REPLY_WAIT_MS = 2000L
        const val CONNECT_TRIES = 3
        const val DIRECT_WAIT_MS = 15000L
        const val DIRECT_STEPS = 3
        const val RECONNECT_GAP_MS = 1500L
        const val AUTO_WAIT_MS = 120000L
        const val AUTO_WAIT_MAX_MS = 600000L
        const val RESULT_POLL_MS = 500L
        /* Starting a take can need 5 s. */
        const val RESULT_POLLS = 16
        const val COMMAND_FAULT_MS = 60000L
    }
}
