package cn.hnist.timetable.importer

import java.io.InputStream
import java.time.LocalDate
import java.time.LocalTime
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler

/**
 * 一个工作表（sheet）：行 × 列的字符串表格。合并单元格已按左上角的值向下/向右填满，
 * 日期/时间单元格按工作簿里的数字格式转成 "yyyy/M/d" / "HH:mm" 这样的文本。
 */
data class XlsxSheet(val name: String, val rows: List<List<String>>)

/**
 * 极简 xlsx 读取器（不依赖 Apache POI）。
 *
 * 实验课表 xlsx 本质是 zip + XML：这里只读 sharedStrings、styles（判断日期/时间格式）、
 * workbook（sheet 名称与顺序）和每个 worksheet。对实验课表这种“表格型”文件足够用，
 * 而且 APK 不会因为引 POI 膨胀十几 MB。
 */
object XlsxReader {

    /** 实验课表不会超过这个规模；上限用来防止异常/超大文件把内存打爆。 */
    private const val MAX_ROWS = 20_000
    private const val MAX_COLS = 256
    private const val MAX_ENTRY_BYTES = 30_000_000

    fun read(input: InputStream): List<XlsxSheet> {
        val files = HashMap<String, ByteArray>()
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val name = entry.name.replace('\\', '/')
                    val size = entry.size
                    if (name.startsWith("xl/") && size > MAX_ENTRY_BYTES) {
                        // 单个 XML 过大：实验课表不可能这么大，直接跳过避免 OOM
                        entry = zip.nextEntry
                        continue
                    }
                    // 只缓存需要的 XML，避免把图片等大文件读进内存
                    if (name == "xl/workbook.xml" ||
                        name == "xl/_rels/workbook.xml.rels" ||
                        name == "xl/sharedStrings.xml" ||
                        name == "xl/styles.xml" ||
                        name.startsWith("xl/worksheets/")
                    ) {
                        files[name] = zip.readBytes()
                    }
                }
                entry = zip.nextEntry
            }
        }
        val shared = files["xl/sharedStrings.xml"]?.let { parseSharedStrings(it) } ?: emptyList()
        val styles = files["xl/styles.xml"]?.let { parseStyles(it) } ?: Styles()
        val date1904 = files["xl/workbook.xml"]?.let { isDate1904(it) } ?: false
        val targets = sheetsInOrder(files["xl/workbook.xml"], files["xl/_rels/workbook.xml.rels"])
        val result = ArrayList<XlsxSheet>()
        if (targets.isNotEmpty()) {
            for ((name, path) in targets) {
                val data = files[path] ?: files["xl/$path"] ?: continue
                result += XlsxSheet(name, parseSheet(data, shared, styles, date1904))
            }
        } else {
            // 兜底：没有 workbook 索引时直接按文件名顺序读
            files.keys.filter { it.startsWith("xl/worksheets/") }.sorted().forEachIndexed { index, path ->
                result += XlsxSheet("Sheet${index + 1}", parseSheet(files.getValue(path), shared, styles, date1904))
            }
        }
        return result
    }

    // ---------- xlsx 内部结构 ----------

    private class Styles(
        val cellXfIsDate: BooleanArray = BooleanArray(0),
        val cellXfIsTime: BooleanArray = BooleanArray(0)
    )

    private fun parseSharedStrings(xml: ByteArray): List<String> {
        val list = ArrayList<String>()
        var inSi = false
        var inT = false
        val sb = StringBuilder()
        sax(xml) { h ->
            h.onStart { name, _ ->
                when (name) {
                    "si" -> { inSi = true; sb.setLength(0) }
                    "t" -> inT = true
                }
            }
            h.onEnd { name ->
                when (name) {
                    "t" -> inT = false
                    "si" -> { list += sb.toString(); inSi = false }
                }
            }
            h.onText { text -> if (inSi && inT) sb.append(text) }
        }
        return list
    }

    private fun parseStyles(xml: ByteArray): Styles {
        val customFormats = HashMap<Int, String>()
        val xfNumFmt = ArrayList<Int>()
        var inNumFmts = false
        var inCellXfs = false
        sax(xml) { h ->
            h.onStart { name, attrs ->
                when (name) {
                    "numFmts" -> inNumFmts = true
                    "cellXfs" -> inCellXfs = true
                    "numFmt" -> if (inNumFmts) {
                        val id = attrs.value("numFmtId")?.toIntOrNull() ?: return@onStart
                        customFormats[id] = attrs.value("formatCode").orEmpty()
                    }
                    "xf" -> if (inCellXfs) {
                        xfNumFmt += attrs.value("numFmtId")?.toIntOrNull() ?: 0
                    }
                }
            }
            h.onEnd { name ->
                when (name) {
                    "numFmts" -> inNumFmts = false
                    "cellXfs" -> inCellXfs = false
                }
            }
        }
        val isDate = BooleanArray(xfNumFmt.size)
        val isTime = BooleanArray(xfNumFmt.size)
        xfNumFmt.forEachIndexed { index, id ->
            val custom = customFormats[id]
            if (custom != null) {
                isDate[index] = isDateFormat(custom)
                isTime[index] = isTimeFormat(custom)
            } else {
                isDate[index] = builtinIsDate(id)
                isTime[index] = builtinIsTime(id)
            }
        }
        return Styles(isDate, isTime)
    }

    /** Excel 内置数字格式里属于“日期”的编号（含中文/WPS 常用的 27-36、50-58）。 */
    private fun builtinIsDate(id: Int): Boolean =
        id in 14..17 || id in 27..36 || id in 50..58 || id == 22

    /** Excel 内置数字格式里属于“时间”的编号。22 = “日期+时间”，日期和时间都要保留。 */
    private fun builtinIsTime(id: Int): Boolean =
        id in 18..21 || id in 45..47 || id == 22

    private fun isDateFormat(code: String): Boolean {
        if (code == "date") return true
        val lower = code.lowercase()
        if (lower.contains('y') || lower.contains('d')) return true
        // 形如 m月d日 但被上面的 d 覆盖；单独的 m 不能判定（可能是分钟）
        return false
    }

    private fun isTimeFormat(code: String): Boolean {
        if (code == "time") return true
        val lower = code.lowercase()
        return (lower.contains('h') || lower.contains('s')) && lower.contains(':')
    }

    private fun isDate1904(xml: ByteArray): Boolean {
        var result = false
        sax(xml) { h ->
            h.onStart { name, attrs ->
                if (name == "workbookPr") {
                    val v = attrs.value("date1904").orEmpty()
                    result = v == "1" || v.equals("true", ignoreCase = true)
                }
            }
        }
        return result
    }

    /** 读 workbook.xml + rels，得到有序的 (sheet 名称, zip 内路径)。 */
    private fun sheetsInOrder(workbook: ByteArray?, rels: ByteArray?): List<Pair<String, String>> {
        if (workbook == null) return emptyList()
        val relMap = HashMap<String, String>()
        if (rels != null) {
            sax(rels) { h ->
                h.onStart { name, attrs ->
                    if (name == "Relationship") {
                        val id = attrs.value("Id") ?: return@onStart
                        val target = attrs.value("Target") ?: return@onStart
                        if (target.contains("worksheets/")) {
                            relMap[id] = if (target.startsWith("/")) target.trimStart('/') else "xl/$target"
                        }
                    }
                }
            }
        }
        val list = ArrayList<Pair<String, String>>()
        sax(workbook) { h ->
            h.onStart { name, attrs ->
                if (name == "sheet") {
                    val sheetName = attrs.value("name") ?: return@onStart
                    val rid = attrs.value("id") ?: attrs.value("r:id") ?: return@onStart
                    val path = relMap[rid] ?: return@onStart
                    list += sheetName to path
                }
            }
        }
        return list
    }

    private fun parseSheet(
        xml: ByteArray,
        shared: List<String>,
        styles: Styles,
        date1904: Boolean
    ): List<List<String>> {
        val cells = HashMap<Long, String>()
        val merges = ArrayList<Pair<String, String>>()
        var maxRow = 0
        var maxCol = 0
        var curRow = -1
        var curCol = -1
        var cellType: String? = null
        var cellStyle = 0
        var inV = false
        var inIsT = false
        val vBuf = StringBuilder()
        sax(xml) { h ->
            h.onStart { name, attrs ->
                when (name) {
                    "row" -> curRow = (attrs.value("r")?.toIntOrNull() ?: (curRow + 1)) - 1
                    "c" -> {
                        val ref = attrs.value("r").orEmpty()
                        val pos = refToPos(ref)
                        curCol = pos?.second ?: (curCol + 1)
                        curRow = pos?.first ?: curRow
                        cellType = attrs.value("t")
                        cellStyle = attrs.value("s")?.toIntOrNull() ?: 0
                        vBuf.setLength(0)
                        inV = false
                        inIsT = false
                    }
                    "v" -> inV = true
                    "t" -> if (inIsT) { /* inline string 的 t */ }
                    "is" -> inIsT = true
                    "mergeCell" -> {
                        val ref = attrs.value("ref").orEmpty()
                        val parts = ref.split(":")
                        if (parts.size == 2) merges += parts[0] to parts[1]
                    }
                }
            }
            h.onEnd { name ->
                if (name == "c") {
                    val raw = vBuf.toString()
                    val text = when (cellType) {
                        "s" -> shared.getOrNull(raw.trim().toIntOrNull() ?: -1).orEmpty()
                        "inlineStr", "str" -> raw
                        "b" -> if (raw.trim() == "1") "TRUE" else "FALSE"
                        "e" -> ""
                        else -> formatNumeric(raw, cellStyle, styles, date1904)
                    }
                    if (text.isNotEmpty() && curRow in 0 until MAX_ROWS && curCol in 0 until MAX_COLS) {
                        cells[curRow.toLong() * 100_000L + curCol] = text
                        maxRow = maxOf(maxRow, curRow + 1)
                        maxCol = maxOf(maxCol, curCol + 1)
                    }
                } else if (name == "v") {
                    inV = false
                } else if (name == "is") {
                    inIsT = false
                }
            }
            h.onText { text -> if (inV || inIsT) vBuf.append(text) }
        }
        // 合并单元格：把左上角的值填满整个范围
        for ((a, b) in merges) {
            val pa = refToPos(a) ?: continue
            val pb = refToPos(b) ?: continue
            val value = cells[pa.first.toLong() * 100_000L + pa.second] ?: continue
            for (r in pa.first.coerceAtLeast(0)..minOf(pb.first, MAX_ROWS - 1)) {
                for (c in pa.second.coerceAtLeast(0)..minOf(pb.second, MAX_COLS - 1)) {
                    cells.putIfAbsent(r.toLong() * 100_000L + c, value)
                    maxRow = maxOf(maxRow, r + 1)
                    maxCol = maxOf(maxCol, c + 1)
                }
            }
        }
        return (0 until maxRow).map { r ->
            (0 until maxCol).map { c -> cells[r.toLong() * 100_000L + c].orEmpty() }
        }
    }

    private fun formatNumeric(raw: String, style: Int, styles: Styles, date1904: Boolean): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val num = trimmed.toDoubleOrNull() ?: return trimmed
        val isDate = styles.cellXfIsDate.getOrNull(style) == true
        val isTime = styles.cellXfIsTime.getOrNull(style) == true
        if (isDate || isTime) {
            val serial = num
            val base = if (date1904) LocalDate.of(1904, 1, 1) else LocalDate.of(1899, 12, 30)
            val days = Math.floor(serial).toLong()
            val fraction = serial - days
            val date = base.plusDays(days)
            if (isDate && isTime) {
                val time = LocalTime.ofSecondOfDay(Math.round(fraction * 86400.0).coerceIn(0, 86399))
                return "${date.year}/${date.monthValue}/${date.dayOfMonth} ${time.hour}:${time.minute.toString().padStart(2, '0')}"
            }
            if (isTime) {
                val time = LocalTime.ofSecondOfDay(Math.round(fraction * 86400.0).coerceIn(0, 86399))
                return "${time.hour}:${time.minute.toString().padStart(2, '0')}"
            }
            return "${date.year}/${date.monthValue}/${date.dayOfMonth}"
        }
        return if (num == Math.floor(num) && !num.isInfinite()) {
            num.toLong().toString()
        } else {
            trimmed
        }
    }

    /** "B4" → (row=3, col=1)，0 基。 */
    private fun refToPos(ref: String): Pair<Int, Int>? {
        if (ref.isEmpty()) return null
        var col = 0
        var i = 0
        while (i < ref.length && ref[i].isLetter()) {
            col = col * 26 + (ref[i].uppercaseChar() - 'A' + 1)
            i++
        }
        if (col == 0) return null
        val row = ref.substring(i).toIntOrNull() ?: return null
        return (row - 1) to (col - 1)
    }

    // ---------- SAX 小工具 ----------

    private class Handler {
        private var startBlock: ((String, Attrs) -> Unit)? = null
        private var endBlock: ((String) -> Unit)? = null
        private var textBlock: ((String) -> Unit)? = null

        fun onStart(block: (String, Attrs) -> Unit) { startBlock = block }
        fun onEnd(block: (String) -> Unit) { endBlock = block }
        fun onText(block: (String) -> Unit) { textBlock = block }
        fun dispatchStart(name: String, attrs: Attrs) { startBlock?.invoke(name, attrs) }
        fun dispatchEnd(name: String) { endBlock?.invoke(name) }
        fun dispatchText(text: String) { textBlock?.invoke(text) }
    }

    private class Attrs(private val attrs: Attributes?) {
        fun value(name: String): String? {
            if (attrs == null) return null
            attrs.getValue(name)?.let { return it }
            attrs.getValue("", name)?.let { return it }
            for (i in 0 until attrs.length) {
                val qName = attrs.getQName(i)
                if (qName == name || qName.endsWith(":$name")) return attrs.getValue(i)
            }
            return null
        }
    }

    private fun localName(qName: String?): String {
        val n = qName.orEmpty()
        val idx = n.indexOf(':')
        return if (idx >= 0) n.substring(idx + 1) else n
    }

    private fun sax(xml: ByteArray, configure: (Handler) -> Unit) {
        val handler = Handler()
        configure(handler)
        val factory = SAXParserFactory.newInstance()
        factory.isNamespaceAware = false
        val parser = factory.newSAXParser()
        parser.parse(
            java.io.ByteArrayInputStream(xml),
            object : DefaultHandler() {
                override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                    handler.dispatchStart(XlsxReader.localName(qName), Attrs(attributes))
                }

                override fun endElement(uri: String?, localName: String?, qName: String?) {
                    handler.dispatchEnd(XlsxReader.localName(qName))
                }

                override fun characters(ch: CharArray, start: Int, length: Int) {
                    handler.dispatchText(String(ch, start, length))
                }
            }
        )
    }
}
