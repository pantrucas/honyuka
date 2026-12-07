package app.honyuka.export

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.util.Log
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.content.res.ResourcesCompat
import androidx.documentfile.provider.DocumentFile
import app.honyuka.R
import app.honyuka.data.HonyukaPreferences
import app.honyuka.data.HonyukaStorage
import app.honyuka.model.ChapterEntry
import app.honyuka.model.PageTranslation
import app.honyuka.model.TargetLanguage
import app.honyuka.model.TranslationBlock
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

class RenderedChapterExporter(
    private val context: Context,
    private val storage: HonyukaStorage,
) {
    private companion object {
        const val TAG = "RenderedChapterExporter"
        const val RENDERED_JPEG_QUALITY = 95
        const val MIN_TEXT_SIZE_PX = 10
        const val MAX_TEXT_SIZE_PX = 48

        /** Font range grows with page width so large scans don't get tiny text. */
        const val PAGE_WIDTH_PER_MIN_TEXT_PX = 120
        const val PAGE_WIDTH_PER_MAX_TEXT_PX = 24

        /** Tall OCR columns (vertical Japanese) are widened at most this many times. */
        const val MAX_PLACEMENT_WIDEN_FACTOR = 3f
        /** Text may only nudge one small step away from its own bubble. */
        const val MAX_COLLISION_SHIFT_STEPS = 1
        const val COLLISION_SHIFT_FRACTION = 0.15f
        const val TEXT_COLLISION_PADDING_PX = 6f
        const val LIGHT_REGION_LUMINANCE_THRESHOLD = 220

        /** White lettering on dark art: what counts as a letter pixel, and how much more of it the box needs. */
        const val LIGHT_LETTER_LUMINANCE = 200
        const val LIGHT_LETTER_MIN_SHARE = 0.12f
        const val LIGHT_LETTER_MARGIN = 0.08f
        const val DARK_ART_LUMINANCE = 90

        /** Dark letters with a white outline: light page right around the box, box not mostly dark. */
        const val DARK_CORE_RING_LUMINANCE = 110
        const val DARK_CORE_MAX_DARK_SHARE = 0.45f
        /** Colour spread (max - min channel) above which a pixel in a text box is lettering. */
        const val LETTER_CHROMA = 60
        const val PRECISE_MASK_PADDING_PX = 2

        /** Outside the OCR box, dark shapes bigger than this (in letter heights) are drawing, not text. */
        const val LETTER_MAX_HEIGHT_IN_GLYPHS = 1.8f
        const val LETTER_MAX_WIDTH_IN_GLYPHS = 6f
        const val MIN_BALANCE_WIDTH_PX = 40
        const val BALANCE_WIDTH_STEP_PX = 4
        const val SOFT_OVERLAY_STEPS = 5
        val COLLISION_TEXT_SCALE_FACTORS = floatArrayOf(1f, 0.9f, 0.8f, 0.7f)

        /** Where (as a share of the text box) the box that fits inside a bubble is grown from. */
        val PLACEMENT_SEED_FRACTIONS = floatArrayOf(0.2f, 0.35f, 0.5f, 0.65f, 0.8f)

        /** Translated text is drawn at most this much larger than the original lettering. */
        const val MAX_SIZE_VS_ORIGINAL = 1.12f

        /** Visible height of a capital in manga_master_bb as a fraction of the text size (H: -55..670 / 1000). */
        const val FONT_CAP_HEIGHT_RATIO = 0.72f

        /** Max pixel gap between two blocks to merge them at render time. */
        const val RENDER_MERGE_GAP_PX = 15f

        const val COMIC_INFO_FILE = "ComicInfo.xml"
        const val COVER_WIDTH_PX = 600f

        /** Image types Mihon's ImageUtil recognises by extension. */
        val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "avif", "heif", "heic", "jxl", "bmp")
    }

    /** Manga Master BB (manga lettering, has ¡ ¿ — and accents); comic_book covers anything else. */
    private val translationTypeface: Typeface = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val main = android.graphics.fonts.FontFamily.Builder(
                android.graphics.fonts.Font.Builder(context.resources, R.font.manga_master_bb).build(),
            ).build()
            val fallback = android.graphics.fonts.FontFamily.Builder(
                android.graphics.fonts.Font.Builder(context.resources, R.font.comic_book).build(),
            ).build()
            Typeface.CustomFallbackBuilder(main).addCustomFallback(fallback).build()
        } else {
            null
        }
    }.onFailure { android.util.Log.w("HonyukaRender", "Font fallback chain failed", it) }
        .getOrNull() ?: ResourcesCompat.getFont(context, R.font.manga_master_bb) ?: Typeface.DEFAULT_BOLD

    /**
     * Renders the chapter into `local/<manga> (Honyuka)/<chapter>.cbz` — the layout
     * Mihon's Local Source reads. Also keeps the manga folder's `ComicInfo.xml`
     * and `cover.jpg` in sync so Mihon shows the right title and cover.
     *
     * @param translatorLabel engine name for ComicInfo's Translator (null on re-render)
     */
    fun exportToLocalSource(
        chapter: ChapterEntry,
        translations: Map<String, PageTranslation>,
        translatorLabel: String? = null,
        targetLanguage: TargetLanguage? = null,
    ) {
        if (translations.isEmpty()) return

        val sourceChapter = requireNotNull(storage.resolveOriginalChapterDocument(chapter)) {
            "Unable to locate the original chapter in downloads."
        }
        val metadata = ExportMetadata(
            seriesTitle = storage.localSeriesTitle(chapter),
            fallbackChapterTitle = readableChapterTitle(chapter.chapterBaseName),
            translator = buildString {
                append("Honyuka")
                if (translatorLabel != null) {
                    append(" (")
                    append(translatorLabel)
                    if (targetLanguage != null) append(" → ${targetLanguage.label}")
                    append(')')
                }
            },
        )

        val localTarget = storage.prepareLocalSourceExportTarget(chapter)
        val result = writeArchive(localTarget, translations, metadata) { addEntry ->
            if (chapter.isCbz) {
                readArchiveEntries(sourceChapter, addEntry)
            } else {
                readDirectoryEntries(sourceChapter, "", addEntry)
            }
        }

        // Mihon prefers a top-level ComicInfo.xml over the chapter's copy, so keep it
        // pointing at the "(Honyuka)" title (older exports let it copy the original).
        storage.writeLocalMangaFile(chapter, COMIC_INFO_FILE, result.comicInfo.toByteArray(Charsets.UTF_8))
        updateCover(chapter, result.firstPageBytes)
    }

    /**
     * Mihon shows `cover.jpg` in the library. Use the manga's original cover (its link is in
     * Mihon's backup) and replace the first-page cover older versions made, once per manga:
     * after that it is left alone, so a cover the user picks in Mihon stays. Without the
     * original (no backup, no internet), the first page is used until it can be fetched.
     */
    private fun updateCover(chapter: ChapterEntry, firstPageBytes: ByteArray?) {
        val preferences = HonyukaPreferences(context)
        if (chapter.mangaName in preferences.originalCoverMangas()) return
        val original = runCatching { storage.originalCoverUrl(chapter)?.let(::downloadImage)?.let(::buildCoverBytes) }
            .onFailure { Log.w(TAG, "Original cover not available for ${chapter.mangaName}", it) }
            .getOrNull()
        if (original != null) {
            storage.writeLocalMangaFile(chapter, "cover.jpg", original)
            preferences.markOriginalCover(chapter.mangaName)
            return
        }
        if (!storage.hasLocalCover(chapter)) {
            firstPageBytes?.let { pageBytes ->
                storage.writeLocalMangaFileIfMissing(chapter, "cover.jpg") { buildCoverBytes(pageBytes) }
            }
        }
    }

    private fun downloadImage(url: String): ByteArray? {
        val connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        return try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131 Mobile Safari/537.36")
            if (connection.responseCode !in 200..299) return null
            connection.inputStream.use { it.readBytes() }.takeIf { it.size > 1024 }
        } finally {
            connection.disconnect()
        }
    }

    private fun readArchiveEntries(
        sourceArchive: DocumentFile,
        addEntry: (path: String, bytes: ByteArray) -> Unit,
    ) {
        val tempInput = File.createTempFile("honyuka-source-", ".cbz", context.cacheDir)
        try {
            context.contentResolver.openInputStream(sourceArchive.uri).use { input ->
                requireNotNull(input) { "Unable to open chapter archive." }
                tempInput.outputStream().use { output -> input.copyTo(output) }
            }
            ZipFile(tempInput).use { zipFile ->
                zipFile.entries().asSequence()
                    .filterNot { it.isDirectory }
                    .forEach { entry ->
                        addEntry(entry.name, zipFile.getInputStream(entry).use { it.readBytes() })
                    }
            }
        } finally {
            tempInput.delete()
        }
    }

    private fun readDirectoryEntries(
        directory: DocumentFile,
        prefix: String,
        addEntry: (path: String, bytes: ByteArray) -> Unit,
    ) {
        directory.listFiles().forEach { child ->
            val name = child.name.orEmpty()
            when {
                // Skip hidden files such as Mihon's `.nomedia`.
                name.isEmpty() || name.startsWith(".") -> Unit
                child.isDirectory -> readDirectoryEntries(child, "$prefix$name/", addEntry)
                child.isFile -> {
                    val bytes = context.contentResolver.openInputStream(child.uri).use { input ->
                        requireNotNull(input) { "Unable to open source page $name." }
                        input.readBytes()
                    }
                    addEntry("$prefix$name", bytes)
                }
            }
        }
    }

    /**
     * Writes a CBZ to [targetArchive]. [collect] feeds every source file through
     * `addEntry(path, bytes)`: translated pages are rendered, `ComicInfo.xml` is
     * rewritten (or created), and duplicate entry names — e.g. `001.webp` and
     * `001.png` both rendering to `001.png` — are skipped instead of crashing.
     */
    private fun writeArchive(
        targetArchive: DocumentFile,
        translations: Map<String, PageTranslation>,
        metadata: ExportMetadata,
        collect: (addEntry: (path: String, bytes: ByteArray) -> Unit) -> Unit,
    ): ArchiveExportResult {
        val tempOutput = File.createTempFile("honyuka-rendered-", ".cbz", context.cacheDir)
        try {
            var originalComicInfo: String? = null
            var firstPage: Pair<String, ByteArray>? = null
            val writtenNames = HashSet<String>()

            ZipOutputStream(tempOutput.outputStream()).use { zipOutput ->
                collect { path, bytes ->
                    val leafName = path.substringAfterLast('/')
                    if (leafName.equals(COMIC_INFO_FILE, ignoreCase = true)) {
                        if (originalComicInfo == null) originalComicInfo = bytes.toString(Charsets.UTF_8)
                        return@collect
                    }

                    val pageKey = leafName.trim()
                    val pageTranslation = translations[pageKey]
                    val rendered = if (pageTranslation != null) {
                        renderPage(bytes, leafName, pageTranslation)
                    } else {
                        RenderedPage(leafName, bytes)
                    }
                    val entryName = replaceLeafName(path, rendered.fileName)
                    if (!writtenNames.add(entryName.lowercase(Locale.ROOT))) return@collect

                    zipOutput.putNextEntry(ZipEntry(entryName))
                    zipOutput.write(rendered.bytes)
                    zipOutput.closeEntry()

                    if (isImageFileName(rendered.fileName)) {
                        val current = firstPage
                        if (current == null || entryName.compareTo(current.first, ignoreCase = true) < 0) {
                            firstPage = entryName to rendered.bytes
                        }
                    }
                }

                val comicInfo = buildComicInfo(originalComicInfo, metadata)
                zipOutput.putNextEntry(ZipEntry(COMIC_INFO_FILE))
                zipOutput.write(comicInfo.toByteArray(Charsets.UTF_8))
                zipOutput.closeEntry()

                context.contentResolver.openOutputStream(targetArchive.uri, "wt").use { output ->
                    requireNotNull(output) { "Unable to write local source export archive." }
                    zipOutput.finish()
                    tempOutput.inputStream().use { input -> input.copyTo(output) }
                }
                return ArchiveExportResult(comicInfo, firstPage?.second)
            }
        } finally {
            tempOutput.delete()
        }
    }

    /**
     * Rewrites ComicInfo.xml so Mihon groups the chapter under "<manga> (Honyuka)"
     * and credits the translator. Other fields (Title, Number, Summary, Genre…)
     * are kept; a minimal file is created if the source had none.
     */
    private fun buildComicInfo(original: String?, metadata: ExportMetadata): String {
        val base = original
            ?.takeIf { it.contains("</ComicInfo>") }
            ?: ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                "<ComicInfo xmlns:xsd=\"http://www.w3.org/2001/XMLSchema\" " +
                "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">\n" +
                "  <Title>${xmlEscape(metadata.fallbackChapterTitle)}</Title>\n" +
                "</ComicInfo>\n")

        // Keep the original scanlator (Mihon shows Translator as the chapter's
        // scanlator) and append Honyuka, replacing any credit from an earlier export.
        val existingTranslator = Regex("<Translator>(.*?)</Translator>", RegexOption.DOT_MATCHES_ALL)
            .find(base)?.groupValues?.get(1).orEmpty()
            .substringBefore("Honyuka")
            .trim().trimEnd(',').trim()
        val translatorXml = listOf(existingTranslator, xmlEscape(metadata.translator))
            .filter { it.isNotBlank() }
            .joinToString(", ")

        val withSeries = setXmlElement(base, "Series", xmlEscape(metadata.seriesTitle))
        return setXmlElement(withSeries, "Translator", translatorXml)
    }

    /** Sets `<tag>content</tag>` (content already XML-escaped), adding it if missing. */
    private fun setXmlElement(xml: String, tag: String, content: String): String {
        val pattern = Regex("<$tag>.*?</$tag>|<$tag\\s*/>", RegexOption.DOT_MATCHES_ALL)
        return if (pattern.containsMatchIn(xml)) {
            pattern.replaceFirst(xml, Regex.escapeReplacement("<$tag>$content</$tag>"))
        } else {
            xml.replaceFirst("</ComicInfo>", "  <$tag>$content</$tag>\n</ComicInfo>")
        }
    }

    private fun xmlEscape(value: String): String {
        return value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }

    /** Mihon folder names look like `<scanlator>_<chapter>_<6-char hash>`; drop the hash. */
    private fun readableChapterTitle(chapterBaseName: String): String {
        return chapterBaseName.replace(Regex("_[0-9a-f]{6}$"), "").ifBlank { chapterBaseName }
    }

    /** A ~600px-wide JPEG of the first page for Mihon's library grid. */
    private fun buildCoverBytes(pageBytes: ByteArray): ByteArray? {
        val bitmap = runCatching { decodeBitmap(pageBytes, "cover") }.getOrNull() ?: return null
        return try {
            val scale = min(1f, COVER_WIDTH_PX / bitmap.width.toFloat())
            val scaled = if (scale < 1f) {
                Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).roundToInt(), (bitmap.height * scale).roundToInt(), true)
            } else {
                bitmap
            }
            try {
                ByteArrayOutputStream().use { output ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, 90, output)
                    output.toByteArray()
                }
            } finally {
                if (scaled != bitmap) scaled.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun isImageFileName(name: String): Boolean {
        val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return extension in IMAGE_EXTENSIONS
    }

    /** The page as it will look translated (any image format), without writing the chapter. */
    fun previewPage(originalBytes: ByteArray, pageName: String, translation: PageTranslation): ByteArray =
        renderPage(originalBytes, pageName, translation).bytes

    /** The rendered page plus where each translation was drawn (for the leftover check). */
    fun previewWithText(
        originalBytes: ByteArray,
        pageName: String,
        translation: PageTranslation,
    ): Pair<ByteArray, List<DrawnText>> = renderPage(originalBytes, pageName, translation).let { it.bytes to it.drawn }

    /**
     * One translation as drawn: [textRect] holds the new text; [area] is what was cleaned
     * (the whole bubble when [inBubble], otherwise the box around the original text).
     */
    class DrawnText(
        val text: String,
        val textRect: RectF,
        val area: RectF,
        val inBubble: Boolean,
    )

    private fun renderPage(
        originalBytes: ByteArray,
        pageName: String,
        translation: PageTranslation,
    ): RenderedPage {
        // "keep" bubbles (sound effects, names) stay as drawn; untranslated ones are left
        // alone rather than blanked. "erase" bubbles are cleaned but get no text.
        val drawableBlocks = translation.blocks.filter { block ->
            block.mode != TranslationBlock.MODE_KEEP && !block.needsTranslation()
        }
        if (drawableBlocks.isEmpty()) {
            return RenderedPage(pageName, originalBytes)
        }

        val sourceBitmap = runCatching { decodeBitmap(originalBytes, pageName) }.getOrElse { error ->
            Log.w(TAG, "Keeping original page; could not decode $pageName", error)
            return RenderedPage(pageName, originalBytes)
        }
        val bitmap = sourceBitmap.copy(Bitmap.Config.ARGB_8888, true)
        if (bitmap != sourceBitmap) {
            sourceBitmap.recycle()
        }

        val outputFormat = outputFormatForPage(pageName)
        try {
            val canvas = Canvas(bitmap)
            val bubbles = BubbleCache(
                BubbleFinder.luminance(bitmap),
                bitmap.width,
                bitmap.height,
                textBoxesOf(translation.blocks),
            )
            // Sound effects kept as drawn and lines not translated yet must survive bubble cleanup.
            val protectedRects = translation.blocks
                .filter { it.mode == TranslationBlock.MODE_KEEP || it.needsTranslation() }
                .map { RectF(it.x - 2f, it.y - 2f, it.x + it.width + 2f, it.y + it.height + 2f) }
            val mergedBlocks = mergeOverlappingRenderBlocks(mergeSameBubbleBlocks(drawableBlocks, bubbles))
            val narrationBoxes = HonyukaPreferences(context).narrationBoxes()
            val renderPlans = buildRenderPlans(mergedBlocks, bitmap.width, bitmap.height, bitmap, bubbles, narrationBoxes)
            renderPlans.forEach { plan -> cleanupSourceText(bitmap, canvas, plan, protectedRects) }
            renderPlans.filter { it.hasText }.forEach { plan -> drawTranslationBackground(canvas, plan) }
            renderPlans.filter { it.hasText }.forEach { plan -> drawTranslationText(canvas, plan) }
            return RenderedPage(
                fileName = translatedPageName(pageName, outputFormat),
                bytes = compressBitmap(bitmap, outputFormat),
                drawn = renderPlans.map { plan ->
                    DrawnText(
                        text = if (plan.hasText) plan.fillLayout.text.toString() else "",
                        textRect = RectF(plan.occupiedTextRect),
                        area = plan.bubble?.let {
                            RectF(it.left.toFloat(), it.top.toFloat(), it.right.toFloat(), it.bottom.toFloat())
                        } ?: RectF(plan.cleanupRect),
                        inBubble = plan.bubble != null,
                    )
                },
            )
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Merges translation blocks whose bounding boxes overlap or are very close
     * (within RENDER_MERGE_GAP_PX pixels). This prevents adjacent narrow blocks
     * from rendering English text in unreadable vertical columns — instead they
     * are combined into a single wider region.
     */
    private fun mergeOverlappingRenderBlocks(
        blocks: List<TranslationBlock>,
    ): List<TranslationBlock> {
        if (blocks.size <= 1) return blocks

        val merged = mutableListOf<TranslationBlock>()
        val used = BooleanArray(blocks.size)

        for (i in blocks.indices) {
            if (used[i]) continue
            var current = blocks[i]
            used[i] = true
            var changed = true
            while (changed) {
                changed = false
                for (j in blocks.indices) {
                    if (used[j]) continue
                    if (renderRectsOverlapOrClose(current, blocks[j])) {
                        current = mergeRenderBlocks(current, blocks[j])
                        used[j] = true
                        changed = true
                    }
                }
            }
            merged += current
        }
        return merged
    }

    private fun renderRectsOverlapOrClose(
        a: TranslationBlock,
        b: TranslationBlock,
    ): Boolean {
        val gap = RENDER_MERGE_GAP_PX
        val aLeft = a.x - gap
        val aTop = a.y - gap
        val aRight = a.x + a.width + gap
        val aBottom = a.y + a.height + gap
        return !(b.x + b.width < aLeft || b.x > aRight || b.y + b.height < aTop || b.y > aBottom)
    }

    private fun mergeRenderBlocks(
        a: TranslationBlock,
        b: TranslationBlock,
    ): TranslationBlock {
        val newX = min(a.x, b.x)
        val newY = min(a.y, b.y)
        val newRight = max(a.x + a.width, b.x + b.width)
        val newBottom = max(a.y + a.height, b.y + b.height)
        // Combine translations with line break to preserve readability
        val combinedTranslation = if (a.y <= b.y) {
            listOf(a.translation, b.translation)
        } else {
            listOf(b.translation, a.translation)
        }.filter { it.isNotBlank() }.joinToString(" ")
        return TranslationBlock(
            text = "${a.text} ${b.text}",
            translation = combinedTranslation.trim(),
            width = newRight - newX,
            height = newBottom - newY,
            x = newX,
            y = newY,
            symHeight = max(a.symHeight, b.symHeight),
            symWidth = max(a.symWidth, b.symWidth),
            angle = a.angle,
            mode = if (combinedTranslation.isBlank()) TranslationBlock.MODE_ERASE else "",
            look = if (a.look == TranslationBlock.LOOK_OUTLINED || b.look == TranslationBlock.LOOK_OUTLINED) {
                TranslationBlock.LOOK_OUTLINED
            } else {
                ""
            },
        )
    }

    /**
     * OCR often splits one bubble into pieces ("THE" / "WORLD?!"). Pieces in the same bubble
     * that sit right above or below each other are joined, so the translation is laid out
     * once across the bubble instead of in scattered little boxes.
     */
    private fun mergeSameBubbleBlocks(
        blocks: List<TranslationBlock>,
        bubbles: BubbleCache,
    ): List<TranslationBlock> = mergeSameBubble(blocks, bubbles) { a, b -> mergeRenderBlocks(a, b) }

    private fun buildRenderPlans(
        blocks: List<TranslationBlock>,
        pageWidth: Int,
        pageHeight: Int,
        sampleBitmap: Bitmap,
        bubbles: BubbleCache? = null,
        narrationBoxes: Boolean = false,
    ): List<RenderedBlockPlan> {
        val plans = mutableListOf<RenderedBlockPlan>()
        val occupiedTextRegions = mutableListOf<RectF>()
        val bubbleOf = blocks.map { block -> if (block.look == TranslationBlock.LOOK_OUTLINED) null else bubbles?.of(block) }
        blocks.forEachIndexed { index, block ->
            val bubble = bubbleOf[index]
            // Other texts sharing this bubble (two joined bubbles): keep out of their spot.
            val neighbours = if (bubble == null) emptyList() else blocks.indices
                .filter { it != index && bubbleOf[it] === bubble && blocks[it].translation.isNotBlank() }
                .map { blockRect(blocks[it]) }
            buildCollisionAwarePlan(
                block, pageWidth, pageHeight, occupiedTextRegions, sampleBitmap, bubble, neighbours, narrationBoxes,
            )?.let { plan ->
                plans += plan
                occupiedTextRegions += plan.occupiedTextRect
            }
        }
        return plans
    }

    private fun buildCollisionAwarePlan(
        block: TranslationBlock,
        pageWidth: Int,
        pageHeight: Int,
        occupiedTextRegions: List<RectF>,
        sampleBitmap: Bitmap,
        bubble: Bubble? = null,
        neighbours: List<RectF> = emptyList(),
        narrationBoxes: Boolean = false,
    ): RenderedBlockPlan? {
        val cleanupRect = buildCleanupRect(block)
        val sampledStyle = sampleRegionStyle(sampleBitmap, cleanupRect)
        val lightLetters = bubble == null && (
            block.look == TranslationBlock.LOOK_OUTLINED ||
                (!sampledStyle.isLightBackground && hasLightLetters(sampleBitmap, blockRect(block), cleanupRect))
            )
        val regionStyle = if (lightLetters) {
            lightLetterStyle(sampleBitmap, cleanupRect, sampledStyle, block, narrationBoxes)
        } else {
            sampledStyle
        }
        if (block.translation.isBlank()) {
            // Its words were moved into a neighbouring bubble: erase only.
            return cleanupOnlyPlan(cleanupRect, regionStyle, block).copy(bubble = bubble, textRect = blockRect(block))
        }

        val placementRect = bubble?.let { keepClearOf(bubblePlacementRect(block, it), neighbours, block) }
            ?: buildPlacementRect(block)
        val candidateDeltas = buildCandidateDeltas(
            basePlacementRect = placementRect,
            block = block,
            pageWidth = pageWidth,
            pageHeight = pageHeight,
        )

        var bestPlan: RenderedBlockPlan? = null
        var bestOverlapArea = Float.POSITIVE_INFINITY

        // Shrink first, move last: text stays in its own bubble whenever possible.
        candidateDeltas.forEach { (dx, dy) ->
            COLLISION_TEXT_SCALE_FACTORS.forEach { textScale ->
                val plan = buildBlockPlan(
                    block = block,
                    pageWidth = pageWidth,
                    pageHeight = pageHeight,
                    cleanupRect = cleanupRect,
                    placementRect = placementRect.shifted(dx, dy),
                    textScale = textScale,
                    style = regionStyle,
                ).copy(bubble = bubble, textRect = blockRect(block))
                val overlapArea = occupiedTextRegions.sumOf { occupied ->
                    plan.occupiedTextRect.overlapAreaWith(occupied).toDouble()
                }.toFloat()
                if (overlapArea <= 0f) return plan
                if (overlapArea < bestOverlapArea) {
                    bestOverlapArea = overlapArea
                    bestPlan = plan
                }
            }
        }

        return bestPlan
    }

    private fun cleanupOnlyPlan(
        cleanupRect: RectF,
        style: RegionRenderStyle,
        block: TranslationBlock,
    ): RenderedBlockPlan {
        val empty = createLayout("", baseTextPaint(10f, style.textColor, 0f, Paint.Style.FILL), 1, 0f)
        return RenderedBlockPlan(
            cleanupRect = cleanupRect,
            backgroundRect = RectF(),
            contentRect = RectF(),
            angle = 0f,
            pivotX = 0f,
            pivotY = 0f,
            fillLayout = empty,
            strokeLayout = empty,
            textX = 0f,
            textY = 0f,
            occupiedTextRect = RectF(),
            style = style,
            hasText = false,
            glyphHeight = glyphHeightFor(block, style),
        )
    }

    /** Height of one original capital letter, robust to a tiny first symbol such as "…". */
    private fun originalGlyphHeight(block: TranslationBlock): Float = letterHeight(block)

    /**
     * Letter height for text over the art: boxes drawn by Claude often hold several lines
     * with few line breaks, which makes [letterHeight] far too big; the symbol height caps it.
     */
    private fun artGlyphHeight(block: TranslationBlock): Float {
        val estimate = letterHeight(block)
        return if (block.symHeight > 0f) min(estimate, block.symHeight * 1.5f) else estimate
    }

    private fun glyphHeightFor(block: TranslationBlock, style: RegionRenderStyle): Float =
        if (style.lightLetters) artGlyphHeight(block) else originalGlyphHeight(block)

    private fun buildBlockPlan(
        block: TranslationBlock,
        pageWidth: Int,
        pageHeight: Int,
        cleanupRect: RectF,
        placementRect: RectF,
        textScale: Float,
        style: RegionRenderStyle,
    ): RenderedBlockPlan {
        val angle = if (block.angle > 85f) 0f else block.angle
        val contentRect = buildContentRect(placementRect)
        val contentWidth = max(ceil(contentRect.width()).toInt(), 1)
        val contentHeight = max(ceil(contentRect.height()).toInt(), 1)
        val textSpec = buildBestFitTextSpec(
            text = block.translation.uppercase(Locale.ROOT),
            width = contentWidth,
            height = contentHeight,
            textScale = textScale,
            style = style,
            pageWidth = pageWidth,
            originalSize = glyphHeightFor(block, style) / FONT_CAP_HEIGHT_RATIO,
        )
        val textX = contentRect.left
        // Centred on the bubble even when the text is taller than it (spills evenly above and
        // below instead of only downward), and never past the page edges.
        val layoutHeight = textSpec.fillLayout.height.toFloat()
        val textY = (contentRect.top + (contentRect.height() - layoutHeight) / 2f)
            .coerceAtMost(pageHeight - layoutHeight - 2f)
            .coerceAtLeast(2f)
        val actualTextBounds = buildActualTextBounds(contentRect, textY, textSpec.fillLayout)
        val backgroundPadding = max(4f, textSpec.textSize * 0.18f)
        val backgroundRect = actualTextBounds.expanded(backgroundPadding)
        val pivotX = placementRect.centerX()
        val pivotY = placementRect.centerY()
        val occupiedTextRect = rotatedBounds(
            rect = backgroundRect.expanded(TEXT_COLLISION_PADDING_PX),
            angle = angle,
            pivotX = pivotX,
            pivotY = pivotY,
        )

        return RenderedBlockPlan(
            cleanupRect = cleanupRect,
            backgroundRect = backgroundRect,
            contentRect = contentRect,
            angle = angle,
            pivotX = pivotX,
            pivotY = pivotY,
            fillLayout = textSpec.fillLayout,
            strokeLayout = textSpec.strokeLayout,
            textX = textX,
            textY = textY,
            occupiedTextRect = occupiedTextRect,
            style = style,
            glyphHeight = glyphHeightFor(block, style),
            glowLayout = buildGlowLayout(textSpec, style),
        )
    }

    /**
     * The biggest box around the text that still fits in its bubble, minus a margin, so the
     * translation uses the bubble's width instead of the few lines OCR happened to read.
     */
    private fun bubblePlacementRect(block: TranslationBlock, bubble: Bubble): RectF {
        val margin = max(3f, originalGlyphHeight(block) * 0.35f)
        // OCR boxes sometimes poke past the bubble's outline (a slanted or spiky edge). Grow from
        // the middle of the text instead, so the box stays inside the bubble and the text does
        // not cover the outline. If that box comes out much smaller than the text, keep the old way.
        // Odd shapes (two joined bubbles, a narrow top) give a small box from the very middle,
        // so try several starting points across the text. Keep the box that best covers this
        // text's own spot: in two joined bubbles each text then stays in its own half instead
        // of both landing in the middle.
        val glyph = originalGlyphHeight(block)
        val seed = max(2, (glyph / 2f).roundToInt())
        val own = RectF(block.x - glyph, block.y - glyph, block.x + block.width + glyph, block.y + block.height + glyph)
        fun fit(rect: RectF): Float {
            val shared = RectF(rect)
            val overlap = if (shared.intersect(own)) shared.width() * shared.height() else 0f
            return 2f * overlap - rect.width() * rect.height()
        }
        var best: RectF? = null
        var bestFit = 0f
        for (fy in PLACEMENT_SEED_FRACTIONS) {
            for (fx in PLACEMENT_SEED_FRACTIONS) {
                val sx = (block.x + block.width * fx).roundToInt()
                val sy = (block.y + block.height * fy).roundToInt()
                if (!bubble.contains(sx, sy)) continue
                val grown = bubble.growInside(sx - seed, sy - seed, sx + seed, sy + seed)
                val inner = RectF(grown[0] + margin, grown[1] + margin, grown[2] - margin, grown[3] - margin)
                if (inner.width() <= 0f || inner.height() <= 0f) continue
                val score = fit(inner)
                val current = best
                if (current == null || score > bestFit ||
                    (score == bestFit && inner.width() * inner.height() > current.width() * current.height())
                ) {
                    best = inner
                    bestFit = score
                }
            }
        }
        best?.let { inner ->
            if (inner.width() * inner.height() >= block.width * block.height * 0.25f) return inner
        }
        // Old way, but never wider than the bubble: the text box may poke past its outline.
        val grown = bubble.growInside(
            block.x.toInt(),
            block.y.toInt(),
            (block.x + block.width).roundToInt(),
            (block.y + block.height).roundToInt(),
        )
        val union = RectF(
            min(grown[0] + margin, block.x),
            min(grown[1] + margin, block.y),
            max(grown[2] - margin, block.x + block.width),
            max(grown[3] - margin, block.y + block.height),
        )
        val clipped = RectF(union)
        if (clipped.intersect(bubble.left + margin, bubble.top + margin, bubble.right - margin, bubble.bottom - margin)) {
            val current = best
            if (current == null || clipped.width() * clipped.height() > current.width() * current.height() * 2f) return clipped
        }
        return best ?: union
    }

    /**
     * Cuts [rect] back so it stays off the other texts of the same bubble ([neighbours]): on
     * each overlap, the side cut that keeps the most room wins. Without it, two texts in joined
     * bubbles collide and one of them gets shrunk.
     */
    private fun keepClearOf(rect: RectF, neighbours: List<RectF>, block: TranslationBlock): RectF {
        if (neighbours.isEmpty()) return rect
        val pad = max(3f, originalGlyphHeight(block) * 0.3f)
        val minArea = block.width * block.height * 0.25f
        var result = RectF(rect)
        for (other in neighbours) {
            if (!RectF.intersects(result, other)) continue
            val cuts = listOf(
                RectF(result.left, result.top, min(result.right, other.left - pad), result.bottom),
                RectF(max(result.left, other.right + pad), result.top, result.right, result.bottom),
                RectF(result.left, result.top, result.right, min(result.bottom, other.top - pad)),
                RectF(result.left, max(result.top, other.bottom + pad), result.right, result.bottom),
            ).filter { it.width() > 0f && it.height() > 0f }
            val roomiest = cuts.maxByOrNull { it.width() * it.height() } ?: continue
            if (roomiest.width() * roomiest.height() >= minArea) result = roomiest
        }
        return result
    }

    /** Repaints the bubble's paper over every letter in it, read by OCR or not. */
    private fun paintBubble(
        bitmap: Bitmap,
        bubble: Bubble,
        color: Int,
        protectedRects: List<RectF>,
    ) {
        val pixels = IntArray(bubble.width * bubble.height)
        bitmap.getPixels(pixels, 0, bubble.width, bubble.left, bubble.top, bubble.width, bubble.height)
        val guards = protectedRects.filter { rect ->
            rect.right >= bubble.left && rect.left <= bubble.right && rect.bottom >= bubble.top && rect.top <= bubble.bottom
        }
        for (y in 0 until bubble.height) {
            val py = (bubble.top + y).toFloat()
            for (x in 0 until bubble.width) {
                val i = y * bubble.width + x
                if (!bubble.paint[i]) continue
                val px = (bubble.left + x).toFloat()
                if (guards.any { px >= it.left && px <= it.right && py >= it.top && py <= it.bottom }) continue
                pixels[i] = color
            }
        }
        bitmap.setPixels(pixels, 0, bubble.width, bubble.left, bubble.top, bubble.width, bubble.height)
    }

    private fun cleanupSourceText(
        bitmap: Bitmap,
        canvas: Canvas,
        plan: RenderedBlockPlan,
        protectedRects: List<RectF> = emptyList(),
    ) {
        plan.bubble?.let { bubble ->
            val paper = if (plan.style.isLightBackground) plan.style.cleanupColor else Color.WHITE
            paintBubble(bitmap, bubble, paper, protectedRects)
            return
        }
        if (plan.style.lightLetters) {
            coverOldLetters(bitmap, plan)
        } else if (plan.style.isLightBackground) {
            eraseDarkTextPixels(
                bitmap,
                plan.cleanupRect,
                plan.textRect,
                plan.style.cleanupColor,
                plan.style.referenceLuminance,
                plan.glyphHeight,
            )
        } else {
            drawSoftCleanupOverlay(canvas, plan.cleanupRect, plan.style.cleanupColor)
        }
    }

    /**
     * Wipes the original lettering where no bubble was found. Inside the OCR box ([textRect])
     * every dark pixel goes, because letters there may overlap the drawing. In the margin
     * around it only letter-sized marks go: bubble outlines, hair and other lines that run
     * through the margin (bigger than a letter, or leaving the area) stay, so the cleanup no
     * longer cuts a white rectangle out of the art.
     */
    private fun eraseDarkTextPixels(
        bitmap: Bitmap,
        cleanupRect: RectF,
        textRect: RectF,
        cleanupColor: Int,
        referenceLuminance: Int,
        glyphHeight: Float,
    ) {
        // Letters often poke a little past the OCR box (the arms of an E): take at least
        // 0.6 letter heights around it, or their tips survive as stray marks.
        val reach = (max(glyphHeight, 4f) * 0.6f).coerceAtMost(40f)
        val area = RectF(cleanupRect).apply {
            if (!textRect.isEmpty) union(RectF(textRect).apply { inset(-reach, -reach) })
        }
        val clippedRect = clampRectToBitmap(area, bitmap.width, bitmap.height)
        if (clippedRect.isEmpty) return

        val width = clippedRect.width()
        val height = clippedRect.height()
        if (width <= 0 || height <= 0) return

        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, clippedRect.left, clippedRect.top, width, height)

        // Catch the light-grey anti-aliased letter edges too, then paint every hit solid:
        // half-blended pixels are what left the "ghost" letters behind.
        val darkThreshold = (referenceLuminance - 14).coerceIn(32, 236)
        val mask = BooleanArray(pixels.size)
        pixels.indices.forEach { index ->
            mask[index] = luminanceOf(pixels[index]) <= darkThreshold
        }
        val art = artInMargin(mask, width, height, clippedRect, textRect, glyphHeight)
        for (index in mask.indices) if (art[index]) mask[index] = false
        val radius = (glyphHeight * 0.08f).roundToInt().coerceIn(1, 3)
        var expandedMask = mask
        repeat(radius) { expandedMask = dilateMask(expandedMask, width, height) }
        pixels.indices.forEach { index ->
            if (expandedMask[index] && !art[index]) pixels[index] = cleanupColor
        }

        bitmap.setPixels(pixels, 0, width, clippedRect.left, clippedRect.top, width, height)
    }

    /**
     * Dark pixels of [mask] (local to [area]) that belong to drawing rather than lettering and
     * lie outside [textRect]: shapes taller or wider than a few letters, or reaching the edge
     * of [area] (they continue beyond it, like a bubble outline).
     */
    private fun artInMargin(
        mask: BooleanArray,
        width: Int,
        height: Int,
        area: Rect,
        textRect: RectF,
        glyphHeight: Float,
    ): BooleanArray {
        val art = BooleanArray(mask.size)
        if (textRect.isEmpty) return art
        val maxHeight = max(glyphHeight, 4f) * LETTER_MAX_HEIGHT_IN_GLYPHS
        val maxWidth = max(glyphHeight, 4f) * LETTER_MAX_WIDTH_IN_GLYPHS
        val seen = BooleanArray(mask.size)
        val queue = IntArray(mask.size)
        for (start in mask.indices) {
            if (!mask[start] || seen[start]) continue
            var head = 0
            var tail = 0
            seen[start] = true
            queue[tail++] = start
            var minX = width
            var minY = height
            var maxX = -1
            var maxY = -1
            var reachesEdge = false
            while (head < tail) {
                val i = queue[head++]
                val x = i % width
                val y = i / width
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                if (x == 0 || y == 0 || x == width - 1 || y == height - 1) reachesEdge = true
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx !in 0 until width || ny !in 0 until height) continue
                    val ni = ny * width + nx
                    if (mask[ni] && !seen[ni]) {
                        seen[ni] = true
                        queue[tail++] = ni
                    }
                }
            }
            val drawing = reachesEdge || maxY - minY + 1 > maxHeight || maxX - minX + 1 > maxWidth
            if (!drawing) continue
            for (k in 0 until tail) {
                val i = queue[k]
                val px = area.left + i % width + 0.5f
                val py = area.top + i / width + 0.5f
                if (!textRect.contains(px, py)) art[i] = true
            }
        }
        return art
    }

    /**
     * True when the letters inside [textRect] are lighter than the art around them (white
     * text on a dark panel or with a black outline): the box holds clearly more near-white
     * pixels than the margin around it.
     */
    private fun hasLightLetters(bitmap: Bitmap, textRect: RectF, cleanupRect: RectF): Boolean {
        val area = clampRectToBitmap(cleanupRect, bitmap.width, bitmap.height)
        if (area.isEmpty) return false
        val pixels = IntArray(area.width() * area.height())
        bitmap.getPixels(pixels, 0, area.width(), area.left, area.top, area.width(), area.height())
        var inside = 0
        var insideLight = 0
        var ring = 0
        var ringLight = 0
        for (y in 0 until area.height()) {
            for (x in 0 until area.width()) {
                val light = luminanceOf(pixels[y * area.width() + x]) >= LIGHT_LETTER_LUMINANCE
                if (textRect.contains(area.left + x + 0.5f, area.top + y + 0.5f)) {
                    inside++
                    if (light) insideLight++
                } else {
                    ring++
                    if (light) ringLight++
                }
            }
        }
        if (inside == 0) return false
        val insideShare = insideLight.toFloat() / inside
        val ringShare = if (ring == 0) 0f else ringLight.toFloat() / ring
        return insideShare >= LIGHT_LETTER_MIN_SHARE && insideShare > ringShare + LIGHT_LETTER_MARGIN
    }

    /**
     * Outlined text over the art. Keeps the original look (white letters with a black outline,
     * or black letters with a white one), or a white narration box when [narrationBox] is on.
     * [RegionRenderStyle.cleanupColor] is the darkest tone of the art around it, used to hide
     * old white letters.
     */
    private fun lightLetterStyle(
        bitmap: Bitmap,
        cleanupRect: RectF,
        sampled: RegionRenderStyle,
        block: TranslationBlock,
        narrationBox: Boolean,
    ): RegionRenderStyle {
        val area = clampRectToBitmap(cleanupRect, bitmap.width, bitmap.height)
        var red = 0L
        var green = 0L
        var blue = 0L
        var count = 0
        if (!area.isEmpty) {
            val pixels = IntArray(area.width() * area.height())
            bitmap.getPixels(pixels, 0, area.width(), area.left, area.top, area.width(), area.height())
            pixels.forEach { color ->
                if (luminanceOf(color) < DARK_ART_LUMINANCE) {
                    red += Color.red(color)
                    green += Color.green(color)
                    blue += Color.blue(color)
                    count++
                }
            }
        }
        val dark = if (count > 0) {
            Color.rgb((red / count).toInt(), (green / count).toInt(), (blue / count).toInt())
        } else {
            Color.rgb(16, 16, 16)
        }
        val darkCore = hasDarkCoreLetters(bitmap, blockRect(block), max(artGlyphHeight(block), 4f))
        val blackText = darkCore || narrationBox
        return sampled.copy(
            isLightBackground = false,
            cleanupColor = dark,
            textColor = if (blackText) Color.BLACK else Color.WHITE,
            strokeColor = if (blackText) Color.WHITE else Color.BLACK,
            textBackgroundColor = if (narrationBox) Color.WHITE else Color.TRANSPARENT,
            lightLetters = true,
            darkCore = darkCore,
            narrationBox = narrationBox,
        )
    }

    /**
     * Covers outlined lettering drawn over art (no bubble) without touching the rest of the
     * drawing. The old text's silhouette (letter fills, their outline and thin outer rim) is
     * found and repainted: white for black letters with a white outline (a clean white shape
     * of the old text), or the local tone of the art right around it for white letters, so no
     * English ghost stays on black. The new outlined text (with a soft halo) goes on top.
     */
    private fun coverOldLetters(bitmap: Bitmap, plan: RenderedBlockPlan) {
        if (plan.textRect.isEmpty) return
        val glyph = max(plan.glyphHeight, 4f)
        val grow = max(3f, glyph * 0.35f)
        val box = RectF(plan.textRect).apply { inset(-grow, -grow) }
        paintOldLetters(bitmap, box, glyph, plan.style.darkCore, plan.style.cleanupColor)
    }

    private fun chromaOf(color: Int): Int {
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        return maxOf(r, g, b) - minOf(r, g, b)
    }

    /**
     * Letter pixels inside [box]: coloured ones (manga art is grey, so colour there is
     * lettering) and near-white ones that are neither flat paper (any spot inside an
     * all-light window about half a letter wide) nor thin gaps between screentone dots
     * (removed by a one-pixel opening). The mask then grows by a few pixels to take the
     * letters' outline and rim too.
     */
    private fun paintOldLetters(bitmap: Bitmap, box: RectF, glyph: Float, darkCore: Boolean, fallback: Int) {
        val window = max(9, (glyph * 0.45f).roundToInt()) or 1
        val half = window / 2
        val radius = max(4, (glyph * 0.6f).roundToInt())
        val spread = max(2, (glyph * 0.12f).roundToInt())
        val margin = (window + radius + spread).toFloat()
        val area = clampRectToBitmap(RectF(box).apply { inset(-margin, -margin) }, bitmap.width, bitmap.height)
        if (area.isEmpty) return
        val w = area.width()
        val h = area.height()
        if (w < 3 || h < 3) return
        val n = w * h
        val pixels = IntArray(n)
        bitmap.getPixels(pixels, 0, w, area.left, area.top, w, h)
        val light = BooleanArray(n) { luminanceOf(pixels[it]) >= LIGHT_LETTER_LUMINANCE }
        val coloured = BooleanArray(n) { chromaOf(pixels[it]) >= LETTER_CHROMA }

        val stride = w + 1
        fun sum(table: IntArray, l: Int, t: Int, r: Int, b: Int) =
            table[b * stride + r] - table[t * stride + r] - table[b * stride + l] + table[t * stride + l]
        val darkSum = IntArray(stride * (h + 1))
        for (y in 0 until h) for (x in 0 until w) {
            darkSum[(y + 1) * stride + x + 1] = (if (light[y * w + x]) 0 else 1) +
                darkSum[y * stride + x + 1] + darkSum[(y + 1) * stride + x] - darkSum[y * stride + x]
        }
        val coreSum = IntArray(stride * (h + 1))
        for (y in 0 until h) for (x in 0 until w) {
            val core = x >= half && y >= half && x < w - half && y < h - half &&
                sum(darkSum, x - half, y - half, x + half + 1, y + half + 1) == 0
            coreSum[(y + 1) * stride + x + 1] = (if (core) 1 else 0) +
                coreSum[y * stride + x + 1] + coreSum[(y + 1) * stride + x] - coreSum[y * stride + x]
        }
        val paper = BooleanArray(n)
        for (y in 0 until h) for (x in 0 until w) {
            paper[y * w + x] = light[y * w + x] &&
                sum(coreSum, max(0, x - half), max(0, y - half), min(w, x + half + 1), min(h, y + half + 1)) > 0
        }

        var mask = BooleanArray(n)
        for (y in 0 until h) {
            val py = area.top + y + 0.5f
            if (py < box.top || py > box.bottom) continue
            for (x in 0 until w) {
                val px = area.left + x + 0.5f
                if (px < box.left || px > box.right) continue
                val i = y * w + x
                mask[i] = coloured[i] || (light[i] && !paper[i])
            }
        }
        // Opening: what doesn't survive one erosion (screentone gaps) is not a letter.
        val eroded = BooleanArray(n)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            eroded[i] = mask[i] && mask[i - 1] && mask[i + 1] && mask[i - w] && mask[i + w]
        }
        var opened = eroded
        repeat(2) {
            val next = opened.copyOf()
            for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val i = y * w + x
                if (!opened[i] && mask[i] && (opened[i - 1] || opened[i + 1] || opened[i - w] || opened[i + w])) next[i] = true
            }
            opened = next
        }
        for (i in 0 until n) if (mask[i] && !opened[i] && !coloured[i]) mask[i] = false
        // The whole silhouette: fill, black outline and thin outer rim.
        repeat(spread) {
            val next = mask.copyOf()
            for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val i = y * w + x
                if (!mask[i] && !paper[i] && (mask[i - 1] || mask[i + 1] || mask[i - w] || mask[i + w])) next[i] = true
            }
            mask = next
        }

        if (darkCore) {
            var changed = false
            for (i in 0 until n) if (mask[i]) {
                pixels[i] = Color.WHITE
                changed = true
            }
            if (changed) bitmap.setPixels(pixels, 0, w, area.left, area.top, w, h)
            return
        }

        // Local tone: mean colour of the nearby pixels that are neither letters nor paper.
        val size = stride * (h + 1)
        val sumR = IntArray(size)
        val sumG = IntArray(size)
        val sumB = IntArray(size)
        val count = IntArray(size)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            val k = (y + 1) * stride + x + 1
            val ok = !mask[i] && !paper[i] && !coloured[i]
            val c = pixels[i]
            sumR[k] = (if (ok) Color.red(c) else 0) + sumR[k - stride] + sumR[k - 1] - sumR[k - stride - 1]
            sumG[k] = (if (ok) Color.green(c) else 0) + sumG[k - stride] + sumG[k - 1] - sumG[k - stride - 1]
            sumB[k] = (if (ok) Color.blue(c) else 0) + sumB[k - stride] + sumB[k - 1] - sumB[k - stride - 1]
            count[k] = (if (ok) 1 else 0) + count[k - stride] + count[k - 1] - count[k - stride - 1]
        }
        val result = pixels.copyOf()
        var changed = false
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            if (!mask[i]) continue
            var r = radius
            var l: Int
            var t: Int
            var rr: Int
            var bb: Int
            var found: Int
            do {
                l = max(0, x - r)
                t = max(0, y - r)
                rr = min(w, x + r + 1)
                bb = min(h, y + r + 1)
                found = sum(count, l, t, rr, bb)
                r *= 2
            } while (found == 0 && r <= radius * 4)
            result[i] = if (found == 0) {
                fallback
            } else {
                Color.rgb(sum(sumR, l, t, rr, bb) / found, sum(sumG, l, t, rr, bb) / found, sum(sumB, l, t, rr, bb) / found)
            }
            changed = true
        }
        if (changed) bitmap.setPixels(result, 0, w, area.left, area.top, w, h)
    }

    /**
     * True for dark letters with a white outline (rather than white letters with a dark
     * outline): just outside the text box the page is light (the white outline spills past
     * it), while the box itself is not mostly dark (that would be white text on a dark band).
     */
    private fun hasDarkCoreLetters(bitmap: Bitmap, textRect: RectF, glyph: Float): Boolean {
        val area = clampRectToBitmap(RectF(textRect).apply { inset(-glyph, -glyph) }, bitmap.width, bitmap.height)
        if (area.isEmpty) return false
        val pixels = IntArray(area.width() * area.height())
        bitmap.getPixels(pixels, 0, area.width(), area.left, area.top, area.width(), area.height())
        val ringHistogram = IntArray(256)
        var ring = 0
        var inside = 0
        var insideDark = 0
        for (y in 0 until area.height()) {
            for (x in 0 until area.width()) {
                val lum = luminanceOf(pixels[y * area.width() + x]).coerceIn(0, 255)
                if (textRect.contains(area.left + x + 0.5f, area.top + y + 0.5f)) {
                    inside++
                    if (lum < DARK_ART_LUMINANCE) insideDark++
                } else {
                    ring++
                    ringHistogram[lum]++
                }
            }
        }
        if (inside == 0 || ring == 0) return false
        var seen = 0
        var median = 0
        for (lum in 0..255) {
            seen += ringHistogram[lum]
            if (seen * 2 >= ring) {
                median = lum
                break
            }
        }
        return median >= DARK_CORE_RING_LUMINANCE && insideDark.toFloat() / inside < DARK_CORE_MAX_DARK_SHARE
    }

    private fun drawSoftCleanupOverlay(
        canvas: Canvas,
        cleanupRect: RectF,
        cleanupColor: Int,
    ) {
        val red = Color.red(cleanupColor)
        val green = Color.green(cleanupColor)
        val blue = Color.blue(cleanupColor)
        val baseRadius = max(8f, min(cleanupRect.width(), cleanupRect.height()) * 0.18f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        for (step in SOFT_OVERLAY_STEPS downTo 1) {
            val inset = (SOFT_OVERLAY_STEPS - step) * 1.5f
            val alpha = (28 + step * 22).coerceAtMost(210)
            paint.color = Color.argb(alpha, red, green, blue)
            canvas.drawRoundRect(
                cleanupRect.expanded(inset),
                baseRadius + inset,
                baseRadius + inset,
                paint,
            )
        }

        paint.color = Color.rgb(red, green, blue)
        canvas.drawRoundRect(cleanupRect, baseRadius, baseRadius, paint)
    }

    private fun drawTranslationBackground(
        canvas: Canvas,
        plan: RenderedBlockPlan,
    ) {
        // Inside a bubble the paper was already repainted; an extra box would only cover its outline.
        if (plan.bubble != null) return
        if (plan.style.narrationBox) {
            drawNarrationBox(canvas, plan)
            return
        }
        // Outlined letters read on the art like the original; a box would hide it.
        if (plan.style.lightLetters) return
        canvas.save()
        canvas.rotate(plan.angle, plan.pivotX, plan.pivotY)

        val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = plan.style.textBackgroundColor
            style = Paint.Style.FILL
        }
        val cornerRadius = max(6f, min(plan.backgroundRect.width(), plan.backgroundRect.height()) * 0.18f)
        canvas.drawRoundRect(plan.backgroundRect, cornerRadius, cornerRadius, backgroundPaint)
        canvas.restore()
    }

    /**
     * A white box with a thin black border, as small as it can be: just around the new text
     * and over the old one.
     */
    private fun drawNarrationBox(canvas: Canvas, plan: RenderedBlockPlan) {
        val textSize = plan.fillLayout.paint.textSize
        val glyph = max(plan.glyphHeight, 4f)
        // backgroundRect is the text's own bounds plus max(4, size * 0.18): trim that to a thin margin.
        val margin = max(3f, textSize * 0.12f)
        val trim = (max(4f, textSize * 0.18f) - margin).coerceAtLeast(0f)
        val box = RectF(plan.backgroundRect).apply { inset(trim, trim) }
        if (!plan.textRect.isEmpty) box.union(RectF(plan.textRect).apply { inset(-glyph * 0.2f, -glyph * 0.2f) })
        val border = max(2f, textSize * 0.06f)
        val radius = min(glyph * 0.3f, min(box.width(), box.height()) / 4f)
        canvas.save()
        canvas.rotate(plan.angle, plan.pivotX, plan.pivotY)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        canvas.drawRoundRect(box, radius, radius, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = border
        paint.color = Color.BLACK
        canvas.drawRoundRect(box, radius, radius, paint)
        canvas.restore()
    }

    /**
     * Soft halo in the outline colour under outlined text over the art: hides what is left of
     * the old letters around the new ones without a hard box.
     */
    private fun buildGlowLayout(spec: TextLayoutSpec, style: RegionRenderStyle): StaticLayout? {
        if (!style.lightLetters || style.narrationBox) return null
        val size = spec.textSize
        val paint = baseTextPaint(size, style.strokeColor, size * 0.5f, Paint.Style.FILL_AND_STROKE).apply {
            alpha = 230
            maskFilter = BlurMaskFilter(max(1f, size * 0.3f), BlurMaskFilter.Blur.NORMAL)
        }
        return createLayout(spec.fillLayout.text.toString(), paint, spec.fillLayout.width, max(1f, size * 0.18f))
    }

    private fun drawTranslationText(
        canvas: Canvas,
        plan: RenderedBlockPlan,
    ) {
        canvas.save()
        canvas.rotate(plan.angle, plan.pivotX, plan.pivotY)
        canvas.translate(plan.textX, plan.textY)
        plan.glowLayout?.draw(canvas)
        plan.strokeLayout.draw(canvas)
        plan.fillLayout.draw(canvas)
        canvas.restore()
    }

    private fun buildBestFitTextSpec(
        text: String,
        width: Int,
        height: Int,
        textScale: Float,
        style: RegionRenderStyle,
        pageWidth: Int,
        originalSize: Float,
    ): TextLayoutSpec {
        val minimumSize = max(MIN_TEXT_SIZE_PX, pageWidth / PAGE_WIDTH_PER_MIN_TEXT_PX)
        val pageMaximum = max(MAX_TEXT_SIZE_PX, pageWidth / PAGE_WIDTH_PER_MAX_TEXT_PX)
        // Never letter bigger than the original text: oversized text spills out of the bubble.
        val originalMaximum = (originalSize * MAX_SIZE_VS_ORIGINAL).roundToInt().coerceAtLeast(minimumSize)
        val maximumSize = max(minimumSize, minOf(pageMaximum, min(width, height), originalMaximum))
        fun search(floor: Int, hyphenate: Boolean, letterCuts: Boolean = false): TextLayoutSpec? {
            var low = floor
            var high = maximumSize
            var best: TextLayoutSpec? = null
            while (low <= high) {
                val mid = (low + high) / 2
                val candidate = createTextLayoutSpec(
                    text = text,
                    width = width,
                    height = height,
                    textSize = (mid * textScale).coerceAtLeast(minimumSize.toFloat()),
                    style = style,
                    allowHyphenation = hyphenate,
                    allowLetterCuts = letterCuts,
                )
                if (candidate.fits) {
                    best = candidate
                    low = mid + 1
                } else {
                    high = mid - 1
                }
            }
            return best
        }

        // 1) Whole words only, down to ~60% of the original lettering size.
        // 2) Then allow splitting long words at a syllable with a visible hyphen.
        // 3) Then also cutting between any letters (JU-LIA-N…), only if syllables can't fit.
        // 4) Last resort: hyphenated at the minimum size.
        val wholeWordFloor = max(minimumSize, (originalSize * 0.6f).roundToInt()).coerceAtMost(maximumSize)
        return search(wholeWordFloor, hyphenate = false)
            ?: search(minimumSize, hyphenate = true)
            ?: search(minimumSize, hyphenate = true, letterCuts = true)
            ?: createTextLayoutSpec(
                text = text,
                width = width,
                height = height,
                textSize = minimumSize.toFloat(),
                style = style,
                allowHyphenation = true,
            )
    }

    private fun createTextLayoutSpec(
        text: String,
        width: Int,
        height: Int,
        textSize: Float,
        style: RegionRenderStyle,
        allowHyphenation: Boolean = false,
        allowLetterCuts: Boolean = true,
    ): TextLayoutSpec {
        val fillPaint = baseTextPaint(
            textSize = textSize,
            color = style.textColor,
            strokeWidth = 0f,
            paintStyle = Paint.Style.FILL,
        )
        val strokePaint = baseTextPaint(
            textSize = textSize,
            color = style.strokeColor,
            strokeWidth = when {
                style.narrationBox -> max(1f, textSize * 0.06f)
                style.lightLetters -> max(2f, textSize * 0.22f)
                else -> max(1f, textSize * 0.08f)
            },
            paintStyle = Paint.Style.STROKE,
        )
        val lineSpacingExtra = max(1f, textSize * 0.18f)
        val usableWidth = max(1, width - ceil(strokePaint.strokeWidth * 2f).toInt())
        val lines = if (allowHyphenation) {
            wrapText(text, fillPaint, usableWidth, hyphenate = true, letterCuts = allowLetterCuts)
        } else {
            balanceText(text, fillPaint, usableWidth)
        }
        val wrappedText = lines.joinToString("\n")
        // Our own line breaks are final; StaticLayout gets a little slack so it never
        // re-breaks a line (that is what cut words without a hyphen).
        val layoutWidth = usableWidth + 2
        val fillLayout = createLayout(wrappedText, fillPaint, layoutWidth, lineSpacingExtra)
        val strokeLayout = createLayout(wrappedText, strokePaint, layoutWidth, lineSpacingExtra)
        val linesFit = lines.all { fillPaint.measureText(it) <= usableWidth } && fillLayout.lineCount == lines.size
        return TextLayoutSpec(
            fillLayout = fillLayout,
            strokeLayout = strokeLayout,
            textSize = textSize,
            fits = linesFit && fillLayout.height <= height,
        )
    }

    private fun baseTextPaint(
        textSize: Float,
        color: Int,
        strokeWidth: Float,
        paintStyle: Paint.Style,
    ): TextPaint {
        return TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            this.textSize = textSize
            typeface = translationTypeface
            textAlign = Paint.Align.LEFT
            isSubpixelText = true
            letterSpacing = 0f
            style = paintStyle
            this.strokeWidth = strokeWidth
            strokeJoin = Paint.Join.ROUND
            strokeMiter = 10f
        }
    }

    private fun createLayout(
        text: String,
        paint: TextPaint,
        width: Int,
        lineSpacingExtra: Float,
    ): StaticLayout {
        return StaticLayout.Builder
            .obtain(text, 0, text.length, paint, max(width, 1))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .setLineSpacing(lineSpacingExtra, 1f)
            .build()
    }

    private fun wrapText(
        text: String,
        paint: TextPaint,
        maxWidth: Int,
        hyphenate: Boolean = false,
        letterCuts: Boolean = true,
    ): List<String> {
        val paragraphs = text
            .split('\n')
            .map { it.trim() }
            .ifEmpty { listOf(text.trim()) }

        val wrappedLines = mutableListOf<String>()
        paragraphs.forEachIndexed { paragraphIndex, paragraph ->
            if (paragraph.isBlank()) {
                if (paragraphIndex != paragraphs.lastIndex) wrappedLines += ""
                return@forEachIndexed
            }

            val words = paragraph.split(Regex("\\s+")).filter { it.isNotBlank() }
            var currentLine = ""
            for (word in words) {
                val candidate = if (currentLine.isEmpty()) word else "$currentLine $word"
                if (paint.measureText(candidate) <= maxWidth) {
                    currentLine = candidate
                    continue
                }
                if (hyphenate && paint.measureText(word) > maxWidth) {
                    // Fill the current line with the start of the word, then continue.
                    val pieces = hyphenateToWidth(word, paint, maxWidth, firstLinePrefix = currentLine, letterCuts = letterCuts)
                    pieces.dropLast(1).forEach { wrappedLines += it }
                    currentLine = pieces.last()
                    continue
                }
                if (currentLine.isNotEmpty()) wrappedLines += currentLine
                currentLine = word
            }
            if (currentLine.isNotBlank()) {
                wrappedLines += currentLine
            }
            if (paragraphIndex != paragraphs.lastIndex) {
                wrappedLines += ""
            }
        }

        return if (wrappedLines.isEmpty()) listOf(text.trim()) else wrappedLines
    }

    /**
     * Splits a word too wide for [maxWidth] into lines ending in "-", breaking only
     * between Spanish-style syllables (never leaving a single letter on either side).
     * The first piece is appended to [firstLinePrefix] when it fits there.
     */
    private fun hyphenateToWidth(
        word: String,
        paint: TextPaint,
        maxWidth: Int,
        firstLinePrefix: String,
        letterCuts: Boolean = true,
    ): List<String> {
        val result = mutableListOf<String>()
        var rest = word
        var prefix = firstLinePrefix
        while (paint.measureText(rest) > maxWidth) {
            val breaks = syllableBreaks(rest)
            val lead = if (prefix.isEmpty()) "" else "$prefix "
            val cut = breaks.lastOrNull { paint.measureText(lead + rest.substring(0, it) + "-") <= maxWidth }
            if (cut == null) {
                if (prefix.isNotEmpty()) {
                    result += prefix
                    prefix = ""
                    continue
                }
                // No syllable break fits: cut by letters as a last resort, still with a hyphen.
                // Without letterCuts the piece stays too wide, so this text size won't fit.
                if (!letterCuts) break
                var end = rest.length - 1
                while (end > 1 && paint.measureText(rest.substring(0, end) + "-") > maxWidth) end--
                if (end <= 1) break
                result += rest.substring(0, end) + "-"
                rest = rest.substring(end)
                continue
            }
            result += lead + rest.substring(0, cut) + "-"
            prefix = ""
            rest = rest.substring(cut)
        }
        result += if (prefix.isEmpty()) rest else "$prefix $rest"
        return result
    }

    /** Indices where [word] may be split (before that index), Spanish syllable rules. */
    private fun syllableBreaks(word: String): List<Int> {
        fun isVowel(c: Char) = c.lowercaseChar() in "aeiouáéíóúü"
        val inseparable = setOf("bl", "br", "cl", "cr", "dr", "fl", "fr", "gl", "gr", "kl", "kr", "pl", "pr", "tr", "ch", "ll", "rr", "qu")
        val breaks = mutableListOf<Int>()
        for (i in 1 until word.length - 1) {
            val c = word[i]
            // A consonant followed by a vowel starts a syllable…
            if (!c.isLetter() || isVowel(c) || !isVowel(word[i + 1])) continue
            // …together with the consonant before it when the pair can't be split (TR, BL, CH…).
            val start = if (word[i - 1].isLetter() && !isVowel(word[i - 1]) &&
                word.substring(i - 1, i + 1).lowercase(Locale.ROOT) in inseparable
            ) i - 1 else i
            val head = word.substring(0, start)
            val tail = word.substring(start)
            // Never leave a lone letter on either side; both halves need a vowel.
            if (head.count { it.isLetter() } >= 2 && tail.count { it.isLetter() } >= 2 &&
                head.any { isVowel(it) } && tail.any { isVowel(it) }
            ) {
                breaks += start
            }
        }
        return breaks.distinct().sorted()
    }

    private fun balanceText(
        text: String,
        paint: TextPaint,
        maxWidth: Int,
    ): List<String> {
        val initial = wrapText(text, paint, maxWidth)
        if (initial.size <= 1) return initial

        var best = initial
        var bestScore = balanceScore(best, paint)
        var targetWidth = maxWidth
        val minimumWidth = max(MIN_BALANCE_WIDTH_PX, (maxWidth * 0.55f).roundToInt())

        while (targetWidth > minimumWidth) {
            targetWidth -= BALANCE_WIDTH_STEP_PX
            val candidate = wrapText(text, paint, targetWidth)
            if (candidate.count { it.isNotBlank() } == 0) break
            if (candidate.size > best.size) break
            val candidateScore = balanceScore(candidate, paint)
            if (candidateScore <= bestScore) {
                best = candidate
                bestScore = candidateScore
            }
        }

        return best
    }

    private fun balanceScore(
        lines: List<String>,
        paint: TextPaint,
    ): Float {
        val nonBlankWidths = lines.filter { it.isNotBlank() }.map { paint.measureText(it) }
        if (nonBlankWidths.isEmpty()) return Float.POSITIVE_INFINITY
        val widest = nonBlankWidths.maxOrNull() ?: return Float.POSITIVE_INFINITY
        val narrowest = nonBlankWidths.minOrNull() ?: return Float.POSITIVE_INFINITY
        val average = nonBlankWidths.sum() / nonBlankWidths.size
        val lastLinePenalty = kotlin.math.abs((nonBlankWidths.lastOrNull() ?: average) - average) * 0.35f
        return (widest - narrowest) + lastLinePenalty
    }

    private fun buildCandidateDeltas(
        basePlacementRect: RectF,
        block: TranslationBlock,
        pageWidth: Int,
        pageHeight: Int,
    ): List<Pair<Float, Float>> {
        val stepX = max(basePlacementRect.width() * COLLISION_SHIFT_FRACTION, 6f)
        val stepY = max(basePlacementRect.height() * COLLISION_SHIFT_FRACTION, 6f)
        val directions = listOf(
            0f to -1f,
            0f to 1f,
            1f to 0f,
            -1f to 0f,
            1f to -1f,
            -1f to -1f,
            1f to 1f,
            -1f to 1f,
        )
        val rawDeltas = mutableListOf(0f to 0f)
        for (step in 1..MAX_COLLISION_SHIFT_STEPS) {
            directions.forEach { (xDirection, yDirection) ->
                rawDeltas += (xDirection * stepX * step) to (yDirection * stepY * step)
            }
        }

        val seen = mutableSetOf<String>()
        return rawDeltas.map { (dx, dy) ->
            constrainDeltaToPage(basePlacementRect, dx, dy, pageWidth.toFloat(), pageHeight.toFloat())
        }.filter { (dx, dy) ->
            seen.add("${dx.toInt()}:${dy.toInt()}")
        }
    }

    private fun constrainDeltaToPage(
        rect: RectF,
        dx: Float,
        dy: Float,
        pageWidth: Float,
        pageHeight: Float,
    ): Pair<Float, Float> {
        var constrainedX = dx
        var constrainedY = dy

        if (rect.width() <= pageWidth) {
            val shiftedLeft = rect.left + constrainedX
            val shiftedRight = rect.right + constrainedX
            if (shiftedLeft < 0f) constrainedX -= shiftedLeft
            if (shiftedRight > pageWidth) constrainedX -= shiftedRight - pageWidth
        }
        if (rect.height() <= pageHeight) {
            val shiftedTop = rect.top + constrainedY
            val shiftedBottom = rect.bottom + constrainedY
            if (shiftedTop < 0f) constrainedY -= shiftedTop
            if (shiftedBottom > pageHeight) constrainedY -= shiftedBottom - pageHeight
        }

        return constrainedX to constrainedY
    }

    private fun buildActualTextBounds(
        textRect: RectF,
        textY: Float,
        layout: StaticLayout,
    ): RectF {
        var left = Float.POSITIVE_INFINITY
        var right = Float.NEGATIVE_INFINITY
        for (lineIndex in 0 until layout.lineCount) {
            left = min(left, textRect.left + layout.getLineLeft(lineIndex))
            right = max(right, textRect.left + layout.getLineRight(lineIndex))
        }
        if (!left.isFinite() || !right.isFinite()) {
            left = textRect.left
            right = textRect.left
        }
        return RectF(left, textY, right, textY + layout.height)
    }

    private fun rotatedBounds(
        rect: RectF,
        angle: Float,
        pivotX: Float,
        pivotY: Float,
    ): RectF {
        if (angle == 0f) return RectF(rect)

        val radians = Math.toRadians(angle.toDouble())
        val cosValue = cos(radians).toFloat()
        val sinValue = sin(radians).toFloat()
        val points = arrayOf(
            rect.left to rect.top,
            rect.right to rect.top,
            rect.right to rect.bottom,
            rect.left to rect.bottom,
        ).map { (x, y) ->
            val translatedX = x - pivotX
            val translatedY = y - pivotY
            val rotatedX = translatedX * cosValue - translatedY * sinValue + pivotX
            val rotatedY = translatedX * sinValue + translatedY * cosValue + pivotY
            rotatedX to rotatedY
        }

        return RectF(
            points.minOf { it.first },
            points.minOf { it.second },
            points.maxOf { it.first },
            points.maxOf { it.second },
        )
    }

    private fun StaticLayout.fitsInside(
        width: Int,
        height: Int,
    ): Boolean {
        if (this.height > height) return false
        for (lineIndex in 0 until lineCount) {
            if (getLineLeft(lineIndex) < 0f) return false
            if (getLineRight(lineIndex) > width) return false
            if (getLineWidth(lineIndex) > width) return false
        }
        return true
    }

    private fun blockRect(block: TranslationBlock): RectF =
        RectF(block.x, block.y, block.x + block.width, block.y + block.height)

    private fun buildCleanupRect(block: TranslationBlock): RectF {
        val padX = max(block.symWidth * 0.6f, PRECISE_MASK_PADDING_PX.toFloat())
        val padY = max(block.symHeight * 0.5f, PRECISE_MASK_PADDING_PX.toFloat())
        return RectF(
            max(block.x - padX, 0f),
            max(block.y - padY, 0f),
            max(block.x + block.width + padX, block.x + 1f),
            max(block.y + block.height + padY, block.y + 1f),
        )
    }

    private fun buildPlacementRect(block: TranslationBlock): RectF {
        // Keep placement tight to the original text region so English text
        // doesn't spill outside the Japanese mask area.
        val padX = max(block.symWidth * 0.4f, block.width * 0.04f)
        val padY = max(block.symHeight * 0.3f, block.height * 0.04f)
        var rectLeft = max(block.x - padX, 0f)
        var rectTop = max(block.y - padY, 0f)
        var rectRight = max(block.x + block.width + padX, block.x + 4f)
        var rectBottom = max(block.y + block.height + padY, block.y + 4f)

        // Enforce minimum width for English text readability.
        // If the bounding box is too narrow (aspect ratio > 2.5:1 height:width),
        // widen it symmetrically so text doesn't stack vertically.
        val rectWidth = rectRight - rectLeft
        val rectHeight = rectBottom - rectTop
        if (rectHeight > 0 && rectWidth > 0 && rectHeight / rectWidth > 2.5f) {
            // Aim for ~1.8:1, but never more than a few times the original column
            // width so text doesn't spill far past the erased bubble.
            val targetWidth = min(rectHeight / 1.8f, rectWidth * MAX_PLACEMENT_WIDEN_FACTOR)
            val extraPad = (targetWidth - rectWidth) / 2f
            rectLeft = max(rectLeft - extraPad, 0f)
            rectRight += extraPad
        }

        return RectF(rectLeft, rectTop, rectRight, rectBottom)
    }

    private fun buildContentRect(placementRect: RectF): RectF {
        // Minimal insets — the placement rect is already tight to the mask,
        // so heavy insets would shrink the usable area too much and force
        // unreadably small font sizes.
        val insetX = max(2f, placementRect.width() * 0.04f)
        val insetY = max(2f, placementRect.height() * 0.04f)
        val safeInsetX = min(insetX, placementRect.width() / 4f)
        val safeInsetY = min(insetY, placementRect.height() / 4f)
        return RectF(
            placementRect.left + safeInsetX,
            placementRect.top + safeInsetY,
            placementRect.right - safeInsetX,
            placementRect.bottom - safeInsetY,
        )
    }

    private fun sampleRegionStyle(
        bitmap: Bitmap,
        sampleRect: RectF,
    ): RegionRenderStyle {
        val clippedRect = clampRectToBitmap(sampleRect, bitmap.width, bitmap.height)
        if (clippedRect.isEmpty) {
            return RegionRenderStyle(
                isLightBackground = true,
                cleanupColor = Color.WHITE,
                textColor = Color.BLACK,
                strokeColor = Color.WHITE,
                textBackgroundColor = Color.argb(235, 255, 255, 255),
                referenceLuminance = 255,
            )
        }

        val width = clippedRect.width()
        val height = clippedRect.height()
        val allPixels = IntArray(width * height)
        bitmap.getPixels(allPixels, 0, width, clippedRect.left, clippedRect.top, width, height)
        // Sample the outer ring of the region: dense dark lettering in the middle of
        // a white bubble would otherwise drag the median down and misclassify it.
        val ring = max(2, (min(width, height) * 0.15f).roundToInt())
        val ringPixels = if (width > ring * 2 && height > ring * 2) {
            val selected = ArrayList<Int>(width * height)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    if (x < ring || y < ring || x >= width - ring || y >= height - ring) {
                        selected += allPixels[y * width + x]
                    }
                }
            }
            selected.toIntArray()
        } else {
            allPixels
        }
        val pixels = ringPixels
        if (pixels.isEmpty()) {
            return RegionRenderStyle(
                isLightBackground = true,
                cleanupColor = Color.WHITE,
                textColor = Color.BLACK,
                strokeColor = Color.WHITE,
                textBackgroundColor = Color.argb(235, 255, 255, 255),
                referenceLuminance = 255,
            )
        }

        val histogram = IntArray(256)
        var totalRed = 0L
        var totalGreen = 0L
        var totalBlue = 0L
        pixels.forEach { color ->
            val luminance = luminanceOf(color)
            histogram[luminance]++
            totalRed += Color.red(color)
            totalGreen += Color.green(color)
            totalBlue += Color.blue(color)
        }

        val pixelCount = pixels.size
        val medianLuminance = histogramMedian(histogram, pixelCount)
        val brightFloor = (medianLuminance - 18).coerceAtLeast(0)
        var brightRed = 0L
        var brightGreen = 0L
        var brightBlue = 0L
        var brightCount = 0
        pixels.forEach { color ->
            if (luminanceOf(color) >= brightFloor) {
                brightRed += Color.red(color)
                brightGreen += Color.green(color)
                brightBlue += Color.blue(color)
                brightCount++
            }
        }

        val cleanupColor = if (brightCount > 0) {
            Color.rgb(
                (brightRed / brightCount).toInt(),
                (brightGreen / brightCount).toInt(),
                (brightBlue / brightCount).toInt(),
            )
        } else {
            Color.rgb(
                (totalRed / pixelCount).toInt(),
                (totalGreen / pixelCount).toInt(),
                (totalBlue / pixelCount).toInt(),
            )
        }

        val isLightBackground = medianLuminance >= LIGHT_REGION_LUMINANCE_THRESHOLD
        val textColor = if (isLightBackground) Color.BLACK else Color.WHITE
        val strokeColor = if (isLightBackground) Color.WHITE else Color.BLACK
        val backgroundBase = if (isLightBackground) {
            tintColor(cleanupColor, 10)
        } else {
            tintColor(cleanupColor, -18)
        }
        // Opaque: a see-through box let leftover letters show behind the translation.
        val textBackgroundColor = withAlpha(backgroundBase, 255)

        return RegionRenderStyle(
            isLightBackground = isLightBackground,
            cleanupColor = cleanupColor,
            textColor = textColor,
            strokeColor = strokeColor,
            textBackgroundColor = textBackgroundColor,
            referenceLuminance = medianLuminance,
        )
    }

    private fun histogramMedian(
        histogram: IntArray,
        sampleCount: Int,
    ): Int {
        var cumulative = 0
        val midpoint = sampleCount / 2
        histogram.forEachIndexed { luminance, count ->
            cumulative += count
            if (cumulative >= midpoint) return luminance
        }
        return histogram.lastIndex
    }

    private fun clampRectToBitmap(
        rect: RectF,
        bitmapWidth: Int,
        bitmapHeight: Int,
    ): Rect {
        val left = rect.left.toInt().coerceIn(0, bitmapWidth)
        val top = rect.top.toInt().coerceIn(0, bitmapHeight)
        val right = ceil(rect.right).toInt().coerceIn(left, bitmapWidth)
        val bottom = ceil(rect.bottom).toInt().coerceIn(top, bitmapHeight)
        return Rect(left, top, right, bottom)
    }

    private fun dilateMask(
        mask: BooleanArray,
        width: Int,
        height: Int,
    ): BooleanArray {
        val expanded = BooleanArray(mask.size)
        for (y in 0 until height) {
            for (x in 0 until width) {
                var isSet = false
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val nx = x + dx
                        val ny = y + dy
                        if (nx !in 0 until width || ny !in 0 until height) continue
                        if (mask[ny * width + nx]) {
                            isSet = true
                            break
                        }
                    }
                    if (isSet) break
                }
                expanded[y * width + x] = isSet
            }
        }
        return expanded
    }

    private fun blendColors(
        from: Int,
        to: Int,
        amount: Float,
    ): Int {
        val clamped = amount.coerceIn(0f, 1f)
        val red = (Color.red(from) + (Color.red(to) - Color.red(from)) * clamped).roundToInt()
        val green = (Color.green(from) + (Color.green(to) - Color.green(from)) * clamped).roundToInt()
        val blue = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * clamped).roundToInt()
        return Color.rgb(red.coerceIn(0, 255), green.coerceIn(0, 255), blue.coerceIn(0, 255))
    }

    private fun tintColor(
        color: Int,
        delta: Int,
    ): Int {
        return Color.rgb(
            (Color.red(color) + delta).coerceIn(0, 255),
            (Color.green(color) + delta).coerceIn(0, 255),
            (Color.blue(color) + delta).coerceIn(0, 255),
        )
    }

    private fun withAlpha(
        color: Int,
        alpha: Int,
    ): Int {
        return Color.argb(
            alpha.coerceIn(0, 255),
            Color.red(color),
            Color.green(color),
            Color.blue(color),
        )
    }

    private fun luminanceOf(color: Int): Int {
        return (Color.red(color) * 299 + Color.green(color) * 587 + Color.blue(color) * 114) / 1000
    }

    private fun RectF.shifted(
        dx: Float,
        dy: Float,
    ): RectF {
        return RectF(left + dx, top + dy, right + dx, bottom + dy)
    }

    private fun RectF.expanded(amount: Float): RectF {
        return RectF(left - amount, top - amount, right + amount, bottom + amount)
    }

    private fun RectF.overlapAreaWith(other: RectF): Float {
        val overlapLeft = max(left, other.left)
        val overlapTop = max(top, other.top)
        val overlapRight = min(right, other.right)
        val overlapBottom = min(bottom, other.bottom)
        if (overlapRight <= overlapLeft || overlapBottom <= overlapTop) return 0f
        return (overlapRight - overlapLeft) * (overlapBottom - overlapTop)
    }

    private fun decodeBitmap(
        bytes: ByteArray,
        pageName: String,
    ): Bitmap {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
                ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                    decoder.isMutableRequired = true
                }
            }.getOrNull()?.let { return it }
        }
        error("Unable to decode `${pageName}` for rendered export.")
    }

    private fun compressBitmap(
        bitmap: Bitmap,
        outputFormat: RenderedImageFormat,
    ): ByteArray {
        return when (outputFormat) {
            RenderedImageFormat.JPEG -> {
                val flattenedBitmap = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888).also { target ->
                    Canvas(target).apply {
                        drawColor(Color.WHITE)
                        drawBitmap(bitmap, 0f, 0f, null)
                    }
                }
                try {
                    ByteArrayOutputStream().use { output ->
                        flattenedBitmap.compress(Bitmap.CompressFormat.JPEG, RENDERED_JPEG_QUALITY, output)
                        output.toByteArray()
                    }
                } finally {
                    flattenedBitmap.recycle()
                }
            }

            RenderedImageFormat.PNG -> {
                ByteArrayOutputStream().use { output ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
                    output.toByteArray()
                }
            }
        }
    }

    private fun outputFormatForPage(pageName: String): RenderedImageFormat {
        return when {
            pageName.endsWith(".jpg", ignoreCase = true) || pageName.endsWith(".jpeg", ignoreCase = true) ->
                RenderedImageFormat.JPEG

            pageName.endsWith(".png", ignoreCase = true) ->
                RenderedImageFormat.PNG

            else -> RenderedImageFormat.PNG
        }
    }

    private fun translatedPageName(
        pageName: String,
        format: RenderedImageFormat,
    ): String {
        val stem = pageName.substringBeforeLast('.', pageName)
        return "$stem.${format.extension}"
    }

    private fun replaceLeafName(path: String, newLeafName: String): String {
        val separatorIndex = path.lastIndexOf('/')
        return if (separatorIndex >= 0) {
            "${path.substring(0, separatorIndex + 1)}$newLeafName"
        } else {
            newLeafName
        }
    }

    private data class TextLayoutSpec(
        val fillLayout: StaticLayout,
        val strokeLayout: StaticLayout,
        val textSize: Float,
        val fits: Boolean,
    )

    private data class RegionRenderStyle(
        val isLightBackground: Boolean,
        val cleanupColor: Int,
        val textColor: Int,
        val strokeColor: Int,
        val textBackgroundColor: Int,
        val referenceLuminance: Int,
        /** White letters (often with a black outline) straight on dark art, outside any bubble. */
        val lightLetters: Boolean = false,
        /** Of [lightLetters]: actually black letters with a white outline. */
        val darkCore: Boolean = false,
        /** Of [lightLetters]: drawn in a small white box (setting) instead of on the art. */
        val narrationBox: Boolean = false,
    )

    private data class RenderedBlockPlan(
        val cleanupRect: RectF,
        val backgroundRect: RectF,
        val contentRect: RectF,
        val angle: Float,
        val pivotX: Float,
        val pivotY: Float,
        val fillLayout: StaticLayout,
        val strokeLayout: StaticLayout,
        val textX: Float,
        val textY: Float,
        val occupiedTextRect: RectF,
        val style: RegionRenderStyle,
        /** False for erase-only bubbles (their words were moved to a neighbour). */
        val hasText: Boolean = true,
        /** Original letter height, used to size the erase mask. */
        val glyphHeight: Float = 0f,
        /** The white bubble around the text, when found: wiped whole instead of [cleanupRect]. */
        val bubble: Bubble? = null,
        /** The OCR box itself (no margin): everything dark in it is wiped when there is no bubble. */
        val textRect: RectF = RectF(),
        /** Blurred halo drawn under outlined text over the art. */
        val glowLayout: StaticLayout? = null,
    )

    private data class ExportMetadata(
        val seriesTitle: String,
        val fallbackChapterTitle: String,
        val translator: String,
    )

    private class ArchiveExportResult(
        val comicInfo: String,
        val firstPageBytes: ByteArray?,
    )

    private data class RenderedPage(
        val fileName: String,
        val bytes: ByteArray,
        val drawn: List<DrawnText> = emptyList(),
    )

    private enum class RenderedImageFormat(
        val extension: String,
    ) {
        JPEG("jpg"),
        PNG("png"),
    }
}
