package com.oversample.x8remote.link

/* Record and Stop from the notification, done as the page's Record and Stop buttons do
   them (command() in x8_bt_tab.js):
   - On bat firmware: a status request for the count of results, the location the page
     last sent, the command with the time now, then status requests every
     RESULT_POLL_MS until the count changes. Stop in standby is the X8's HOME button,
     because the bat firmware's stop answers "already stopped" there.
   - On other firmware: the X8's REC or HOME button.
   The answers are watched as they pass to the page, and are not taken from it.

   LinkCore owns the connection and the state. This class is given:
   - `state` to read the phase, the lock, the recorder and the command under way,
   - `show` to put a command, its failure or null in the state,
   - `write` to send one packet in a write of its own.
   LinkCore passes it each packet the page sends (pageSent) and each packet from the X8
   (fromX8), and tells it when a connection ends. */
internal class TakeCommands(
    private val clock: Clock,
    private val log: (String) -> Unit,
    private val state: () -> LinkState,
    private val show: (Command?) -> Unit,
    private val write: (ByteArray, (String?) -> Unit) -> Unit
) {
    /** The X8 answered the bat status request after this connect. */
    var batFirmware = false
    private var locationPacket: ByteArray? = null
    private var startArgument = 0
    private var watching: ((ByteArray) -> Unit)? = null
    private var cancelCommandTimer: (() -> Unit)? = null
    private var commandRun = 0

    /** What the page last sent with a command goes with the notification's too: the
        location, and whether the headphones are muted for the take. */
    fun pageSent(packet: ByteArray) {
        if (Packets.u8(packet, 3) != Packets.KIND_SET) return
        when (Packets.settingNumber(packet)) {
            Packets.BAT_LOCATION -> locationPacket = packet.copyOf()
            Packets.BAT_COMMAND -> if (Packets.u8(packet, 12) == Packets.COMMAND_START) startArgument = Packets.u8(packet, 13)
        }
    }

    fun fromX8(packet: ByteArray) {
        watching?.invoke(packet)
    }

    fun connectionEnded() {
        watching = null
        commandRun += 1
        cancelCommandTimer?.invoke()
        cancelCommandTimer = null
        batFirmware = false
        locationPacket = null
    }

    fun record() = command(true)
    fun stop() = command(false)

    private fun command(start: Boolean) {
        if (state().phase != Phase.READY || state().lock != Lock.OPEN || state().command?.fault == null && state().command != null) return
        log(if (start) "Record, from the notification" else "Stop, from the notification")
        commandRun += 1
        val run = commandRun
        cancelCommandTimer?.invoke()
        show(Command(start))
        val button = when {
            !batFirmware -> if (start) Packets.BUTTON_REC else Packets.BUTTON_HOME
            !start && state().recorder == Recorder.STANDBY -> Packets.BUTTON_HOME
            else -> null
        }
        if (button != null) {
            write(Packets.pressButton(button)) { error ->
                if (run == commandRun) finishCommand(start, if (error == null) null else CommandFault.NOT_SENT)
            }
            return
        }
        commandStep(run, start, Packets.batStatus(), Packets.BAT_STATUS) { before ->
            if (before == null || Packets.isRefusal(before)) return@commandStep finishCommand(start, CommandFault.NO_ANSWER)
            val count = Packets.u8(before, 11)
            locationPacket?.let { write(it) {} }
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
        write(packet) { error ->
            if (run != commandRun) return@write
            if (error != null) return@write finishCommand(start, CommandFault.NOT_SENT)
            watching = { reply ->
                if (Packets.settingNumber(reply) == number && (Packets.u8(reply, 3) == Packets.KIND_FROM_X8 || Packets.isRefusal(reply))) {
                    watching = null
                    cancelCommandTimer?.invoke()
                    then(reply)
                }
            }
            commandTimer(run, LinkCore.REPLY_WAIT_MS) {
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
        log((if (start) "Record" else "Stop") + (fault?.let { " failed: $it" } ?: " done"))
        if (state().phase != Phase.READY) return
        show(fault?.let { Command(start, it) })
        if (fault != null) commandTimer(run, COMMAND_FAULT_MS) { show(null) }
    }

    companion object {
        const val RESULT_POLL_MS = 500L
        /* Starting a take can need 5 s. */
        const val RESULT_POLLS = 16
        const val COMMAND_FAULT_MS = 60000L
    }
}
