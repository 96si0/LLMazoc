package com.mobilellm.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import com.mobilellm.core.DeviceState
import com.mobilellm.core.LoadLevel
import com.mobilellm.core.LoadPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** 発熱、電池、省電力を観測して、負荷の段階を知らせる。[active] の間だけ10秒ごとに読む。 */
class DeviceMonitor(private val context: Context, scope: CoroutineScope, active: StateFlow<Boolean>) {
    val load = MutableStateFlow(LoadLevel.Normal)
    @Volatile var last = DeviceState(null)
        private set
    private val power = context.getSystemService(PowerManager::class.java)

    init {
        // 危険な温度の知らせは、10秒を待たずに受け取る
        power.addThermalStatusListener { update(last.copy(severe = it >= PowerManager.THERMAL_STATUS_SEVERE)) }
        scope.launch { active.collectLatest { if (it) while (true) { update(read()); delay(INTERVAL) } } }
    }

    private fun update(s: DeviceState) {
        last = s
        load.value = LoadPolicy.next(load.value, s)
    }

    private fun read(): DeviceState {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        return DeviceState(
            headroom = power.getThermalHeadroom(0).takeIf { !it.isNaN() } ?: last.headroom,
            severe = power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE,
            powerSave = power.isPowerSaveMode,
            batteryPercent = if (level < 0) 100 else level * 100 / scale,
            charging = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0,
        )
    }

    private companion object { const val INTERVAL = 10_000L }
}
