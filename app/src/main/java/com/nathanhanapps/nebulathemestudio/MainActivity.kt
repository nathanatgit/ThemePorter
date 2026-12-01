package com.nathanhanapps.nebulathemestudio

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.nathanhanapps.nebulaThemePorter.CrashLog
import com.nathanhanapps.nebulaThemePorter.ui.PorterViewModel
import com.nathanhanapps.nebulathemestudio.ui.GlassViewModel
import com.nathanhanapps.nebulathemestudio.ui.StudioApp
import com.nathanhanapps.nebulathemestudio.ui.StudioTheme

class MainActivity : ComponentActivity() {
    private val porterViewModel: PorterViewModel by viewModels()
    private val glassViewModel: GlassViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        CrashLog.install(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        porterViewModel.glassConfigProvider = { glassViewModel.exportJson() }
        porterViewModel.onRestorePairedGlass = { raw -> glassViewModel.importJson(raw) }
        if (savedInstanceState == null) {
            glassViewModel.handleLaunchIntent(intent)
        }

        setContent {
            StudioTheme {
                StudioApp(
                    porterViewModel = porterViewModel,
                    glassViewModel = glassViewModel,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        glassViewModel.handleLaunchIntent(intent)
    }
}
