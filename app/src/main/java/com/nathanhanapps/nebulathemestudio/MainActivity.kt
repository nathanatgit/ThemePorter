package com.nathanhanapps.nebulathemestudio

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.nathanhanapps.nebulaThemePorter.CrashLog
import com.nathanhanapps.nebulathemestudio.ui.GlassViewModel
import com.nathanhanapps.nebulathemestudio.ui.IconsViewModel
import com.nathanhanapps.nebulathemestudio.ui.StudioApp
import com.nathanhanapps.nebulathemestudio.ui.StudioTheme

class MainActivity : ComponentActivity() {
    private val glassViewModel: GlassViewModel by viewModels()
    private val iconsViewModel: IconsViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        CrashLog.install(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) glassViewModel.handleLaunchIntent(intent)
        setContent {
            StudioTheme {
                StudioApp(glassViewModel = glassViewModel, iconsViewModel = iconsViewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        glassViewModel.handleLaunchIntent(intent)
    }
}
