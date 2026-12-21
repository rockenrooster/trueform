package dev.trueform.player.system

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import androidx.media3.common.util.UnstableApi
import dev.trueform.player.MainActivity
import dev.trueform.player.R

/**
 * A long press on TrueForm's icon: shuffle everything, play what has a thumbs up, search. Made in code, not in XML: an XML
 * shortcut names its package, and the test builds have another one.
 */
@UnstableApi
object Shortcuts {
    const val SHUFFLE_ALL = "dev.trueform.player.SHUFFLE_ALL"
    const val THUMBS_UP = "dev.trueform.player.THUMBS_UP"
    const val SEARCH = "dev.trueform.player.SEARCH"

    /** Off the main thread. */
    fun publish(context: Context) {
        fun make(action: String, label: String, icon: Int) = ShortcutInfo.Builder(context, action.substringAfterLast('.').lowercase())
            .setShortLabel(label).setIcon(Icon.createWithResource(context, icon))
            .setIntent(Intent(context, MainActivity::class.java).setAction(action))
            .build()
        val want = listOf(make(SHUFFLE_ALL, "Shuffle all", R.drawable.ic_shortcut_shuffle),
            make(THUMBS_UP, "Thumbs up", R.drawable.ic_shortcut_thumb_up), make(SEARCH, "Search", R.drawable.ic_shortcut_search))
        val sm = context.getSystemService(ShortcutManager::class.java) ?: return
        if (sm.dynamicShortcuts.map { it.id }.toSet() != want.map { it.id }.toSet()) sm.setDynamicShortcuts(want)
    }
}
