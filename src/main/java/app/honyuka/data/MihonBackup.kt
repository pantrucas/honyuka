package app.honyuka.data

import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * What Honyuka needs from one of Mihon's automatic backups (the `autobackup` folder (`.tachibk` files)):
 * which translated chapters (Local Source, `local/<manga> (Honyuka)/`) were read, and the
 * user's "Delete after reading" setting.
 *
 * Mihon never deletes Local Source files itself; Honyuka uses this to do it instead.
 */
internal class MihonReadState(
    /** Mihon's `remove_after_read_slots`: -1 off, 0 = the chapter just read, 1 = second-to-last read… */
    val removeAfterReadSlots: Int,
    /** Local manga folder → its chapters as Mihon knows them. */
    val localChapters: Map<String, List<LocalChapter>>,
) {
    class LocalChapter(val fileName: String, val number: Float, val read: Boolean, val bookmarked: Boolean)
}

/**
 * Minimal reader for Mihon's backup format (gzip + protobuf). Only the fields below are read;
 * everything else is skipped, so newer Mihon versions that add fields keep working.
 *
 * Backup: 1 = manga (repeated), 104 = preference (repeated: 1 key, 2 value wrapper).
 * Manga: 1 = source id (0 = Local Source), 2 = url (folder name for local), 16 = chapter.
 * Chapter: 1 = url ("<folder>/<file>"), 4 = read, 5 = bookmark, 9 = number (float).
 */
internal object MihonBackupReader {
    private const val REMOVE_SLOTS_KEY = "remove_after_read_slots"

    fun read(gzipped: InputStream): MihonReadState {
        val bytes = GZIPInputStream(gzipped).use { it.readBytes() }
        var slots = -1
        val local = LinkedHashMap<String, List<MihonReadState.LocalChapter>>()
        ProtoReader(bytes).forEachField { field, reader ->
            when (field) {
                1 -> parseManga(reader.bytes())?.let { (folder, chapters) -> local[folder] = chapters }
                104 -> parsePreference(reader.bytes())?.let { slots = it }
                else -> reader.skip()
            }
        }
        return MihonReadState(slots, local)
    }

    private fun parseManga(bytes: ByteArray): Pair<String, List<MihonReadState.LocalChapter>>? {
        var source = -1L
        var url = ""
        val rawChapters = ArrayList<ByteArray>()
        ProtoReader(bytes).forEachField { field, reader ->
            when (field) {
                1 -> source = reader.varint()
                2 -> url = reader.string()
                16 -> rawChapters += reader.bytes()
                else -> reader.skip()
            }
        }
        if (source != 0L || url.isBlank()) return null
        val chapters = rawChapters.mapNotNull { raw ->
            var chapterUrl = ""
            var read = false
            var bookmark = false
            var number = -1f
            ProtoReader(raw).forEachField { field, reader ->
                when (field) {
                    1 -> chapterUrl = reader.string()
                    4 -> read = reader.varint() != 0L
                    5 -> bookmark = reader.varint() != 0L
                    9 -> number = reader.float()
                    else -> reader.skip()
                }
            }
            val fileName = chapterUrl.removePrefix("$url/")
            if (fileName == chapterUrl || fileName.isBlank() || '/' in fileName) {
                null
            } else {
                MihonReadState.LocalChapter(fileName, number, read, bookmark)
            }
        }
        return url to chapters
    }

    /**
     * Cover link of the manga a download folder belongs to: `downloads/<source> (<LANG>)/<manga>/`.
     * Backup field 101 lists the sources (1 name, 2 id); a manga has 1 source id, 3 title and
     * 9 thumbnail URL. Prefers the same source; any source with that title will do otherwise.
     */
    fun coverUrl(gzipped: InputStream, sourceFolder: String, mangaFolder: String): String? {
        val bytes = GZIPInputStream(gzipped).use { it.readBytes() }
        val sourceNames = HashMap<Long, String>()
        val candidates = ArrayList<Pair<Long, String>>()
        val wantedTitle = normalized(mangaFolder)
        ProtoReader(bytes).forEachField { field, reader ->
            when (field) {
                1 -> {
                    var source = -1L
                    var title = ""
                    var thumbnail = ""
                    ProtoReader(reader.bytes()).forEachField { f, r ->
                        when (f) {
                            1 -> source = r.varint()
                            3 -> title = r.string()
                            9 -> thumbnail = r.string()
                            else -> r.skip()
                        }
                    }
                    if (source != 0L && thumbnail.startsWith("http") && normalized(title) == wantedTitle) {
                        candidates += source to thumbnail
                    }
                }
                101 -> {
                    var name = ""
                    var id = -1L
                    ProtoReader(reader.bytes()).forEachField { f, r ->
                        when (f) {
                            1 -> name = r.string()
                            2 -> id = r.varint()
                            else -> r.skip()
                        }
                    }
                    if (name.isNotBlank()) sourceNames[id] = name
                }
                else -> reader.skip()
            }
        }
        if (candidates.isEmpty()) return null
        val wantedSource = normalized(sourceFolder.replace(Regex("\\s*\\([^)]*\\)\\s*$"), ""))
        return candidates.firstOrNull { (id, _) -> sourceNames[id]?.let(::normalized) == wantedSource }?.second
            ?: candidates.first().second
    }

    /** Letters and digits only, lower case: download folder names drop characters titles may have. */
    private fun normalized(text: String): String = text.lowercase().filter { it.isLetterOrDigit() }

    /** Returns the slots value when this preference is `remove_after_read_slots`. */
    private fun parsePreference(bytes: ByteArray): Int? {
        var key = ""
        var wrapper: ByteArray? = null
        ProtoReader(bytes).forEachField { field, reader ->
            when (field) {
                1 -> key = reader.string()
                2 -> wrapper = reader.bytes()
                else -> reader.skip()
            }
        }
        if (key != REMOVE_SLOTS_KEY) return null
        // Wrapper: 1 = type name, 2 = IntPreferenceValue { 1 = value }.
        var value: Int? = null
        ProtoReader(wrapper ?: return null).forEachField { field, reader ->
            if (field == 2) {
                value = 0 // proto3 omits a zero value
                ProtoReader(reader.bytes()).forEachField { inner, innerReader ->
                    if (inner == 1) value = innerReader.varint().toInt() else innerReader.skip()
                }
            } else {
                reader.skip()
            }
        }
        return value
    }
}

/** Just enough protobuf wire-format decoding for [MihonBackupReader]. */
internal class ProtoReader(private val data: ByteArray) {
    private var pos = 0
    private var wireType = 0

    fun forEachField(block: (field: Int, reader: ProtoReader) -> Unit) {
        while (pos < data.size) {
            val key = rawVarint()
            wireType = (key and 7).toInt()
            val field = (key ushr 3).toInt()
            val before = pos
            block(field, this)
            if (pos == before) skip() // the block ignored the field
        }
    }

    fun varint(): Long = if (wireType == 0) rawVarint() else { skip(); 0L }

    fun bytes(): ByteArray {
        if (wireType != 2) {
            skip()
            return ByteArray(0)
        }
        val length = rawVarint().toInt()
        require(length >= 0 && pos + length <= data.size) { "Corrupt backup" }
        return data.copyOfRange(pos, pos + length).also { pos += length }
    }

    fun string(): String = String(bytes(), Charsets.UTF_8)

    fun float(): Float {
        if (wireType != 5) {
            skip()
            return -1f
        }
        require(pos + 4 <= data.size) { "Corrupt backup" }
        val bits = (data[pos].toInt() and 0xFF) or
            ((data[pos + 1].toInt() and 0xFF) shl 8) or
            ((data[pos + 2].toInt() and 0xFF) shl 16) or
            ((data[pos + 3].toInt() and 0xFF) shl 24)
        pos += 4
        return java.lang.Float.intBitsToFloat(bits)
    }

    fun skip() {
        when (wireType) {
            0 -> rawVarint()
            1 -> pos += 8
            2 -> {
                val length = rawVarint().toInt()
                pos += length
            }
            5 -> pos += 4
            else -> error("Unsupported wire type $wireType")
        }
        require(pos <= data.size) { "Corrupt backup" }
    }

    private fun rawVarint(): Long {
        var result = 0L
        var shift = 0
        while (true) {
            require(pos < data.size && shift < 64) { "Corrupt backup" }
            val b = data[pos++].toInt()
            result = result or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) return result
            shift += 7
        }
    }
}
