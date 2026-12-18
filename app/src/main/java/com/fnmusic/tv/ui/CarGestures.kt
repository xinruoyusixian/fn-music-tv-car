package com.fnmusic.tv.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/**
 * 车机左侧原生系统工具栏安全留白。
 * 依据 GwmVehicleApiKit/docs/HMI-DESIGN-SPEC.md：左侧 64dp 系统工具栏避让区 + 16dp 内容边距 = 80dp。
 * 用于"全部歌曲 / 我的 / 设置"等内容页，避免被车机原生侧边栏遮挡；"正在播放"页布局已单独处理，不用此值。
 */
val CarSafeStart = 80.dp

/**
 * 车机顶部原生状态栏安全留白。
 * 车机调试实测：状态栏 mContentFrame=Rect(0,0-1920,80)，即顶部 80px（density 1.0 = 80dp）。
 * 顶部三屏切换栏必须下移到该高度之下，否则被状态栏遮挡、点不到。取 80dp + 8dp 呼吸间距。
 */
val CarSafeTop = 88.dp

/**
 * 车机设备标志：由 MainActivity 根据 density/分辨率识别后提供。
 * 仅车机启用滑动导航，平板/手机保持原有点击交互不受影响。
 */
val LocalIsCarDevice = staticCompositionLocalOf { false }

/**
 * 车机滑动导航容器。
 *
 * 设计目标（驾驶场景、极小注意力下也能可靠操作）：
 * - 大滑动阈值：水平位移需 >= [SWIPE_THRESHOLD_DP]，避免误触；
 * - 宽容的方向判定：只要横向位移明显大于纵向（1.4 倍）即算横滑；
 * - 不 consume 指针事件：子元素的点击、横滑列表滚动照常工作；
 * - 用 down→up 总位移判断，无实时跟手位移，避免拖动中途误触发。
 *
 * @param onSwipe 左滑传 true，右滑传 false。由调用方决定切换 tab 还是返回上一级。
 */
@Composable
internal fun CarSwipeNavigation(
    gestureKey: Any?,
    onSwipe: (towardLeft: Boolean) -> Unit,
    content: @Composable () -> Unit,
) {
    // 滑动导航在所有设备启用（平板/车机通用改进）；仅"布局放大"保持车机专用。
    // 可用 /sdcard/fnmusic_no_swipe 文件关闭（adb shell touch /sdcard/fnmusic_no_swipe）。
    val swipeDisabled = runCatching {
        java.io.File(android.os.Environment.getExternalStorageDirectory(), "fnmusic_no_swipe").exists()
    }.getOrDefault(false)
    if (swipeDisabled) {
        content()
        return
    }
    val density = LocalDensity.current.density
    // 阈值随 density 放大（车机已整体放大 1.25 倍），实际像素约 170*1.25≈212px，约占屏宽 11%
    val thresholdPx = SWIPE_THRESHOLD_DP * density
    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(gestureKey) {
                // 在 Initial pass 观察原始指针流：即使子控件（横向歌手/专辑列表）
                // 消费了拖动，这里依然能收到 down/move/up，保证在列表区域也能切页。
                awaitEachGesture {
                    while (true) {
                        val downEvent = awaitPointerEvent(PointerEventPass.Initial)
                        if (downEvent.changes.count { it.pressed } != 1) continue
                        val down = downEvent.changes.first { it.pressed }
                        val pointerId = down.id
                        val startX = down.position.x
                        val startY = down.position.y
                        var endX = startX
                        var endY = startY
                        var completed = false
                        var aborted = false
                        while (!completed && !aborted) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == pointerId }
                            if (change == null || event.changes.count { it.pressed } > 1) {
                                aborted = true
                                break
                            }
                            endX = change.position.x
                            endY = change.position.y
                            if (!change.pressed) completed = true
                        }
                        if (completed) {
                            val dx = endX - startX
                            val dy = endY - startY
                            if (abs(dx) >= thresholdPx && abs(dx) > abs(dy) * DIRECTION_RATIO) {
                                onSwipe(dx < 0)
                            }
                        }
                    }
                }
            },
    ) {
        content()
    }
}

private const val SWIPE_THRESHOLD_DP = 170f
private const val DIRECTION_RATIO = 1.4f
