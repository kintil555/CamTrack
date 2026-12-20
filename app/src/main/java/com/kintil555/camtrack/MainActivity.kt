package com.kintil555.camtrack

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.kintil555.camtrack.ui.CamTrackApp
import com.kintil555.camtrack.ui.CamTrackTheme
import com.kintil555.camtrack.ui.CamTrackViewModel

class MainActivity : ComponentActivity() {
    private val vm: CamTrackViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CamTrackTheme {
                CamTrackApp(vm)
            }
        }
    }
}
