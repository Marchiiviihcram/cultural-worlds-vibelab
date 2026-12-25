package org.culturalworlds.gallery.content

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

private const val HAND = "com.picovr.permission.HAND_TRACKING"
private const val EYES = "com.picovr.permission.EYE_TRACKING"
private const val NAMES = "names"

/** The visitor is asked only after choosing something that needs the hands or the eyes. */
internal object HandPermission {
    /** Whether the hands may be used. Null while the question is open. */
    var granted by mutableStateOf<Boolean?>(null)
    /** Whether the application may know where the visitor looks. Without it the head aims. */
    var eyes by mutableStateOf(false)

    private fun Context.may(name: String) = checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED

    fun has(context: Context) = context.may(HAND)

    /** Looks up what is allowed, and returns whether the eyes are. */
    fun look(context: Context): Boolean {
        eyes = context.may(EYES)
        return eyes
    }

    /** Asks for what is missing, for the eyes only [withEyes]. */
    fun ask(context: Context, withEyes: Boolean) {
        look(context)
        granted = if (has(context)) true else null
        val names = listOfNotNull(HAND.takeIf { granted != true }, EYES.takeIf { withEyes && !eyes })
        if (names.isNotEmpty()) try {
            context.startActivity(
                Intent(context, HandPermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(NAMES, names.toTypedArray())
            )
        } catch (_: Exception) {
            if (granted != true) granted = false
        }
    }
}

// Spatial attachments may have a non-Activity context, so the question needs its own.
class HandPermissionActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (state == null) requestPermissions(intent.getStringArrayExtra(NAMES) ?: arrayOf(HAND), 9)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, names, results)
        HandPermission.granted = HandPermission.has(this)
        HandPermission.look(this)
        finish()
    }

    override fun onDestroy() {
        if (isFinishing && HandPermission.granted == null) HandPermission.granted = false
        super.onDestroy()
    }
}
