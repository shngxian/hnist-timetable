package cn.hnist.timetable.importer

import cn.hnist.timetable.data.TimetableRepo
import cn.hnist.timetable.model.Course
import cn.hnist.timetable.model.Timetable
import java.time.LocalDate
import java.time.LocalTime

/**
 * 一条实验课安排（xlsx 实验课表里的一行；节次不连续时会拆成多条）。
 *
 * 支持两种表格格式：
 *  - 周次 + 星期 + 节次（教务/实验中心发的课表，如“第9周 周一 5-6节”）；
 *  - 日期 + 开始/结束时间（如实验系统导出的“2026/9/22 10:00-11:30”）。
 */
data class LabEntry(
    val weeks: List<Int>,
    val date: LocalDate?,
    val weekday: Int?,
    val startNode: Int?,
    val nodeCount: Int?,
    val startTime: LocalTime?,
    val endTime: LocalTime?,
    val courseName: String,
    val labName: String,
    val category: String,
    val labRoom: String,
    val roomNo: String,
    val classText: String,
    val classTokens: List<String>,
    val teacher: String,
    val students: String,
    val batch: String,
    val hours: String
) {
    val room: String get() = listOf(labRoom, roomNo).filter { it.isNotBlank() }.joinToString(" ")

    val displayName: String get() = labName.ifBlank { courseName }

    val searchText: String
        get() = listOf(
            displayName, courseName, category, labRoom, roomNo, classText,
            teacher, students, batch, hours,
            weeks.joinToString(","),
            weekday?.toString().orEmpty(),
            startNode?.toString().orEmpty()
        ).joinToString(" ")
}

/**
 * 实验课表 xlsx 的解析、筛选与导入。
 *
 * 解析不依赖网络、不依赖 Android 控件，全部是纯 Kotlin → 单元测试可以直接用表格数据驱动。
 */
object LabSheetImporter {

    /** xlsx 导入的实验课标记：重复导入时先移除上一批。 */
    const val XLSX_COURSE_NUMBER = "XLSX"

    private const val MAX_WEEK = 30

    /** 表头识别结果：列名 → 列下标（0 基）。 */
    private val HEADER_ALIASES: Map<String, List<String>> = linkedMapOf(
        "week" to listOf("周次", "教学周", "上课周次", "上课周", "周"),
        "weekday" to listOf("星期", "周几", "星期几", "上课星期"),
        "period" to listOf("节次", "上课节次", "节"),
        "date" to listOf("日期", "上课日期", "实验日期", "年月日"),
        "timeRange" to listOf("时间", "上课时间", "实验时间", "时间段"),
        "startTime" to listOf("开始时间", "起始时间", "上课开始时间"),
        "endTime" to listOf("结束时间", "下课时间", "上课结束时间"),
        "labName" to listOf("实验项目", "实验名称", "项目名称", "实验内容", "实训项目", "项目"),
        "courseName" to listOf("课程名", "课程名称", "课程"),
        "category" to listOf("实验类别", "实验类型", "类别", "类型"),
        "labRoom" to listOf("实验分室", "实验室", "分室", "实验地点"),
        "roomNo" to listOf("房间号", "教室号", "教室", "上课地点", "地点"),
        "classes" to listOf("专业班级", "教学班", "行政班", "上课班级", "班级"),
        "teacher" to listOf("指导老师", "指导教师", "任课教师", "上课教师", "教师", "老师"),
        "students" to listOf("人数", "学生人数"),
        "batch" to listOf("批次"),
        "hours" to listOf("实验学时", "学时")
    )

    /** 表头行里必须至少出现的字段组，用来判断哪一行才是真表头。 */
    private val CORE_FIELDS = listOf(
        listOf("week", "date"),
        listOf("period", "timeRange", "startTime"),
        listOf("labName", "courseName"),
        listOf("classes")
    )

    data class ParseResult(
        val entries: List<LabEntry>,
        val sheetNames: List<String>,
        val headerRow: Int,
        val totalRows: Int,
        val skippedRows: Int,
        val classTokens: List<Pair<String, Int>>,
        val missingFields: List<String>
    )

    data class Filter(
        val classes: Set<String> = emptySet(),
        val include: List<String> = emptyList(),
        val exclude: List<String> = emptyList()
    ) {
        fun matches(e: LabEntry): Boolean {
            // 精确匹配班级 token（选“自动24-1BF”不会连带命中“自动24-1BF-1/-2”分组）
            if (classes.isNotEmpty() && classes.none { e.classTokens.contains(it) }) return false
            val text = e.searchText
            if (include.any { !text.contains(it, ignoreCase = true) }) return false
            if (exclude.any { text.contains(it, ignoreCase = true) }) return false
            return true
        }
    }

    // ---------- 解析 ----------

    fun parse(sheets: List<XlsxSheet>): ParseResult {
        val entries = ArrayList<LabEntry>()
        val classCounts = HashMap<String, Int>()
        var headerRow = -1
        var totalRows = 0
        var skipped = 0
        val missing = LinkedHashSet<String>()
        val usedSheets = ArrayList<String>()
        for (sheet in sheets) {
            val header = detectHeader(sheet.rows) ?: continue
            usedSheets += sheet.name
            if (headerRow < 0) headerRow = header.rowIndex
            val cols = header.columns
            val nameCol = cols["labName"] ?: cols["courseName"]
            if (nameCol == null) { missing += "实验项目/课程名"; continue }
            if (!cols.containsKey("week") && !cols.containsKey("date")) missing += "周次/日期"
            if (!cols.containsKey("period") && !cols.containsKey("timeRange") &&
                !(cols.containsKey("startTime") && cols.containsKey("endTime"))
            ) missing += "节次/时间"
            if (!cols.containsKey("classes")) missing += "专业班级"
            for (r in header.rowIndex + 1 until sheet.rows.size) {
                val row = sheet.rows[r]
                totalRows++
                if (row.all { it.isBlank() }) continue
                val parsed = parseRow(row, cols)
                if (parsed.isEmpty()) { skipped++; continue }
                entries += parsed
                for (e in parsed) for (t in e.classTokens) classCounts[t] = (classCounts[t] ?: 0) + 1
            }
        }
        val tokens = classCounts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key to it.value }
        return ParseResult(
            entries = entries,
            sheetNames = usedSheets,
            headerRow = headerRow,
            totalRows = totalRows,
            skippedRows = skipped,
            classTokens = tokens,
            missingFields = missing.toList()
        )
    }

    private class Header(val rowIndex: Int, val columns: Map<String, Int>)

    private fun detectHeader(rows: List<List<String>>): Header? {
        var best: Header? = null
        var bestScore = 0
        val limit = minOf(rows.size, 20)
        for (r in 0 until limit) {
            val row = rows[r]
            val columns = HashMap<String, Int>()
            // 第一遍：表头文字与别名完全一致的列先占位，避免“课程号”把“课程名”的列抢走
            row.forEachIndexed { c, cell ->
                val field = exactFieldOf(cell) ?: return@forEachIndexed
                if (!columns.containsKey(field)) columns[field] = c
            }
            // 第二遍：包含匹配兜底（如“上课日期”包含“日期”、“指导教师”包含“教师”）
            row.forEachIndexed { c, cell ->
                if (columns.containsValue(c)) return@forEachIndexed
                val field = fuzzyFieldOf(cell) ?: return@forEachIndexed
                if (!columns.containsKey(field)) columns[field] = c
            }
            val score = columns.size
            if (score < 3) continue
            var finalScore = score
            if (CORE_FIELDS.all { group -> group.any { columns.containsKey(it) } }) finalScore += 100
            if (finalScore > bestScore) {
                bestScore = finalScore
                best = Header(r, columns)
            }
        }
        return best
    }

    private fun exactFieldOf(header: String): String? {
        val h = normalize(header)
        if (h.isEmpty()) return null
        for ((field, aliases) in HEADER_ALIASES) {
            if (aliases.any { normalize(it) == h }) return field
        }
        return null
    }

    private fun fuzzyFieldOf(header: String): String? {
        val h = normalize(header)
        if (h.isEmpty()) return null
        var best: String? = null
        var bestLen = 0
        for ((field, aliases) in HEADER_ALIASES) {
            // “课程号/教师号”这类编号列不能模糊匹配成课程名/教师
            if ((field == "courseName" || field == "teacher") && h.endsWith("号")) continue
            for (alias in aliases) {
                val a = normalize(alias)
                if (a.isEmpty()) continue
                if (h.contains(a) && a.length > bestLen) {
                    best = field
                    bestLen = a.length
                }
            }
        }
        return best
    }

    private fun normalize(s: String): String =
        s.replace("\uFEFF", "").replace("\u00A0", " ").trim()
            .replace(Regex("\\s+"), "")
            .replace("（", "(").replace("）", ")")

    private fun parseRow(row: List<String>, cols: Map<String, Int>): List<LabEntry> {
        fun cell(field: String): String {
            val idx = cols[field] ?: return ""
            return row.getOrNull(idx)?.trim().orEmpty()
        }

        val labName = cell("labName")
        val courseName = cell("courseName")
        if (labName.isBlank() && courseName.isBlank()) return emptyList()

        val weekText = cell("week")
        val dateText = cell("date")
        val periodText = cell("period")
        val timeText = cell("timeRange")
        val startTimeText = cell("startTime")
        val endTimeText = cell("endTime")
        val weekdayText = cell("weekday")

        val weeks = parseWeeks(weekText)
        var date = parseDate(dateText) ?: parseDate(timeText)
        val weekday = parseWeekday(weekdayText)
        val blocks = parsePeriods(periodText)
        var (startAt, endAt) = parseTimeRange(timeText, startTimeText, endTimeText)
        // 有些表把“2026/9/22 10:00-11:30”整串写在一个格子里：日期/时间互相兜底
        if (startAt == null || endAt == null) {
            val fromDateCell = parseTimeRange(dateText, "", "")
            if (startAt == null) startAt = fromDateCell.first
            if (endAt == null) endAt = fromDateCell.second
        }
        // 必须有时间信息，否则这条没法落到课表上
        if (blocks.isEmpty() && (startAt == null || endAt == null)) return emptyList()
        if (weeks.isEmpty() && date == null && weekday == null && blocks.isEmpty()) return emptyList()

        val classText = cell("classes").trim()
        val tokens = classText.split(Regex("[、,，;；\\s]+"))
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        val base = LabEntry(
            weeks = weeks,
            date = date,
            weekday = weekday,
            startNode = null,
            nodeCount = null,
            startTime = startAt,
            endTime = endAt,
            courseName = courseName,
            labName = labName,
            category = cell("category"),
            labRoom = cell("labRoom"),
            roomNo = cell("roomNo"),
            classText = classText,
            classTokens = tokens.ifEmpty { if (classText.isNotBlank()) listOf(classText) else emptyList() },
            teacher = clean(cell("teacher")),
            students = cell("students"),
            batch = cell("batch"),
            hours = cell("hours")
        )
        if (blocks.isEmpty()) return listOf(base)
        return blocks.map { (start, count) ->
            base.copy(startNode = start, nodeCount = count)
        }
    }

    private fun clean(s: String): String = s.replace(Regex("[\\s\u00A0]+"), "").trim()

    /** 全角/中文分隔符统一成半角，兼容 WPS/中文输入法。 */
    private fun normalizeSeparators(text: String): String = text
        .replace('～', '-').replace('－', '-').replace('—', '-').replace('–', '-')
        .replace('，', ',').replace('、', ',').replace('；', ',').replace(';', ',')
        .replace('／', '/').replace('．', '.')

    fun parseWeeks(text: String): List<Int> {
        if (text.isBlank()) return emptyList()
        val normalized = normalizeSeparators(text)
        val result = LinkedHashSet<Int>()
        for (part in normalized.split(',')) {
            val p = part.trim()
            if (p.isEmpty()) continue
            val m = Regex("(\\d{1,2})\\s*[-~—–至到]+\\s*(\\d{1,2})").find(p)
            if (m != null) {
                val a = m.groupValues[1].toIntOrNull() ?: continue
                val b = m.groupValues[2].toIntOrNull() ?: continue
                if (b in a until a + 30) for (w in a..b) if (w in 1..MAX_WEEK) result += w
            } else {
                val n = p.filter { it.isDigit() }.toIntOrNull() ?: continue
                if (n in 1..MAX_WEEK) result += n
            }
        }
        return result.sorted()
    }

    fun parseWeekday(text: String): Int? {
        val t = text.trim()
        if (t.isEmpty()) return null
        val map = mapOf(
            "一" to 1, "二" to 2, "三" to 3, "四" to 4, "五" to 5, "六" to 6, "日" to 7, "天" to 7,
            "1" to 1, "2" to 2, "3" to 3, "4" to 4, "5" to 5, "6" to 6, "7" to 7
        )
        // 兼容“一”“周一”“星期一”“星期1”等写法：取第一个能识别的数字/中文数字
        for (ch in t) {
            val key = ch.toString()
            if (key in map) return map[key]
        }
        return null
    }

    /** “5-6”/“1、2、3、4”/“5~8”/“9.、10” → [(5,2)] / [(1,4)] / [(5,4)] / [(9,2)] */
    fun parsePeriods(text: String): List<Pair<Int, Int>> {
        if (text.isBlank()) return emptyList()
        // 注意：“9.、10” 这种要把点号当分隔符，但 “1.5” 不存在；统一处理
        val normalized = normalizeSeparators(text).replace('/', ',')
        val numbers = ArrayList<Int>()
        for (part in normalized.split(',')) {
            val p = part.trim().replace(" ", "")
            if (p.isEmpty()) continue
            val range = Regex("(\\d{1,2})\\s*[-~—–.．至到]+\\s*(\\d{1,2})").find(p)
            if (range != null) {
                val a = range.groupValues[1].toIntOrNull() ?: continue
                val b = range.groupValues[2].toIntOrNull() ?: continue
                if (b in a..a + 20) for (i in a..b) numbers += i
            } else {
                val digits = p.filter { it.isDigit() }
                if (digits.isNotEmpty()) numbers += digits.toInt()
            }
        }
        if (numbers.isEmpty()) return emptyList()
        val sorted = numbers.distinct().sorted().filter { it in 1..MAX_WEEK }
        if (sorted.isEmpty()) return emptyList()
        val blocks = ArrayList<Pair<Int, Int>>()
        var start = sorted[0]
        var prev = sorted[0]
        for (i in 1 until sorted.size) {
            val v = sorted[i]
            if (v == prev + 1) {
                prev = v
            } else {
                blocks += start to (prev - start + 1)
                start = v
                prev = v
            }
        }
        blocks += start to (prev - start + 1)
        return blocks
    }

    private fun parseDate(text: String): LocalDate? {
        val t = normalizeSeparators(text).trim()
        if (t.isEmpty()) return null
        // 去掉“2026/9/22 0:00:00”后面的时间部分
        val head = t.split(' ').firstOrNull().orEmpty()
        val m = Regex("(\\d{4})\\s*[-/.年]\\s*(\\d{1,2})\\s*[-/.月]\\s*(\\d{1,2})").find(head)
        if (m != null) {
            return runCatching {
                LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
            }.getOrNull()
        }
        return null
    }

    private fun parseTime(text: String): LocalTime? {
        val t = text.trim()
        if (t.isEmpty()) return null
        val m = Regex("(\\d{1,2})\\s*[:：点时]\\s*(\\d{1,2})?").find(t) ?: return null
        val h = m.groupValues[1].toIntOrNull() ?: return null
        val min = m.groupValues[2].ifBlank { "0" }.toIntOrNull() ?: 0
        if (h !in 0..23 || min !in 0..59) return null
        return LocalTime.of(h, min)
    }

    private fun parseTimeRange(rangeText: String, startText: String, endText: String): Pair<LocalTime?, LocalTime?> {
        val start0 = parseTime(startText)
        val end0 = parseTime(endText)
        if (start0 != null && end0 != null) return start0 to end0
        if (rangeText.isNotBlank()) {
            val parts = normalizeSeparators(rangeText).split(Regex("\\s*[-~至到]\\s*"))
            val a = parts.getOrNull(0)?.let { parseTime(it) }
            val b = parts.getOrNull(1)?.let { parseTime(it) }
            if (a != null && b != null) return a to b
            if (start0 == null && a != null) return a to end0
        }
        return start0 to end0
    }

    // ---------- 转换成课表 ----------

    fun convert(entries: List<LabEntry>, timetable: Timetable): Pair<List<Course>, Int> {
        val startDate = runCatching { LocalDate.parse(timetable.startDate) }.getOrNull()
        val list = ArrayList<Course>()
        var skipped = 0
        for (e in entries) {
            val weeks = e.weeks.ifEmpty {
                val d = e.date
                if (d != null && startDate != null) {
                    listOf(TimetableRepo.weekOf(startDate, d)).filter { it >= 1 }
                } else {
                    emptyList()
                }
            }
            if (weeks.isEmpty()) { skipped++; continue }
            val day = e.date?.dayOfWeek?.value ?: e.weekday ?: 0
            if (day !in 1..7) { skipped++; continue }
            val nodes = when {
                e.startNode != null && e.nodeCount != null && e.startNode >= 1 && e.nodeCount >= 1 ->
                    e.startNode to e.nodeCount
                e.startTime != null && e.endTime != null ->
                    ExpImporter.mapNodes(e.startTime, e.endTime, timetable.nodeTimes)
                else -> null
            }
            if (nodes == null) { skipped++; continue }
            val room = e.room
            val noteParts = ArrayList<String>()
            if (e.courseName.isNotBlank() && e.courseName != e.displayName) noteParts += "课程：${e.courseName}"
            if (e.category.isNotBlank()) noteParts += "类别：${e.category}"
            if (e.classText.isNotBlank()) noteParts += "班级：${e.classText}"
            if (e.hours.isNotBlank()) noteParts += "学时：${e.hours}"
            if (e.students.isNotBlank()) noteParts += "人数：${e.students}"
            if (e.batch.isNotBlank()) noteParts += "批次：${e.batch}"
            val weekDesc = "第${weeks.joinToString("、")}周 ${weekdayName(day)} " +
                "第${nodes.first}-${nodes.first + nodes.second - 1}节" +
                if (room.isNotBlank()) " $room" else ""
            list += Course(
                courseName = e.displayName,
                courseNumber = XLSX_COURSE_NUMBER,
                sequence = e.batch,
                teacher = e.teacher,
                credit = 0.0,
                property = "实验",
                examType = "",
                day = day,
                startNode = nodes.first,
                nodeCount = nodes.second,
                weeks = weeks,
                weekDesc = weekDesc,
                campus = "",
                building = "",
                room = room,
                colorIndex = 11,
                note = noteParts.joinToString(" · ")
            )
        }
        return list to skipped
    }

    /** 合并进现有课表：移除上一批 xlsx 导入的实验课，再追加新的（不动手动课和 VPN 导入的实验课）。 */
    fun merge(timetable: Timetable, entries: List<LabEntry>): Pair<Timetable, Int> {
        val (converted, skipped) = convert(entries, timetable)
        val kept = timetable.courses.filterNot { it.courseNumber == XLSX_COURSE_NUMBER }
        val maxUsed = (kept + converted).filter { it.weeks.isNotEmpty() }
            .maxOfOrNull { it.weeks.max() } ?: 0
        val merged = timetable.copy(
            totalWeeks = maxOf(timetable.totalWeeks, maxUsed).coerceAtMost(MAX_WEEK),
            courses = (kept + converted).sortedWith(compareBy({ it.day }, { it.startNode }))
        )
        return merged to skipped
    }

    fun weekdayName(day: Int): String = when (day) {
        1 -> "周一"; 2 -> "周二"; 3 -> "周三"; 4 -> "周四"; 5 -> "周五"; 6 -> "周六"; 7 -> "周日"
        else -> "周?"
    }

    /** 方便 UI 显示：过滤后的条目对应多少节课。 */
    fun filter(entries: List<LabEntry>, filter: Filter): List<LabEntry> =
        entries.filter { filter.matches(it) }
}
