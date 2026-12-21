package dev.trueform.player.cast

import kotlin.math.roundToInt

/**
 * The receiver's volume as the phone shows and changes it (docs/plan/07-chromecast.md T4). Media3 takes a step from the
 * level the receiver reported last, and reports come late: after five quick presses down the report of the first one
 * arrives, and the sixth press turns the TV up again. Here a step counts from what was asked for last, one request is on
 * its way at a time (a held key does not queue up on a slow TV), and the receiver's reports count again once it has been
 * quiet for [QUIET_MS]. Levels are 0..1 for the receiver and 0..[STEPS] for Android. Main thread.
 */
class CastVolume(private val after: (Runnable, Long) -> Unit, private val cancel: (Runnable) -> Unit) {
    /** [level] may have changed: the media session passes it on. */
    var onChange: () -> Unit = {}
    private var send: ((Double) -> Unit)? = null   // null: no receiver
    private var reported = 0.0
    private var wanted: Double? = null             // asked for, the receiver may still be on its way; null: its report counts
    private var sent = 0.0
    private var waiting = false                    // for the report of [sent]

    private val tell = Runnable { onChange() }
    private val goOn = Runnable { waiting = false; push() }
    private val settle = Runnable { wanted = null; sent = reported; onChange() }

    /** What Android shows; null without a receiver (the phone's own volume counts). */
    val level: Int? get() = if (send == null) null else ((wanted ?: reported) * STEPS).roundToInt()

    fun attach(level: Double, send: (Double) -> Unit) {
        detach()
        reported = level
        sent = level
        this.send = send
        onChange()
    }

    fun detach() {
        send = null
        wanted = null
        waiting = false
        cancel(tell); cancel(goOn); cancel(settle)
    }

    /**
     * One press up (1) or down (-1), counted from the exact level: a receiver with other steps than ours moves too.
     * False without a receiver.
     */
    fun step(by: Int): Boolean = ask((wanted ?: reported) + by.toDouble() / STEPS)

    /** Android's volume slider. False without a receiver. */
    fun set(level: Int): Boolean = ask(level.toDouble() / STEPS)

    private fun ask(v: Double): Boolean {
        if (send == null) return false
        wanted = (v.coerceIn(0.0, 1.0) * 1000).roundToInt() / 1000.0
        hold()
        push()
        onChange()
        return true
    }

    /** The receiver says how loud it is: what we asked for, something older, or its own remote control. */
    fun report(level: Double) {
        reported = level
        waiting = false
        if (wanted == null) sent = level else { hold(); push() }
        cancel(tell)
        after(tell, 0)   // after Media3's listener, which hands every report to the session as it is
    }

    private fun hold() {
        cancel(settle)
        after(settle, QUIET_MS)
    }

    private fun push() {
        val v = wanted ?: return
        if (waiting || v == sent) return
        sent = v
        waiting = true
        cancel(goOn)
        after(goOn, PATIENCE_MS)   // no report comes when the receiver was at that level already
        send?.invoke(v)
    }

    companion object {
        /** Media3's scale for a receiver ([androidx.media3.cast.RemoteCastPlayer]): 5 % a step. */
        const val STEPS = 20
        const val QUIET_MS = 3000L
        const val PATIENCE_MS = 1000L
    }
}
