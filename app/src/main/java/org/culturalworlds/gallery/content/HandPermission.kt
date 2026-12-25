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

/** The visitor is asked only after choosing something that needs the hands. */
internal object HandPermission {
    /** Null while the question is open. */
    var granted by mutableStateOf<Boolean?>(null)

    fun has(context: Context) = context.checkSelfPermission(HAND) == PackageManager.PERMISSION_GRANTED

    fun ask(context: Context) {
        granted = if (has(context)) true else null
        if (granted != true) try {
            context.startActivity(Intent(context, HandPermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            granted = false
        }
    }
}

// Spatial attachments may have a non-Activity context, so the question needs its own.
class HandPermissionActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (state == null) requestPermissions(arrayOf(HAND), 9)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, names, results)
        HandPermission.granted = HandPermission.has(this)
        finish()
    }

    override fun onDestroy() {
        if (isFinishing && HandPermission.granted == null) HandPermission.granted = false
        super.onDestroy()
    }
}
