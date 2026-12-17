package com.fnmusic.tv

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 「车机模式(测试)」开关。设备级持久化，不随账号 namespace 变化。
 * 打开后强制应用车机布局放大 + 滑动导航，方便在平板/手机上测试车机交互。
 */
internal class CarModePreferences(context: Context) {
    private val preferences = context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
    private val _enabled = MutableStateFlow(preferences.getBoolean(KEY_ENABLED, false))
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    fun setEnabled(value: Boolean) {
        preferences.edit { putBoolean(KEY_ENABLED, value) }
        _enabled.value = value
    }

    private companion object {
        const val FILE_NAME = "device_car_mode_preferences"
        const val KEY_ENABLED = "enabled"
    }
}
