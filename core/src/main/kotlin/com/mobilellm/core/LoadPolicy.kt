package com.mobilellm.core

/** 端末の状態の観測値。[headroom] は 1.0 で強い制限がかかる目安。読めなければ null。 */
data class DeviceState(
    val headroom: Float?,
    val severe: Boolean = false,
    val powerSave: Boolean = false,
    val batteryPercent: Int = 100,
    val charging: Boolean = false,
)

object LoadPolicy {
    /** 負荷の段階を決める（設計書 5.7）。境目で行き来しないよう、戻るときは入るときより低い値を求める。 */
    fun next(current: LoadLevel, s: DeviceState): LoadLevel {
        val h = s.headroom ?: 0f
        fun over(enter: Float, held: Boolean) = h >= if (held) enter - 0.05f else enter
        return when {
            s.severe -> LoadLevel.Stop
            over(0.95f, current >= LoadLevel.Pause) || (s.batteryPercent < 15 && !s.charging) -> LoadLevel.Pause
            over(0.85f, current >= LoadLevel.Reduced) || s.powerSave -> LoadLevel.Reduced
            else -> LoadLevel.Normal
        }
    }
}
