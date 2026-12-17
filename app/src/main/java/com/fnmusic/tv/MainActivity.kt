package com.fnmusic.tv

import android.os.Bundle
import android.util.DisplayMetrics
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.fnmusic.tv.ui.FnMusicApp
import com.fnmusic.tv.update.UpdateEffect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.max

class MainActivity : ComponentActivity() {
    private var isExiting = false
    private val appContainer: AppContainer get() = (application as TvMusicApplication).container

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = appContainer
        // [CAR LAYOUT] 车机三屏布局以 1920x720 / density 1.0 为设计基准。
        // 其他车机横屏按 min(宽度/1920, 高度/720) 动态缩放，保证比例一致且不会溢出。
        // 平板/手机不走这套换算；设置里的车机模式开关可强制预览。
        val metrics = DisplayMetrics().also { @Suppress("DEPRECATION") windowManager.defaultDisplay.getMetrics(it) }
        val densityRaw = metrics.density
        val widthPx = max(metrics.widthPixels, metrics.heightPixels)
        val heightPx = minOf(metrics.widthPixels, metrics.heightPixels)
        val aspect = widthPx.toFloat() / max(1, heightPx)
        val isCarDetected = densityRaw <= 1.15f && widthPx >= 1600 && aspect >= 1.8f
        val widthScale = widthPx / 1920f
        val heightScale = heightPx / 720f
        val autoCarScale = minOf(widthScale, heightScale).coerceIn(0.6f, 2.0f)
        val carScale = runCatching { System.getProperty("fnmusic.car.scale")?.toFloatOrNull() }.getOrNull()
            ?.coerceIn(0.6f, 2.0f) ?: autoCarScale
        android.util.Log.d(
            "FNDEBUG",
            "carLayout: detected=$isCarDetected density=$densityRaw ${metrics.widthPixels}x${metrics.heightPixels} aspect=$aspect scale=$carScale",
        )
        setContent {
            // [CAR MODE] 设置页「车机模式(测试)」开关可强制进入车机布局，方便在平板上验证。
            val carModeForced by container.carModePreferences.enabled.collectAsStateWithLifecycle()
            val effectiveIsCar = isCarDetected || carModeForced
            val base = LocalDensity.current
            val contentDensity = if (effectiveIsCar) {
                // 车机密度直接由屏幕尺寸决定，1920x720 时等于 1.0；其他宽屏等比缩放。
                Density(density = carScale, fontScale = carScale)
            } else base
            CompositionLocalProvider(
                LocalDensity provides contentDensity,
                com.fnmusic.tv.ui.LocalIsCarDevice provides effectiveIsCar,
            ) {
                FnMusicApp(container) { exitApplication(container) }
            }
        }
        lifecycleScope.launch {
            container.updateCoordinator.effects.collectLatest { effect ->
                when (effect) {
                    is UpdateEffect.LaunchIntent -> runCatching { startActivity(effect.intent) }
                        .onFailure { container.updateCoordinator.handleIntentLaunchFailure() }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        appContainer.updateCoordinator.onForeground()
    }

    override fun onResume() {
        super.onResume()
        appContainer.updateCoordinator.onResumeFromSystem()
    }

    override fun onStop() {
        appContainer.updateCoordinator.onBackground(isChangingConfigurations)
        super.onStop()
    }

    private fun exitApplication(container: AppContainer) {
        if (isExiting) return
        isExiting = true
        lifecycleScope.launch {
            try {
                container.shutdownForExit()
            } finally {
                finishAndRemoveTask()
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }
}
