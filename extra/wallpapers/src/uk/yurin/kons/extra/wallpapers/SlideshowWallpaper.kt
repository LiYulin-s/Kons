package uk.yurin.kons.extra.wallpapers

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.Crossfade
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.jetbrains.skia.Image
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface as SkiaSurface
import uk.yurin.kons.keybind.BindingKey
import uk.yurin.kons.keybind.modChords
import uk.yurin.kons.wallpaper.WallpaperSpec
import uk.yurin.kons.wallpaper.wallpaper

@Serializable
enum class SlideshowScaleMode(val label: String) {
    Crop("Fill"),
    Fit("Fit"),
}

@Serializable
enum class SlideshowTransition(val label: String) {
    Crossfade("Fade"),
    Slide("Slide"),
    Instant("None"),
}

@Immutable
@Serializable
data class SlideshowPreferences(
    val directoryPath: String = defaultSlideshowDirectory(),
    val includeSubdirectories: Boolean = false,
    val intervalSeconds: Int = 300,
    val shuffle: Boolean = false,
    val shuffleSeed: Long = 1L,
    val scaleMode: SlideshowScaleMode = SlideshowScaleMode.Crop,
    val transition: SlideshowTransition = SlideshowTransition.Crossfade,
    val paused: Boolean = false,
    val currentIndex: Int = 0,
    val rescanToken: Int = 0,
) {
    fun normalized(): SlideshowPreferences = copy(
        directoryPath = directoryPath.trim(),
        intervalSeconds = intervalSeconds.coerceIn(MIN_INTERVAL_SECONDS, MAX_INTERVAL_SECONDS),
        currentIndex = currentIndex.coerceAtLeast(0),
    )

    companion object {
        const val MIN_INTERVAL_SECONDS = 10
        const val MAX_INTERVAL_SECONDS = 86_400
    }
}

internal data class DecodedSlide(
    val path: Path,
    val bitmap: ImageBitmap,
    val themeSeed: Color,
)

private val SupportedExtensions = setOf("png", "jpg", "jpeg", "webp", "bmp")
private val IntervalPresets = listOf(
    30 to "30s",
    60 to "1m",
    300 to "5m",
    900 to "15m",
    1800 to "30m",
    3600 to "1h",
)
private val DefaultFallbackSeed = Color(0xFF5C82D6)
private const val MAX_DECODE_DIMENSION = 2560
private const val MAX_SCAN_DEPTH = 4
private const val MAX_SCANNED_IMAGES = 2000

internal fun defaultSlideshowDirectory(): String {
    val home = System.getProperty("user.home").orEmpty()
    if (home.isBlank()) return ""
    val wallpapersDir = Path.of(home, "Pictures", "Wallpapers")
    if (Files.isDirectory(wallpapersDir)) return wallpapersDir.toString()
    val picturesDir = Path.of(home, "Pictures")
    if (Files.isDirectory(picturesDir)) return picturesDir.toString()
    return home
}

/** Scans [directoryPath] for supported image files in deterministic order (optionally shuffled with [shuffleSeed]). */
fun scanSlideshowImages(
    directoryPath: String,
    includeSubdirectories: Boolean = false,
    shuffle: Boolean = false,
    shuffleSeed: Long = 1L,
): List<Path> {
    val trimmed = directoryPath.trim()
    if (trimmed.isEmpty()) return emptyList()
    val root = runCatching { Path.of(trimmed).toAbsolutePath().normalize() }.getOrNull() ?: return emptyList()
    if (!Files.isDirectory(root)) return emptyList()

    val found = ArrayList<Path>()
    fun walk(dir: Path, depth: Int) {
        if (found.size >= MAX_SCANNED_IMAGES) return
        val entries = runCatching {
            Files.list(dir).use { stream -> stream.toList() }
        }.getOrNull() ?: return
        val sorted = entries.sortedBy { it.fileName.toString().lowercase() }
        for (entry in sorted) {
            if (found.size >= MAX_SCANNED_IMAGES) break
            val name = entry.fileName.toString()
            if (name.startsWith(".")) continue
            if (Files.isRegularFile(entry)) {
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext in SupportedExtensions) {
                    found.add(entry)
                }
            } else if (includeSubdirectories && depth < MAX_SCAN_DEPTH && Files.isDirectory(entry) && !Files.isSymbolicLink(entry)) {
                walk(entry, depth + 1)
            }
        }
    }

    walk(root, 0)
    if (shuffle && found.size > 1) {
        found.shuffle(Random(shuffleSeed))
    }
    return found
}

/** Resolves a safe non-negative slide index for [count] discovered files. */
fun resolveSlideIndex(rawIndex: Int, count: Int): Int {
    if (count <= 0) return 0
    return rawIndex.mod(count)
}

internal suspend fun loadSlide(path: Path, maxDimension: Int = MAX_DECODE_DIMENSION): DecodedSlide? =
    withContext(Dispatchers.IO) {
        try {
            val bytes = Files.readAllBytes(path)
            if (bytes.isEmpty()) return@withContext null
            decodeSlideBytes(path, bytes, maxDimension)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        }
    }

internal fun decodeSlideBytes(
    path: Path,
    bytes: ByteArray,
    maxDimension: Int = MAX_DECODE_DIMENSION,
): DecodedSlide? = runCatching {
    Image.makeFromEncoded(bytes).use { source ->
        val origW = source.width
        val origH = source.height
        if (origW <= 0 || origH <= 0) return null

        val bitmap = scaleImage(source, origW, origH, maxDimension)
        val sampleBitmap = scaleImage(source, origW, origH, 48)
        val seed = extractAccentColor(sampleBitmap)
        DecodedSlide(path = path, bitmap = bitmap, themeSeed = seed)
    }
}.getOrNull()

private fun scaleImage(source: Image, origW: Int, origH: Int, maxDim: Int): ImageBitmap {
    val scale = minOf(1f, maxDim.toFloat() / maxOf(origW, origH).toFloat())
    val targetW = (origW * scale).roundToInt().coerceAtLeast(1)
    val targetH = (origH * scale).roundToInt().coerceAtLeast(1)
    if (targetW == origW && targetH == origH) {
        return source.toComposeImageBitmap()
    }
    return SkiaSurface.makeRasterN32Premul(targetW, targetH).use { surface ->
        Paint().use { paint ->
            paint.isAntiAlias = true
            surface.canvas.drawImageRect(
                image = source,
                src = Rect.makeWH(origW.toFloat(), origH.toFloat()),
                dst = Rect.makeWH(targetW.toFloat(), targetH.toFloat()),
                samplingMode = SamplingMode.LINEAR,
                paint = paint,
                strict = false,
            )
        }
        surface.makeImageSnapshot().use { it.toComposeImageBitmap() }
    }
}

/** Extracts a vibrant Material You accent seed via 24-bin HSV-weighted pixel quantization. */
internal fun extractAccentColor(sample: ImageBitmap): Color {
    val pixels = sample.toPixelMap()
    val bins = 24
    val weights = FloatArray(bins)
    val sumR = FloatArray(bins)
    val sumG = FloatArray(bins)
    val sumB = FloatArray(bins)

    var fallbackR = 0f
    var fallbackG = 0f
    var fallbackB = 0f
    var fallbackCount = 0

    for (y in 0 until pixels.height) {
        for (x in 0 until pixels.width) {
            val c = pixels[x, y]
            if (c.alpha < 0.5f) continue
            val r = c.red
            val g = c.green
            val b = c.blue
            fallbackR += r
            fallbackG += g
            fallbackB += b
            fallbackCount++

            val maxC = maxOf(r, g, b)
            val minC = minOf(r, g, b)
            val delta = maxC - minC
            if (delta < 0.08f || maxC < 0.12f) continue
            val sat = delta / maxC
            val value = maxC
            val hue = when (maxC) {
                r -> (((g - b) / delta) % 6f + 6f) % 6f * 60f
                g -> (((b - r) / delta) + 2f) * 60f
                else -> (((r - g) / delta) + 4f) * 60f
            }
            val bin = ((hue / 360f) * bins).toInt().coerceIn(0, bins - 1)
            val lumaWeight = (1f - abs(value - 0.58f)).coerceAtLeast(0.15f)
            val w = sat * sat * lumaWeight
            weights[bin] += w
            sumR[bin] += r * w
            sumG[bin] += g * w
            sumB[bin] += b * w
        }
    }

    var bestBin = -1
    var bestWeight = 0f
    for (i in 0 until bins) {
        if (weights[i] > bestWeight) {
            bestWeight = weights[i]
            bestBin = i
        }
    }
    if (bestBin >= 0 && bestWeight > 0.01f) {
        return Color(
            red = (sumR[bestBin] / bestWeight).coerceIn(0f, 1f),
            green = (sumG[bestBin] / bestWeight).coerceIn(0f, 1f),
            blue = (sumB[bestBin] / bestWeight).coerceIn(0f, 1f),
            alpha = 1f,
        )
    }
    if (fallbackCount > 0) {
        return Color(
            red = (fallbackR / fallbackCount).coerceIn(0.15f, 0.85f),
            green = (fallbackG / fallbackCount).coerceIn(0.15f, 0.85f),
            blue = (fallbackB / fallbackCount).coerceIn(0.15f, 0.85f),
            alpha = 1f,
        )
    }
    return DefaultFallbackSeed
}

val SlideshowWallpaperSpec: WallpaperSpec<SlideshowPreferences> = wallpaper(
    id = "extra.slideshow",
    label = "Slideshow",
    serializer = SlideshowPreferences.serializer(),
    defaultPreferences = { SlideshowPreferences() },
) {
    normalize { it.normalized() }

    content { state, onThemeColor, modifier ->
        SlideshowWallpaperView(
            state = state.normalized(),
            onThemeColor = onThemeColor,
            modifier = modifier,
        )
    }

    configurator { state, onSet, modifier ->
        SlideshowConfigurator(
            state = state.normalized(),
            onSet = { onSet(it.normalized()) },
            modifier = modifier,
        )
    }

    keybinds { preferences ->
        action(
            id = "next",
            label = "Next wallpaper slide",
            defaultChords = modChords(BindingKey.W, shift = true),
        ) {
            preferences.update { it.copy(currentIndex = it.currentIndex + 1) }
        }
        action(
            id = "previous",
            label = "Previous wallpaper slide",
            defaultChords = modChords(BindingKey.B, shift = true),
        ) {
            preferences.update {
                val nextIdx = if (it.currentIndex > 0) it.currentIndex - 1 else Int.MAX_VALUE / 2
                it.copy(currentIndex = nextIdx)
            }
        }
        action(
            id = "pause",
            label = "Pause or resume wallpaper slideshow",
            defaultChords = modChords(BindingKey.P, shift = true),
        ) {
            preferences.update { it.copy(paused = !it.paused) }
        }
    }
}

@Composable
private fun SlideshowWallpaperView(
    state: SlideshowPreferences,
    onThemeColor: (Color) -> Unit,
    modifier: Modifier = Modifier,
) {
    var images by remember { mutableStateOf<List<Path>>(emptyList()) }
    var autoOffset by remember(
        state.directoryPath,
        state.includeSubdirectories,
        state.shuffle,
        state.shuffleSeed,
        state.currentIndex,
        state.rescanToken,
    ) { mutableStateOf(0) }
    var currentSlide by remember { mutableStateOf<DecodedSlide?>(null) }

    LaunchedEffect(
        state.directoryPath,
        state.includeSubdirectories,
        state.shuffle,
        state.shuffleSeed,
        state.rescanToken,
    ) {
        images = withContext(Dispatchers.IO) {
            scanSlideshowImages(
                directoryPath = state.directoryPath,
                includeSubdirectories = state.includeSubdirectories,
                shuffle = state.shuffle,
                shuffleSeed = state.shuffleSeed,
            )
        }
    }

    LaunchedEffect(images.size, state.intervalSeconds, state.paused, state.currentIndex, state.rescanToken) {
        if (state.paused || images.size <= 1) return@LaunchedEffect
        val delayMs = state.intervalSeconds.toLong() * 1_000L
        while (isActive) {
            delay(delayMs)
            autoOffset++
        }
    }

    val activeIndex = resolveSlideIndex(state.currentIndex + autoOffset, images.size)
    val activePath = images.getOrNull(activeIndex)

    LaunchedEffect(activePath) {
        if (activePath == null) {
            currentSlide = null
            onThemeColor(DefaultFallbackSeed)
            return@LaunchedEffect
        }
        val decoded = loadSlide(activePath)
        if (decoded != null) {
            currentSlide = decoded
            onThemeColor(decoded.themeSeed)
        }
    }

    val contentScale = when (state.scaleMode) {
        SlideshowScaleMode.Crop -> ContentScale.Crop
        SlideshowScaleMode.Fit -> ContentScale.Fit
    }

    Box(
        modifier
            .fillMaxSize()
            .background(
                Brush.linearGradient(
                    listOf(Color(0xFF0E1420), Color(0xFF1A2538), Color(0xFF0E1420)),
                ),
            ),
    ) {
        when (state.transition) {
            SlideshowTransition.Crossfade -> {
                Crossfade(
                    targetState = currentSlide,
                    animationSpec = MaterialTheme.motionScheme.slowEffectsSpec(),
                    modifier = Modifier.fillMaxSize(),
                    label = "slideshowCrossfade",
                ) { slide ->
                    SlideFrame(slide, contentScale)
                }
            }
            SlideshowTransition.Slide -> {
                val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<androidx.compose.ui.unit.IntOffset>()
                val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
                AnimatedContent(
                    targetState = currentSlide,
                    transitionSpec = {
                        ContentTransform(
                            targetContentEnter = slideInHorizontally(spatial) { it / 3 } + fadeIn(effects),
                            initialContentExit = slideOutHorizontally(spatial) { -it / 3 } + fadeOut(effects),
                        )
                    },
                    modifier = Modifier.fillMaxSize(),
                    label = "slideshowSlide",
                ) { slide ->
                    SlideFrame(slide, contentScale)
                }
            }
            SlideshowTransition.Instant -> {
                SlideFrame(currentSlide, contentScale)
            }
        }
    }
}

@Composable
private fun SlideFrame(slide: DecodedSlide?, contentScale: ContentScale) {
    if (slide != null) {
        Image(
            bitmap = slide.bitmap,
            contentDescription = null,
            contentScale = contentScale,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun SlideshowConfigurator(
    state: SlideshowPreferences,
    onSet: (SlideshowPreferences) -> Unit,
    modifier: Modifier = Modifier,
) {
    var pathDraft by remember(state.directoryPath) { mutableStateOf(state.directoryPath) }
    var browsing by remember { mutableStateOf(false) }
    var browseDir by remember(state.directoryPath) {
        mutableStateOf(
            runCatching { Path.of(state.directoryPath) }
                .getOrNull()
                ?.takeIf { Files.isDirectory(it) }
                ?: Path.of(System.getProperty("user.home").ifEmpty { "/" }),
        )
    }
    var images by remember { mutableStateOf<List<Path>>(emptyList()) }
    var previewSlide by remember { mutableStateOf<DecodedSlide?>(null) }

    LaunchedEffect(
        state.directoryPath,
        state.includeSubdirectories,
        state.shuffle,
        state.shuffleSeed,
        state.rescanToken,
    ) {
        images = withContext(Dispatchers.IO) {
            scanSlideshowImages(
                directoryPath = state.directoryPath,
                includeSubdirectories = state.includeSubdirectories,
                shuffle = state.shuffle,
                shuffleSeed = state.shuffleSeed,
            )
        }
    }

    val safeIndex = resolveSlideIndex(state.currentIndex, images.size)
    val currentFile = images.getOrNull(safeIndex)

    LaunchedEffect(currentFile) {
        previewSlide = currentFile?.let { loadSlide(it, maxDimension = 480) }
    }

    Column(
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Active slide preview & playback controls
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val preview = previewSlide
                if (preview != null) {
                    Image(
                        bitmap = preview.bitmap,
                        contentDescription = preview.path.fileName.toString(),
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(112.dp)
                            .clip(RoundedCornerShape(10.dp)),
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = currentFile?.fileName?.toString() ?: "No images found",
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("slideshow-current-name"),
                        )
                        Text(
                            text = if (images.isEmpty()) {
                                "Choose a folder containing PNG, JPG, or WebP images"
                            } else {
                                "${safeIndex + 1} of ${images.size} · ${if (state.paused) "Paused" else "Every ${formatInterval(state.intervalSeconds)}"}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = {
                            if (images.isNotEmpty()) {
                                onSet(state.copy(currentIndex = (safeIndex - 1).mod(images.size)))
                            }
                        },
                        enabled = images.size > 1,
                        modifier = Modifier.weight(1f).testTag("slideshow-prev-button"),
                    ) { Text("Prev") }
                    FilledTonalButton(
                        onClick = { onSet(state.copy(paused = !state.paused)) },
                        enabled = images.size > 1,
                        modifier = Modifier.weight(1f).testTag("slideshow-pause-button"),
                    ) { Text(if (state.paused) "Resume" else "Pause") }
                    OutlinedButton(
                        onClick = {
                            if (images.isNotEmpty()) {
                                onSet(state.copy(currentIndex = (safeIndex + 1).mod(images.size)))
                            }
                        },
                        enabled = images.size > 1,
                        modifier = Modifier.weight(1f).testTag("slideshow-next-button"),
                    ) { Text("Next") }
                }
            }
        }

        // Folder path & quick browser
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = pathDraft,
                onValueChange = { pathDraft = it },
                label = { Text("Wallpaper folder") },
                singleLine = true,
                modifier = Modifier.weight(1f).testTag("slideshow-dir-input"),
            )
            FilledTonalButton(
                onClick = {
                    onSet(state.copy(directoryPath = pathDraft.trim(), currentIndex = 0, rescanToken = state.rescanToken + 1))
                },
                modifier = Modifier.testTag("slideshow-apply-dir"),
            ) { Text("Apply") }
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val home = System.getProperty("user.home").orEmpty()
            if (home.isNotBlank()) {
                val pictures = Path.of(home, "Pictures").toString()
                val wallpapers = Path.of(home, "Pictures", "Wallpapers").toString()
                SuggestionChip(
                    onClick = {
                        pathDraft = pictures
                        onSet(state.copy(directoryPath = pictures, currentIndex = 0))
                    },
                    label = { Text("Pictures", style = MaterialTheme.typography.labelSmall) },
                )
                SuggestionChip(
                    onClick = {
                        pathDraft = wallpapers
                        onSet(state.copy(directoryPath = wallpapers, currentIndex = 0))
                    },
                    label = { Text("Wallpapers", style = MaterialTheme.typography.labelSmall) },
                )
            }
            TextButton(onClick = { browsing = !browsing }) {
                Text(if (browsing) "Hide browser" else "Browse…")
            }
            TextButton(onClick = { onSet(state.copy(rescanToken = state.rescanToken + 1)) }) {
                Text("Rescan")
            }
        }

        if (browsing) {
            InlineDirectoryBrowser(
                current = browseDir,
                onNavigate = { browseDir = it },
                onChoose = { chosen ->
                    val pathText = chosen.toString()
                    pathDraft = pathText
                    onSet(state.copy(directoryPath = pathText, currentIndex = 0, rescanToken = state.rescanToken + 1))
                    browsing = false
                },
            )
        }

        // Interval selection
        Text("Interval", style = MaterialTheme.typography.bodyMedium)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            IntervalPresets.forEachIndexed { index, (seconds, label) ->
                SegmentedButton(
                    selected = state.intervalSeconds == seconds,
                    onClick = { onSet(state.copy(intervalSeconds = seconds)) },
                    shape = SegmentedButtonDefaults.itemShape(index, IntervalPresets.size),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    icon = {},
                ) {
                    Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                }
            }
        }

        // Scale & Transition
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Scale", style = MaterialTheme.typography.bodyMedium)
            SingleChoiceSegmentedButtonRow {
                SlideshowScaleMode.entries.forEachIndexed { index, mode ->
                    SegmentedButton(
                        selected = state.scaleMode == mode,
                        onClick = { onSet(state.copy(scaleMode = mode)) },
                        shape = SegmentedButtonDefaults.itemShape(index, SlideshowScaleMode.entries.size),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                        icon = {},
                    ) {
                        Text(mode.label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                }
            }
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Transition", style = MaterialTheme.typography.bodyMedium)
            SingleChoiceSegmentedButtonRow {
                SlideshowTransition.entries.forEachIndexed { index, transition ->
                    SegmentedButton(
                        selected = state.transition == transition,
                        onClick = { onSet(state.copy(transition = transition)) },
                        shape = SegmentedButtonDefaults.itemShape(index, SlideshowTransition.entries.size),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        icon = {},
                    ) {
                        Text(transition.label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                }
            }
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Shuffle order", style = MaterialTheme.typography.bodyMedium)
            Switch(
                checked = state.shuffle,
                onCheckedChange = { enabled ->
                    val nextSeed = if (enabled) System.currentTimeMillis() else state.shuffleSeed
                    onSet(state.copy(shuffle = enabled, shuffleSeed = nextSeed, currentIndex = 0))
                },
            )
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Include subfolders", style = MaterialTheme.typography.bodyMedium)
            Switch(
                checked = state.includeSubdirectories,
                onCheckedChange = { include ->
                    onSet(state.copy(includeSubdirectories = include, currentIndex = 0))
                },
            )
        }
    }
}

@Composable
private fun InlineDirectoryBrowser(
    current: Path,
    onNavigate: (Path) -> Unit,
    onChoose: (Path) -> Unit,
) {
    val subdirs = remember(current) {
        runCatching {
            Files.list(current).use { stream ->
                stream
                    .filter { Files.isDirectory(it) && !it.fileName.toString().startsWith(".") }
                    .sorted(Comparator.comparing { it.fileName.toString().lowercase() })
                    .toList()
            }
        }.getOrDefault(emptyList())
    }
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    current.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { onChoose(current) }) {
                    Text("Use folder")
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 160.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                current.parent?.let { parent ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { onNavigate(parent) }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                    ) {
                        Text(".. (Parent folder)", style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (subdirs.isEmpty()) {
                    Text(
                        "No subfolders",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(8.dp),
                    )
                } else {
                    subdirs.forEach { dir ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { onNavigate(dir) }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        ) {
                            Text(
                                dir.fileName.toString(),
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatInterval(seconds: Int): String = when {
    seconds < 60 -> "${seconds}s"
    seconds % 3600 == 0 -> "${seconds / 3600}h"
    seconds % 60 == 0 -> "${seconds / 60}m"
    else -> "${seconds / 60}m ${seconds % 60}s"
}
