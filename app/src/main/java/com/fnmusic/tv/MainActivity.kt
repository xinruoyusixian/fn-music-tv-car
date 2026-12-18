package com.fnmusic.tv

import android.content.res.Configuration
import android.os.Bundle
import android.util.DisplayMetrics
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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

    // manifest 声明了 configChanges(screenSize/orientation/uiMode...)，切屏/系统栏变化时
    // Activity 不重建、只回调 onConfigurationChanged。故 scale 与是否车机都不能是 onCreate 的
    // 一次性 val：这里用可观察状态，配置变化时重算，Compose 读取后自动重组，
    // 避免切屏后 scale 停留在旧值导致内容放大、底部按钮溢出屏幕。
    private var carScaleState = mutableFloatStateOf(1f)
    private var isCarState = mutableStateOf(false)

    /**
     * 按当前物理屏幕计算车机布局参数并打印诊断日志。
     * 车机三屏布局以 1920x720 / density 1.0 为设计基准，其他横屏按
     * min(宽/1920, 高/720) 等比缩放。必须用 getRealMetrics 拿物理全屏尺寸：
     * enableEdgeToEdge 后 getMetrics 会扣掉系统装饰区（1920x720 只报 1920x608），
     * 据此算出的 scale=0.84 会让字体缩小、进度条与按钮错位。getRealMetrics（API 17+）始终返回物理尺寸。
     */
    private fun recomputeCarLayout() {
        val metrics = DisplayMetrics().also { @Suppress("DEPRECATION") windowManager.defaultDisplay.getRealMetrics(it) }
        val availMetrics = DisplayMetrics().also { @Suppress("DEPRECATION") windowManager.defaultDisplay.getMetrics(it) }
        val densityRaw = metrics.density
        val widthPx = max(metrics.widthPixels, metrics.heightPixels)
        val heightPx = minOf(metrics.widthPixels, metrics.heightPixels)
        val aspect = widthPx.toFloat() / max(1, heightPx)
        val detected = densityRaw <= 1.15f && widthPx >= 1600 && aspect >= 1.8f
        val widthScale = widthPx / 1920f
        val heightScale = heightPx / 720f
        val autoCarScale = minOf(widthScale, heightScale).coerceIn(0.6f, 2.0f)
        val carScale = runCatching { System.getProperty("fnmusic.car.scale")?.toFloatOrNull() }.getOrNull()
            ?.coerceIn(0.6f, 2.0f) ?: autoCarScale
        // currentWindowMetrics 是 API 30 才有；车机 Android 9(API 28) 调用会 NoSuchMethodError 闪退。
        val winBoundsText = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val b = windowManager.currentWindowMetrics.bounds
            "${b.width()}x${b.height()}"
        } else {
            "n/a(api${android.os.Build.VERSION.SDK_INT})"
        }
        android.util.Log.i(
            "FNDEBUG",
            "carLayout: detected=$detected density=$densityRaw " +
                "real=${metrics.widthPixels}x${metrics.heightPixels} " +
                "avail=${availMetrics.widthPixels}x${availMetrics.heightPixels} " +
                "winBounds=$winBoundsText " +
                "aspect=$aspect scale=$carScale",
        )
        carScaleState.floatValue = carScale
        isCarState.value = detected
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = appContainer
        recomputeCarLayout()
        setContent {
            // [CAR MODE] 设置页「车机模式(测试)」开关可强制进入车机布局，方便在平板上验证。
            val carModeForced by container.carModePreferences.enabled.collectAsStateWithLifecycle()
            val scale by carScaleState
            val isCarDetected by isCarState
            val effectiveIsCar = isCarDetected || carModeForced
            val base = LocalDensity.current
            val contentDensity = if (effectiveIsCar) {
                Density(density = scale, fontScale = scale)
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

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 切屏/系统栏变化后重算布局参数（Activity 不重建），Compose 读取 state 自动重组。
        recomputeCarLayout()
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
        super.onStop()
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
