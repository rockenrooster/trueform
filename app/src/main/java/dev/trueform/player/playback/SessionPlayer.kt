package dev.trueform.player.playback

import androidx.media3.common.FlagSet
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import dev.trueform.player.cast.CastVolume
import java.util.concurrent.CopyOnWriteArraySet

/**
 * The player the media session sees (docs/plan/02-playback-engine.md T5): shuffle and repeat are the logical
 * queue's, so Bluetooth, cars and the notification show and change the real state. "Previous" follows its setting there too
 * ([restarts]: back to the start of a song past 3 s). While casting, the volume keys and Android's volume slider go through
 * [castVolume]. Everything else forwards.
 */
class SessionPlayer(player: Player, private val queue: QueueController, private val castVolume: CastVolume?,
                    private val restarts: () -> Boolean) : ForwardingPlayer(player) {
    private val listeners = CopyOnWriteArraySet<Player.Listener>()

    init {
        queue.onShuffleChanged = { on -> tell(Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED) { it.onShuffleModeEnabledChanged(on) } }
        castVolume?.onChange = { tell(Player.EVENT_DEVICE_VOLUME_CHANGED) { it.onDeviceVolumeChanged(getDeviceVolume(), isDeviceMuted) } }
    }

    /** A change the player below knows nothing about. */
    private fun tell(event: Int, change: (Player.Listener) -> Unit) {
        val events = Player.Events(FlagSet.Builder().add(event).build())
        for (l in listeners) {
            change(l)
            l.onEvents(this, events)
        }
    }

    override fun addListener(listener: Player.Listener) {
        super.addListener(listener)
        listeners += listener
    }

    override fun removeListener(listener: Player.Listener) {
        super.removeListener(listener)
        listeners -= listener
    }

    override fun seekToPrevious() = if (restarts()) super.seekToPrevious() else seekToPreviousMediaItem()

    override fun getShuffleModeEnabled() = queue.state.value.shuffle
    override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) = queue.setShuffle(shuffleModeEnabled)
    override fun setRepeatMode(repeatMode: Int) = queue.setRepeat(
        when (repeatMode) { Player.REPEAT_MODE_ONE -> Repeat.ONE; Player.REPEAT_MODE_ALL -> Repeat.ALL; else -> Repeat.OFF })

    override fun getDeviceVolume(): Int = castVolume?.level ?: super.getDeviceVolume()
    override fun setDeviceVolume(volume: Int, flags: Int) { if (castVolume?.set(volume) != true) super.setDeviceVolume(volume, flags) }
    override fun increaseDeviceVolume(flags: Int) { if (castVolume?.step(1) != true) super.increaseDeviceVolume(flags) }
    override fun decreaseDeviceVolume(flags: Int) { if (castVolume?.step(-1) != true) super.decreaseDeviceVolume(flags) }
    @Deprecated("Deprecated in Java") override fun setDeviceVolume(volume: Int) = setDeviceVolume(volume, 0)
    @Deprecated("Deprecated in Java") override fun increaseDeviceVolume() = increaseDeviceVolume(0)
    @Deprecated("Deprecated in Java") override fun decreaseDeviceVolume() = decreaseDeviceVolume(0)

    override fun getAvailableCommands(): Player.Commands =
        super.getAvailableCommands().buildUpon().add(Player.COMMAND_SET_SHUFFLE_MODE).add(Player.COMMAND_SET_REPEAT_MODE).build()

    override fun isCommandAvailable(command: Int) =
        command == Player.COMMAND_SET_SHUFFLE_MODE || command == Player.COMMAND_SET_REPEAT_MODE || super.isCommandAvailable(command)
}
