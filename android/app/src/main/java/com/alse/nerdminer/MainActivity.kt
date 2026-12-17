package com.alse.nerdminer

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.alse.nerdminer.ui.NerdMinerApp
import com.alse.nerdminer.ui.NerdMinerTheme

class MainActivity : ComponentActivity() {
    private lateinit var ble: BleClient

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ble = BleClient(applicationContext)
        setContent {
            NerdMinerTheme {
                NerdMinerApp(ble)
            }
        }
    }

    override fun onDestroy() {
        ble.close()
        super.onDestroy()
    }
}
