package com.alse.nerdminer

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.alse.nerdminer.ui.NerdMinerApp
import com.alse.nerdminer.ui.NerdMinerTheme
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private lateinit var ble: BleClient

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ble = BleClient(applicationContext)
        // Havuz API'sine ilk erişimi başlangıçta dene (logcat: PoolApi)
        MainScope().launch {
            try {
                val client = PoolApi.fetchWorkers(
                    "bc1qqzv96u7mlps8ys6ungluvxwljgxl589yy420wk",
                )
                android.util.Log.i(
                    "PoolApi",
                    "ön test OK: adres=${client.address} çalışan cihaz=${client.workersCount}",
                )
            } catch (e: Exception) {
                android.util.Log.e(
                    "PoolApi",
                    "ön test başarısız: ${e.javaClass.simpleName}: ${e.message}",
                    e,
                )
            }
        }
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
