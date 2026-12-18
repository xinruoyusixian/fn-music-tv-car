package com.fnmusic.tv.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fnmusic.tv.AuthenticatedAppDependencies
import com.fnmusic.tv.CarUiPreferences
import com.fnmusic.tv.NowPlayingResourceState
import com.fnmusic.tv.core.data.repository.CurrentLyrics
import com.fnmusic.tv.core.model.ConnectionMode
import com.fnmusic.tv.core.model.CoverVariant
import com.fnmusic.tv.core.model.Page
import com.fnmusic.tv.core.model.Track
import com.fnmusic.tv.core.model.playback.QueueSource
import com.fnmusic.tv.core.playback.PlaybackUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.random.Random

/* ==========================================================================
 * 车机模式专用三屏：正在播放 / 全部歌曲 / 我的
 * 只在 LocalIsCarDevice == true 时使用；其他设备走原有导航。
 * ========================================================================== */

private val PageLabels = listOf("正在播放", "全部歌曲", "我的")

@Composable
internal fun ThreePageChrome(currentPage: Int, onSelect: (Int) -> Unit) {
    // 车机：三页指示器放在屏幕最底部（当前页高亮、点击/左右箭头切换），不再浮在顶部。
    // 顶部状态栏会挡住原顶部切换栏，且播放页歌词/全部歌曲页搜索框都在顶部，移到底部不挡内容。
    // 各页面现有内容布局不动；指示器做得扁一点，避开播放页控制按钮区（y≈648~686）。
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Row(
            Modifier
                .padding(bottom = 4.dp)
                .height(32.dp)
                .background(Color(0xCC101214), RoundedCornerShape(16.dp))
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ChromeArrow(label = "‹", enabled = currentPage > 0, compact = true) {
                onSelect((currentPage - 1).coerceAtLeast(0))
            }
            PageLabels.forEachIndexed { index, label ->
                val selected = index == currentPage
                Box(
                    Modifier
                        .size(width = 96.dp, height = 26.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(
                            if (selected) FnColors.Coral.copy(alpha = 0.9f) else Color.Transparent,
                            RoundedCornerShape(13.dp),
                        )
                        .clickable { onSelect(index) }
                        .semantics { contentDescription = label },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label,
                        color = if (selected) FnColors.Background else FnColors.Muted,
                        fontSize = 13.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
            ChromeArrow(label = "›", enabled = currentPage < 2, compact = true) {
                onSelect((currentPage + 1).coerceAtMost(2))
            }
        }
    }
}

@Composable
private fun ChromeArrow(label: String, enabled: Boolean, compact: Boolean = false, onClick: () -> Unit) {
    val color = if (enabled) FnColors.Text else FnColors.Muted.copy(alpha = 0.4f)
    val boxSize = if (compact) 26.dp else 40.dp
    Box(
        Modifier
            .size(boxSize)
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = if (label == "‹") "上一屏" else "下一屏" },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = color, fontSize = if (compact) 20.sp else 28.sp, fontWeight = FontWeight.Bold)
    }
}

/* ------------------------- 第一屏：正在播放 ------------------------- */

@Composable
internal fun NowPlayingScreen(
    container: AuthenticatedAppDependencies,
    playback: PlaybackUiState,
    carUi: CarUiPreferences,
    onNavigate: (Int) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val favoriteState by container.musicRepository.favoriteState.collectAsStateWithLifecycle()
    val connectionMode by container.authenticatedActions.connectionMode.collectAsStateWithLifecycle()
    var modeMenuVisible by remember { mutableStateOf(false) }
    var modeSwitching by remember { mutableStateOf(false) }
    var modeToast by remember { mutableStateOf<String?>(null) }
    val presentation by container.nowPlayingPresenter.state.collectAsStateWithLifecycle()
    val metadataTrack = (presentation?.metadata as? NowPlayingResourceState.Ready<Track>)?.value
    val favoriteScope by carUi.randomScopeFavorites.collectAsStateWithLifecycle()
    // 复用旧播放器的歌词数据：syncedLyrics 是已解析好的逐字时间轴，原样展示不过滤
    val currentLyrics = (presentation?.lyrics as? NowPlayingResourceState.Ready<CurrentLyrics>)?.value
    val syncedLyrics = currentLyrics?.syncedLyrics
    val staticLyric = currentLyrics?.document?.content?.takeIf { syncedLyrics == null }
    val lyricsLoading = presentation?.lyrics is NowPlayingResourceState.Loading
    val lyricsFailed = presentation?.lyrics is NowPlayingResourceState.RetryableFailure
    var seekPreviewMs by remember { mutableLongStateOf(-1L) }
    // 实时进度：复用旧播放器的 SmoothLyricProgress（逐帧插值），进度条与歌词共用同一位置
    val progressState = container.playbackController.progress.collectAsStateWithLifecycle()
    val currentId = playback.queueItems.getOrNull(playback.currentIndex)?.mediaId
        ?: playback.mediaId.takeIf(String::isNotBlank)
    val isFavorite = currentId?.let { favoriteState.statuses[it] ?: metadataTrack?.isFavorite ?: false } ?: false
    var queueVisible by remember { mutableStateOf(false) }
    var randomBusy by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf<String?>(null) }

    // 漫游：每点一次切换一次范围（全部↔收藏），并立即按新模式随机播放。
    // 范围用参数传入，避免 StateFlow 更新滞后导致点击瞬间读到旧模式。
    fun startRandom(scopeFavorites: Boolean) {
        if (randomBusy) return
        randomBusy = true
        actionError = null
        scope.launch {
            try {
                val tracks = loadRandomTracks(container, carUi, scopeFavorites)
                if (tracks.isEmpty()) {
                    actionError = if (scopeFavorites) "收藏还没有可播放歌曲" else "曲库还没有可播放歌曲"
                    return@launch
                }
                val prepared = withContext(Dispatchers.Default) {
                    container.musicRepository.prepareQueue(tracks)
                }
                val source = if (scopeFavorites) {
                    QueueSource.Favorites("random")
                } else {
                    QueueSource.LibraryAllTracks("random")
                }
                val transition = container.playbackController.playQueue(
                    tracks = prepared,
                    startIndex = 0,
                    autoPlay = true,
                    source = source,
                )
                if (transition == null) {
                    actionError = "无法开始随机播放"
                } else {
                    transition.awaitCommitted()
                }
            } catch (t: Throwable) {
                actionError = "随机播放失败：${t.message.orEmpty()}"
            } finally {
                randomBusy = false
            }
        }
    }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(FnColors.Background),
    ) {
        val artId = playback.coverId ?: metadataTrack?.coverId
        val artBitmap = rememberRemoteArtworkBitmap(container, artId, CoverVariant.Player, CoverVariant.Grid)
        // 复用旧播放器的 Palette 主色提取：切歌时随封面变化，PlayerBackdrop 内部再做 650ms 渐变过渡
        val ambienceColor by produceState(fallbackAmbienceColor(), artBitmap) {
            value = withContext(Dispatchers.Default) {
                artBitmap?.let(::artworkAmbienceColor) ?: fallbackAmbienceColor()
            }
        }
        PlayerBackdrop(ambienceColor, Modifier.fillMaxSize())

        val artworkSize = minOf(maxHeight * 0.52f, maxWidth * 0.24f)
        // 复用旧播放器的平滑进度：逐帧插值，进度条和歌词共用同一位置，声音/进度/歌词三者对齐
        SmoothLyricProgress(
            progress = progressState,
            isPlaying = playback.isPlaying,
            identity = playback.nowPlayingIdentity,
        ) { smoothPosition ->
            val displayPosition = if (seekPreviewMs >= 0L) seekPreviewMs else smoothPosition
        Column(
            Modifier
                .fillMaxSize()
                .padding(start = 34.dp, end = 34.dp, top = 62.dp, bottom = 34.dp),
        ) {
            Row(Modifier.weight(1f)) {
                Column(
                    // 以上一版为基准：封面列整体右移约 96dp，右边缘停在“上一曲”按钮左侧并留间隔；
                    // 用 offset 不改变 Row 测量，右侧歌词区不受影响。
                    Modifier.width(artworkSize + 24.dp).fillMaxHeight().offset(x = 96.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box(
                        Modifier
                            .size(artworkSize)
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color(0xFF1C2321), RoundedCornerShape(18.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (artBitmap != null) {
                            Image(
                                artBitmap.asImageBitmap(),
                                contentDescription = "专辑封面",
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop,
                            )
                        } else {
                            Text(
                                playback.title.take(1).ifBlank { "音" }.uppercase(),
                                color = FnColors.Teal,
                                fontSize = 92.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                    Text(
                        playback.title.ifBlank { "选择一首歌开始播放" },
                        color = FnColors.Text,
                        fontSize = 30.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        playback.artist.ifBlank { "未知歌手" },
                        color = FnColors.Muted,
                        fontSize = 18.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(10.dp))
                    Box(
                        Modifier
                            .background(
                                if (playback.isPlaying) FnColors.Coral.copy(alpha = 0.22f) else Color(0x22FFFFFF),
                                RoundedCornerShape(12.dp),
                            )
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                    ) {
                        Text(
                            if (playback.isPlaying) "●  正在播放" else "❚❚  已暂停",
                            color = if (playback.isPlaying) FnColors.Coral else FnColors.Muted,
                            fontSize = 13.sp,
                        )
                    }

                }

                Spacer(Modifier.width(28.dp))

                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp)),
                    ) {
                        if (!playback.hasMedia) {
                            Column(
                                Modifier.align(Alignment.Center),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text("音乐随行", fontSize = 46.sp, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(12.dp))
                                Text(
                                    "播放歌曲后，这里会显示同步歌词",
                                    color = FnColors.Muted,
                                    fontSize = 20.sp,
                                )
                            }
                        } else {
                            // 复用旧播放器的歌词视图：逐字高亮、自动定位滚动，滚到末尾也不会消失。
                            // 不能用 key 包裹：syncedLyrics 实例变化会反复重建子组件，导致高亮状态永远算不稳。
                            TvLyrics(
                                lyrics = syncedLyrics,
                                // 用真实播放位置：拖动时 seekTo 已让声音实时跳转，progress 平滑跟随；
                                // 不能用手指预览值，否则每帧跳变会让高亮行反复重定位、无法稳定居中
                                positionMs = smoothPosition,
                                staticLyric = staticLyric,
                                loading = lyricsLoading,
                                failed = lyricsFailed,
                                poster = true,
                                controlsVisible = true,
                                fillViewport = true,
                                carMode = true,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }

                }
            }

            // 控制按钮整行：只在水平方向平移，使按钮组在右侧歌词容器宽度内居中；
            // 纵向位置、按钮尺寸不变，封面列与进度条保持原位。
            // 歌词容器中心相对内容区中心右移 artworkSize/2 + 26dp，随分辨率自适应。
            Spacer(Modifier.height(18.dp))
            Row(
                Modifier.fillMaxWidth().height(76.dp).offset(x = artworkSize / 2 + 26.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                BigControl(
                    glyph = "⏮",
                    label = "上一曲",
                    enabled = playback.hasMedia && playback.canPrevious && !playback.roamBusy,
                    emphasized = false,
                    onClick = { container.playbackController.previous() },
                )
                Spacer(Modifier.width(22.dp))
                BigControl(
                    glyph = if (playback.isPlaying) "❚❚" else "▶",
                    label = if (playback.isPlaying) "暂停" else "播放",
                    enabled = playback.hasMedia,
                    emphasized = true,
                    onClick = { container.playbackController.playPause() },
                )
                Spacer(Modifier.width(22.dp))
                BigControl(
                    glyph = "⏭",
                    label = "下一曲",
                    enabled = playback.hasMedia && playback.canNext && !playback.roamBusy,
                    emphasized = false,
                    onClick = { container.playbackController.next() },
                )
                Spacer(Modifier.width(34.dp))
                // 漫游：按钮直接用文字表达当前模式（随机漫游/收藏漫游），不用图标、后面也不再单独显示文字。
                // 每点一次切模式并立即随机播放。
                BigControl(
                    glyph = if (favoriteScope) "收藏漫游" else "随机漫游",
                    label = if (favoriteScope) "收藏漫游" else "随机漫游",
                    enabled = !randomBusy,
                    emphasized = true,
                    glyphFontSize = 16.sp,
                    onClick = {
                        val nextScope = !favoriteScope
                        carUi.setRandomScopeFavorites(nextScope)
                        startRandom(nextScope)
                    },
                )
                Spacer(Modifier.width(16.dp))
                BigControl(
                    glyph = if (isFavorite) "♥" else "♡",
                    label = if (isFavorite) "取消收藏" else "收藏",
                    enabled = currentId != null,
                    emphasized = false,
                    onClick = {
                        val id = currentId ?: return@BigControl
                        scope.launch { container.musicRepository.toggleFavorite(id, isFavorite) }
                    },
                )
                Spacer(Modifier.width(16.dp))
                BigControl(
                    glyph = "☰",
                    label = "播放队列",
                    enabled = playback.hasMedia,
                    emphasized = false,
                    onClick = { queueVisible = !queueVisible },
                )
                // 网络/连接模式按钮：从右上角（被状态栏遮挡）移到控制按钮行末尾。
                Spacer(Modifier.width(16.dp))
                ConnectionModeChip(
                    mode = connectionMode,
                    menuVisible = modeMenuVisible,
                    switching = modeSwitching,
                    onToggleMenu = { modeMenuVisible = !modeMenuVisible },
                    onSelectMode = { target ->
                        modeMenuVisible = false
                        if (target == connectionMode || modeSwitching) return@ConnectionModeChip
                        modeSwitching = true
                        scope.launch {
                            val ok = container.authenticatedActions.switchConnectionMode(target)
                            modeToast = if (ok) "已切换到${target.label}" else "当前网络无法使用${target.label}"
                            modeSwitching = false
                        }
                    },
                    menuAbove = true,
                )
            }
            actionError?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, color = FnColors.Coral, fontSize = 13.sp, maxLines = 1)
            }
        }

        // 进度条独立于封面列绝对定位：宽度等于封面图容器 artworkSize，
        // 右端 x=503dp（距“上一曲”按钮左边框 540dp 留 37dp）；Row 高 44dp，
        // 中心 y=626+22=648dp，正好等于按钮 y=616~680 的垂直中心。
        SeekBar(
            displayPositionMs = displayPosition,
            durationMs = playback.durationMs,
            seekPreviewMs = seekPreviewMs,
            onPreviewChange = { seekPreviewMs = it },
            onSeek = { target ->
                // 绝对跳转：拖动过程中声音立即跟随；不再用低频快照算相对量
                container.playbackController.seekTo(target)
            },
            onSeekFinished = { seekPreviewMs = -1L },
            enabled = playback.hasMedia && playback.durationMs > 0L,
            modifier = Modifier
                .align(Alignment.TopStart)
                .offset(x = 129.dp, y = 626.dp)
                .width(artworkSize),
        )
        } // SmoothLyricProgress content

        AnimatedVisibility(
            visible = queueVisible,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 28.dp, bottom = 28.dp),
        ) {
            QueuePanel(
                playback = playback,
                onSelect = { container.playbackController.selectQueueItem(it) },
                onClose = { queueVisible = false },
            )
        }

        // 播放状态提示：缓冲中 / 网络超时 / 加载失败，避免用户干等不知发生什么。
        // 不直接引用 media3 类型（app 模块无其编译依赖），用 displayName 与时长推断状态。
        val buffering = playback.error == null && playback.hasMedia && playback.durationMs <= 0L
        val playbackError = playback.error
        when {
            playbackError != null -> {
                val name = playbackError.displayName
                val isNetworkError = name.contains("IO", ignoreCase = true) ||
                    name.contains("network", ignoreCase = true) ||
                    name.contains("timeout", ignoreCase = true) ||
                    name.contains("http", ignoreCase = true) ||
                    name.contains("source", ignoreCase = true)
                val message = if (isNetworkError) {
                    "网络异常，正在自动切换连接…"
                } else {
                    "播放失败：$name"
                }
                Box(
                    Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 66.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xDD4A2320))
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                ) {
                    Text(message, color = Color(0xFFFFD9CC), fontSize = 15.sp, maxLines = 1)
                }
            }
            buffering -> {
                Box(
                    Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 66.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xCC1B201F))
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                ) {
                    Text("加载中…", color = FnColors.Text, fontSize = 15.sp, maxLines = 1)
                }
            }
        }

        // 连接模式按钮已移到下方控制按钮行（原右上角位置被状态栏遮挡）。

        modeToast?.let { msg ->
            LaunchedEffect(msg) {
                kotlinx.coroutines.delay(2200)
                modeToast = null
            }
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 70.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xEE1B201F))
                    .padding(horizontal = 20.dp, vertical = 10.dp),
            ) {
                Text(msg, color = FnColors.Text, fontSize = 15.sp)
            }
        }
    }
}

@Composable
private fun ConnectionModeChip(
    mode: ConnectionMode,
    menuVisible: Boolean,
    switching: Boolean,
    onToggleMenu: () -> Unit,
    onSelectMode: (ConnectionMode) -> Unit,
    modifier: Modifier = Modifier,
    menuAbove: Boolean = false,
) {
    val chipColor = when (mode) {
        ConnectionMode.LAN -> Color(0xFF3B8C6E)
        ConnectionMode.P2P -> Color(0xFF3B6FA8)
        ConnectionMode.RELAY -> Color(0xFFB4762E)
    }
    // 菜单必须用 Popup 独立浮层渲染：控制按钮行是固定 height(76.dp) 的 Row，
    // 若把菜单塞进行内 Column，展开时会撑高整行 → Row 重新居中 → 按钮跳位、菜单被挤歪。
    // Popup 锚定在 chip 上方，不占行内高度，按钮位置始终固定。
    Box(modifier) {
        Box(
            Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xD0101214))
                .clickable(onClick = onToggleMenu)
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .semantics { contentDescription = "连接模式：${mode.label}" },
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(chipColor))
                Spacer(Modifier.width(8.dp))
                Text(
                    if (switching) "切换中…" else mode.label,
                    color = FnColors.Text,
                    fontSize = 13.sp,
                    maxLines = 1,
                )
            }
        }
        if (menuVisible) {
            Popup(
                alignment = if (menuAbove) Alignment.BottomEnd else Alignment.TopEnd,
                properties = PopupProperties(focusable = true, dismissOnClickOutside = true),
                onDismissRequest = onToggleMenu,
            ) {
                Column(
                    Modifier
                        .padding(bottom = if (menuAbove) 8.dp else 0.dp, top = if (menuAbove) 0.dp else 8.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xF0101214))
                        .padding(6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    ConnectionMode.entries.forEach { option ->
                        val selected = option == mode
                        Box(
                            Modifier
                                .width(110.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (selected) FnColors.Coral.copy(alpha = 0.25f) else Color.Transparent)
                                .clickable { onSelectMode(option) }
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                        ) {
                            Text(
                                option.label,
                                color = if (selected) FnColors.Coral else FnColors.Text,
                                fontSize = 14.sp,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BigControl(
    glyph: String,
    label: String,
    enabled: Boolean,
    emphasized: Boolean,
    glyphFontSize: TextUnit? = null,
    onClick: () -> Unit,
) {
    // 方形（圆角矩形）按钮：高度不变 64.dp，宽度加长到 104.dp，手指更好点
    val height = 64.dp
    val width = 104.dp
    val shape = RoundedCornerShape(14.dp)
    Box(
        Modifier
            .size(width = width, height = height)
            .clip(shape)
            .background(
                when {
                    !enabled -> Color(0xFF242928)
                    emphasized -> FnColors.Coral
                    else -> Color(0xFF252B29)
                },
                shape,
            )
            .clickable(enabled = enabled, onClick = onClick)
            .focusable(enabled = enabled)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            glyph,
            color = if (enabled && emphasized) FnColors.Background else if (enabled) FnColors.Text else FnColors.Muted,
            fontSize = glyphFontSize ?: if (emphasized) 26.sp else 24.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
    }
}

/**
 * 可拖动 + 点击 seek 的进度条。视觉完全复用旧播放器 PlayerControlOverlay 的画法：
 * 半透明细线轨道 + 橙红已播放线 + 白色圆点滑块（拖动时圆点放大）。
 * 拖动过程中实时回调 onSeek（绝对跳转，声音跟手），松手回调 onSeekFinished 清除预览。
 */
@Composable
private fun SeekBar(
    displayPositionMs: Long,
    durationMs: Long,
    seekPreviewMs: Long,
    onPreviewChange: (Long) -> Unit,
    onSeek: (Long) -> Unit,
    onSeekFinished: () -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    var dragging by remember { mutableStateOf(false) }
    val shownPosition = if (seekPreviewMs >= 0L) seekPreviewMs else displayPositionMs
    val fraction = if (durationMs > 0L) {
        (shownPosition.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f
    val currentOnSeek by rememberUpdatedState(onSeek)
    val currentOnPreview by rememberUpdatedState(onPreviewChange)
    val currentOnFinished by rememberUpdatedState(onSeekFinished)
    Row(
        modifier.height(44.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(formatPlaybackTime(shownPosition), color = FnColors.Muted, fontSize = 14.sp)
        Spacer(Modifier.width(14.dp))
        Box(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .then(
                    if (enabled) {
                        Modifier
                            .pointerInput(durationMs) {
                                detectTapGestures { offset ->
                                    if (durationMs > 0L && size.width > 0) {
                                        val target = (durationMs.toFloat() * (offset.x / size.width.toFloat())).toLong()
                                            .coerceIn(0L, durationMs)
                                        currentOnSeek(target)
                                        currentOnFinished()
                                    }
                                }
                            }
                            .pointerInput(durationMs) {
                                fun targetAt(x: Float): Long {
                                    if (durationMs <= 0L || size.width <= 0) return 0L
                                    return (durationMs.toFloat() * (x / size.width.toFloat())).toLong().coerceIn(0L, durationMs)
                                }
                                var lastTarget = -1L
                                detectHorizontalDragGestures(
                                    onDragStart = { offset ->
                                        dragging = true
                                        lastTarget = targetAt(offset.x)
                                        currentOnPreview(lastTarget)
                                        currentOnSeek(lastTarget) // 按下即跳转，声音立刻跟手
                                    },
                                    onDragEnd = {
                                        if (lastTarget >= 0L) currentOnSeek(lastTarget)
                                        lastTarget = -1L
                                        dragging = false
                                        currentOnFinished() // 松手后回到实时进度
                                    },
                                    onDragCancel = {
                                        lastTarget = -1L
                                        dragging = false
                                        currentOnFinished()
                                    },
                                ) { change, _ ->
                                    change.consume()
                                    lastTarget = targetAt(change.position.x)
                                    currentOnPreview(lastTarget)
                                    currentOnSeek(lastTarget) // 拖到哪声音跟到哪
                                }
                            }
                    } else Modifier,
                ),
            contentAlignment = Alignment.Center,
        ) {
            // 与旧播放器一致的 Canvas 画法：细线轨道 + 已播放线 + 白色圆点
            Canvas(Modifier.fillMaxWidth().height(20.dp)) {
                val centerY = size.height / 2f
                val playedX = size.width * fraction
                drawLine(
                    Color.White.copy(alpha = 0.28f),
                    Offset(0f, centerY),
                    Offset(size.width, centerY),
                    2.dp.toPx(),
                    StrokeCap.Round,
                )
                drawLine(
                    FnColors.Coral,
                    Offset(0f, centerY),
                    Offset(playedX, centerY),
                    2.dp.toPx(),
                    StrokeCap.Round,
                )
                drawCircle(
                    Color.White,
                    if (dragging) 5.dp.toPx() else 3.5.dp.toPx(),
                    Offset(playedX, centerY),
                )
            }
        }
        Spacer(Modifier.width(14.dp))
        Text(formatPlaybackTime(durationMs), color = FnColors.Muted, fontSize = 14.sp)
    }
}

@Composable
private fun QueuePanel(
    playback: PlaybackUiState,
    onSelect: (Int) -> Unit,
    onClose: () -> Unit,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(playback.currentIndex) {
        if (playback.queueItems.isNotEmpty()) {
            runCatching { listState.animateScrollToItem(playback.currentIndex.coerceAtMost(playback.queueItems.lastIndex)) }
        }
    }
    Column(
        Modifier
            .size(width = 520.dp, height = 420.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xF0181C1E))
            .padding(16.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("播放队列", color = FnColors.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            Text(
                "✕",
                color = FnColors.Muted,
                fontSize = 20.sp,
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onClose)
                    .semantics { contentDescription = "关闭队列" },
                textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.height(10.dp))
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
            itemsIndexed(playback.queueItems) { index, item ->
                val current = index == playback.currentIndex
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (current) FnColors.Coral.copy(alpha = 0.16f) else Color.Transparent)
                        .clickable { onSelect(index) }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${index + 1}",
                        color = if (current) FnColors.Coral else FnColors.Muted,
                        fontSize = 13.sp,
                        modifier = Modifier.width(30.dp),
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            item.title.ifBlank { "未知歌曲" },
                            color = if (current) FnColors.Coral else FnColors.Text,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            item.artist,
                            color = FnColors.Muted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/** 生成一份全新的随机列表：每次调用都重新洗牌，并避免与上一次前几首完全相同。 */
internal suspend fun loadRandomTracks(
    container: AuthenticatedAppDependencies,
    carUi: CarUiPreferences,
    favoritesOnly: Boolean,
): List<Track> = withContext(Dispatchers.IO) {
    val collected = mutableListOf<Track>()
    var page = 1
    while (page <= 100) {
        val result: Page<Track> = if (favoritesOnly) {
            container.musicRepository.favoriteTracks(page)
        } else {
            container.musicRepository.allTracks(page)
        }
        collected.addAll(result.items)
        if (!result.hasNext) break
        page++
    }
    val playable = collected
        .asSequence()
        .filter(::isTrackPlayable)
        .distinctBy { it.guid.value }
        .take(1_000)
        .toList()
    if (playable.size <= 1) return@withContext playable
    var shuffled = playable.shuffled(Random(System.nanoTime()))
    var signature = shuffled.take(4).joinToString("|") { it.guid.value }
    if (signature == carUi.lastShuffleSignature) {
        shuffled = shuffled.drop(1) + shuffled.first()
        signature = shuffled.take(4).joinToString("|") { it.guid.value }
    }
    carUi.lastShuffleSignature = signature
    shuffled
}

/* ------------------------- 第二屏：全部歌曲 ------------------------- */

private enum class SongFilter(val label: String) {
    All("全部歌曲"),
    Favorites("我的收藏"),
    Recent("最近播放"),
    Queue("播放队列"),
}

private enum class SongSort(val label: String) {
    Default("默认排序"),
    Title("歌曲名称"),
    Artist("歌手名称"),
    Recent("最近添加"),
}

@Composable
internal fun AllSongsScreen(
    container: AuthenticatedAppDependencies,
    playback: PlaybackUiState,
    carUi: CarUiPreferences,
    onNavigate: (Int) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val favoriteState by container.musicRepository.favoriteState.collectAsStateWithLifecycle()
    val recentIds by carUi.recentTrackIds.collectAsStateWithLifecycle()
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(SongFilter.All) }
    var sort by remember { mutableStateOf(SongSort.Default) }
    var allTracks by remember { mutableStateOf<List<Track>>(emptyList()) }
    var favoriteTracks by remember { mutableStateOf<List<Track>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var sortMenuOpen by remember { mutableStateOf(false) }

    fun loadCatalog(target: SongFilter) {
        if (target == SongFilter.Recent || target == SongFilter.Queue) return
        loading = true
        error = null
        scope.launch {
            try {
                val result = mutableListOf<Track>()
                var page = 1
                while (page <= 100) {
                    val p: Page<Track> = if (target == SongFilter.Favorites) {
                        container.musicRepository.favoriteTracks(page)
                    } else {
                        container.musicRepository.allTracks(page)
                    }
                    result.addAll(p.items)
                    if (!p.hasNext) break
                    page++
                }
                if (target == SongFilter.Favorites) favoriteTracks = result else allTracks = result
            } catch (t: Throwable) {
                error = "加载失败：${t.message.orEmpty()}"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(Unit) {
        if (allTracks.isEmpty()) loadCatalog(SongFilter.All)
        if (favoriteTracks.isEmpty()) loadCatalog(SongFilter.Favorites)
    }
    LaunchedEffect(favoriteState.revision) {
        if (filter == SongFilter.Favorites) loadCatalog(SongFilter.Favorites)
    }

    // 最近播放按 carUi 记录顺序（最新在前）映射为曲目；曲库加载完成后会自动刷新
    val recentTracks = remember(recentIds, allTracks, favoriteTracks) {
        val byId = (allTracks + favoriteTracks).associateBy { it.guid.value }
        recentIds.mapNotNull(byId::get)
    }
    val sourceTracks = when (filter) {
        SongFilter.Favorites -> favoriteTracks
        SongFilter.All -> allTracks
        SongFilter.Recent -> recentTracks
        SongFilter.Queue -> emptyList()
    }
    val visibleTracks = remember(query, sort, sourceTracks) {
        val needle = query.trim()
        val filtered = if (needle.isBlank()) {
            sourceTracks
        } else {
            sourceTracks.filter { track ->
                track.title.contains(needle, true) ||
                    track.artistName.orEmpty().contains(needle, true) ||
                    track.albumName.orEmpty().contains(needle, true)
            }
        }
        when (sort) {
            SongSort.Title -> filtered.sortedBy { it.title.lowercase() }
            SongSort.Artist -> filtered.sortedBy { it.artistName.orEmpty().lowercase() }
            SongSort.Recent -> filtered.asReversed()
            SongSort.Default -> filtered
        }
    }

    fun playTrack(index: Int) {
        val target = visibleTracks.getOrNull(index)?.takeIf(::isTrackPlayable) ?: return
        scope.launch {
            try {
                val prepared = withContext(Dispatchers.Default) {
                    container.musicRepository.prepareQueue(visibleTracks.filter(::isTrackPlayable))
                }
                val startIndex = prepared.indexOfFirst { it.track.guid == target.guid }
                if (startIndex < 0 || prepared.isEmpty()) return@launch
                val source = if (filter == SongFilter.Favorites) {
                    QueueSource.Favorites(sort.name)
                } else {
                    QueueSource.LibraryAllTracks(sort.name)
                }
                val transition = container.playbackController.playQueue(
                    tracks = prepared,
                    startIndex = startIndex,
                    autoPlay = true,
                    source = source,
                )
                transition?.awaitCommitted()
            } catch (t: Throwable) {
                error = "播放失败：${t.message.orEmpty()}"
            }
        }
    }

    // 左侧 80dp 系统工具栏安全留白（64dp 避让 + 16dp 边距），避免被车机原生侧边栏遮挡。
    Row(Modifier.fillMaxSize().background(FnColors.Background).padding(start = CarSafeStart)) {
        Column(
            Modifier
                .width(220.dp)
                .fillMaxHeight()
                .background(Color(0xFF141718))
                .padding(vertical = 76.dp, horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SongFilter.entries.forEach { item ->
                FilterRailButton(
                    label = item.label,
                    selected = filter == item,
                ) {
                    filter = item
                    carUi.setRandomScopeFavorites(item == SongFilter.Favorites)
                    if (item == SongFilter.All && allTracks.isEmpty()) loadCatalog(SongFilter.All)
                    if (item == SongFilter.Favorites && favoriteTracks.isEmpty()) loadCatalog(SongFilter.Favorites)
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "向左滑返回正在播放，向右滑进入我的",
                color = FnColors.Muted,
                fontSize = 12.sp,
                lineHeight = 17.sp,
            )
        }

        Column(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .padding(start = 24.dp, end = 28.dp, top = 68.dp, bottom = 18.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("全部歌曲", fontSize = 28.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(20.dp))
                Box(
                    Modifier
                        .height(46.dp)
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF1A1F1E))
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (query.isEmpty()) {
                        Text("搜索歌曲、歌手或专辑…", color = FnColors.Muted, fontSize = 15.sp)
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = androidx.compose.ui.text.TextStyle(
                            color = FnColors.Text,
                            fontSize = 15.sp,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (query.isNotEmpty()) {
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "✕ 清空",
                        color = FnColors.Coral,
                        fontSize = 14.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { query = "" }
                            .padding(10.dp),
                    )
                }
                Spacer(Modifier.width(14.dp))
                Box {
                    Text(
                        "${sort.label} ▾",
                        color = FnColors.Text,
                        fontSize = 14.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF222827))
                            .clickable { sortMenuOpen = !sortMenuOpen }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                    )
                    if (sortMenuOpen) {
                        Column(
                            Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 44.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF222827))
                                .padding(6.dp),
                        ) {
                            SongSort.entries.forEach { option ->
                                Text(
                                    option.label,
                                    color = if (sort == option) FnColors.Coral else FnColors.Text,
                                    fontSize = 14.sp,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable {
                                            sort = option
                                            sortMenuOpen = false
                                        }
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "${visibleTracks.size} 首歌曲" + if (loading) "  ·  加载中" else "",
                color = FnColors.Muted,
                fontSize = 13.sp,
            )
            Spacer(Modifier.height(12.dp))

            val railItems = when (filter) {
                SongFilter.Queue -> playback.queueItems.map { queueItem ->
                    SongRowData(
                        id = queueItem.mediaId,
                        title = queueItem.title,
                        artist = queueItem.artist,
                        album = "",
                        coverId = null,
                        favorite = false,
                        queueIndex = queueItem.queueIndex,
                    )
                }
                else -> visibleTracks.map { track ->
                    SongRowData(
                        id = track.guid.value,
                        title = track.title,
                        artist = track.artistName.orEmpty(),
                        album = track.albumName.orEmpty(),
                        coverId = track.coverId,
                        favorite = favoriteState.statuses[track.guid.value] ?: track.isFavorite,
                        queueIndex = -1,
                    )
                }
            }

            when {
                railItems.isEmpty() && loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("正在加载歌曲…", color = FnColors.Muted, fontSize = 18.sp)
                }
                railItems.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        if (query.isNotBlank()) {
                            "没有找到匹配的歌曲"
                        } else if (filter == SongFilter.Recent) {
                            "还没有播放记录，播放歌曲后会出现在这里"
                        } else {
                            "这里还没有歌曲"
                        },
                        color = FnColors.Muted,
                        fontSize = 18.sp,
                    )
                }
                else -> LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    contentPadding = PaddingValues(bottom = 8.dp),
                ) {
                    items(railItems, key = { it.id + it.queueIndex }) { row ->
                        SongRow(
                            row = row,
                            current = row.id == playback.mediaId,
                            playing = playback.isPlaying && row.id == playback.mediaId,
                            onClick = {
                                if (filter == SongFilter.Queue) {
                                    row.queueIndex.takeIf { it >= 0 }?.let { container.playbackController.selectQueueItem(it) }
                                } else {
                                    val index = visibleTracks.indexOfFirst { it.guid.value == row.id }
                                    if (index >= 0) playTrack(index)
                                }
                            },
                            onFavorite = {
                                scope.launch {
                                    container.musicRepository.toggleFavorite(row.id, row.favorite)
                                }
                            },
                            container = container,
                        )
                    }
                }
            }
            error?.let {
                Text(it, color = FnColors.Coral, fontSize = 13.sp)
            }
            Spacer(Modifier.height(4.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "当前播放：${playback.title.ifBlank { "无" }}",
                    color = FnColors.Muted,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

private data class SongRowData(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val coverId: String?,
    val favorite: Boolean,
    val queueIndex: Int,
)

@Composable
private fun FilterRailButton(label: String, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(shape)
            .background(if (selected) FnColors.Coral else Color(0xFF1C2120), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(FnColors.Background))
            Spacer(Modifier.width(10.dp))
        }
        Text(
            label,
            color = if (selected) FnColors.Background else FnColors.Text,
            fontSize = 15.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun SongRow(
    row: SongRowData,
    current: Boolean,
    playing: Boolean,
    container: AuthenticatedAppDependencies,
    onClick: () -> Unit,
    onFavorite: () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .height(64.dp)
            .clip(shape)
            .background(if (current) Color(0x22FF7657) else Color(0xFF1A1F1E), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val bitmap = rememberRemoteArtworkBitmap(container, row.coverId, CoverVariant.Compact)
        if (bitmap != null) {
            Image(
                bitmap.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.size(46.dp).clip(RoundedCornerShape(6.dp)),
                contentScale = ContentScale.Crop,
            )
        } else {
            Box(
                Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xFF28322F)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    row.title.take(1).ifBlank { "音" }.uppercase(),
                    color = FnColors.Teal,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                row.title,
                color = if (current) FnColors.Coral else FnColors.Text,
                fontSize = 15.sp,
                fontWeight = if (current) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                listOf(row.artist, row.album).filter(String::isNotBlank).joinToString(" · "),
                color = FnColors.Muted,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (playing) {
            Row(Modifier.height(20.dp), verticalAlignment = Alignment.Bottom) {
                listOf(9, 16, 12).forEach { heightPx ->
                    Box(
                        Modifier
                            .padding(horizontal = 1.dp)
                            .width(3.dp)
                            .height(heightPx.dp)
                            .background(FnColors.Coral, CircleShape),
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
        }
        Text(
            if (row.favorite) "♥" else "♡",
            color = if (row.favorite) FnColors.Coral else FnColors.Muted,
            fontSize = 22.sp,
            modifier = Modifier
                .size(44.dp)
                .clip(CircleShape)
                .clickable(onClick = onFavorite)
                .semantics { contentDescription = if (row.favorite) "取消收藏" else "收藏" },
            textAlign = TextAlign.Center,
        )
    }
}
