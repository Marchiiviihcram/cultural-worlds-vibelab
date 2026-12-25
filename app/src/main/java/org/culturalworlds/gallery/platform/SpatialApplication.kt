package org.culturalworlds.gallery.platform

import android.app.Application
import com.pico.spatial.ui.foundation.dsl.launch
import org.culturalworlds.gallery.mainApp

class SpatialApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        launch(::mainApp)
    }
}
