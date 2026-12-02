package cn.hnist.timetable.importer

import cn.hnist.timetable.model.Course
import cn.hnist.timetable.model.NodeTime
import cn.hnist.timetable.model.Timetable
import java.io.ByteArrayInputStream
import java.time.LocalDate
import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LabSheetImporterTest {

    private val nodeTimes = listOf(
        NodeTime(1, "08:00", "08:45"), NodeTime(2, "08:55", "09:40"),
        NodeTime(3, "10:00", "10:45"), NodeTime(4, "10:55", "11:40"),
        NodeTime(5, "14:30", "15:15"), NodeTime(6, "15:25", "16:10"),
        NodeTime(7, "16:20", "17:05"), NodeTime(8, "17:15", "18:00"),
        NodeTime(9, "19:30", "20:15"), NodeTime(10, "20:25", "21:10"),
        NodeTime(11, "21:20", "22:05"), NodeTime(12, "22:15", "23:00")
    )

    private fun timetable(courses: List<Course> = emptyList()) = Timetable(
        semesterName = "2026-2027 秋季学期",
        startDate = "2026-09-07",
        totalWeeks = 18,
        studentName = "张三",
        studentId = "20240000001",
        nodeTimes = nodeTimes,
        courses = courses,
        unscheduled = emptyList(),
        importedAt = 0L
    )

    private fun normalCourse() = Course(
        courseName = "概率论与数理统计A", courseNumber = "71A5G0110", sequence = "01",
        teacher = "张老师", credit = 3.0, property = "必修", examType = "考试",
        day = 1, startNode = 1, nodeCount = 2, weeks = (1..16).toList(),
        weekDesc = "1-16周", campus = "南院", building = "15号教学楼", room = "15213",
        colorIndex = 1
    )

    private fun vpnExpCourse() = Course(
        courseName = "电表的改装与定标", courseNumber = ExpImporter.EXP_COURSE_NUMBER,
        sequence = "", teacher = "李老师", credit = 0.0, property = "实验", examType = "",
        day = 2, startNode = 9, nodeCount = 2, weeks = listOf(3),
        weekDesc = "第3周 19:30-21:00", campus = "", building = "", room = "6411",
        colorIndex = 11
    )

    private fun oldXlsxCourse() = Course(
        courseName = "旧的 xlsx 实验", courseNumber = LabSheetImporter.XLSX_COURSE_NUMBER,
        sequence = "", teacher = "旧老师", credit = 0.0, property = "实验", examType = "",
        day = 5, startNode = 1, nodeCount = 2, weeks = listOf(1),
        weekDesc = "旧", campus = "", building = "", room = "999",
        colorIndex = 11
    )

    private fun loadFixtureSheets(): List<XlsxSheet> {
        val bytes = javaClass.classLoader!!.getResourceAsStream("xlsx/lab_sample.xlsx")
            ?: error("fixture xlsx/lab_sample.xlsx not found")
        return XlsxReader.read(ByteArrayInputStream(bytes.readBytes()))
    }

    private fun parseFixture(): LabSheetImporter.ParseResult =
        LabSheetImporter.parse(loadFixtureSheets())

    // ---------- xlsx 读取 ----------

    @Test
    fun readsXlsxAndFillsMergedTitleCells() {
        val sheets = loadFixtureSheets()
        assertEquals(1, sheets.size)
        assertEquals("电子信息与通信技术实验中心课表", sheets[0].name)
        val rows = sheets[0].rows
        // 第 1 行是 B1:O1 合并单元格，值要向右填满
        assertTrue(rows[0][1].contains("实验课表"))
        assertEquals(rows[0][1], rows[0][13])
        // 第 2 行 A2:D2 合并
        assertTrue(rows[1][0].contains("学院"))
        assertEquals(rows[1][0], rows[1][3])
        // 第 3 行是表头
        assertEquals("周次", rows[2][1])
        assertEquals("专业班级", rows[2][10])
    }

    // ---------- 表头与行解析 ----------

    @Test
    fun detectsHeaderRowAndParsesAllRows() {
        val result = parseFixture()
        assertEquals(2, result.headerRow)          // 0 基：第 3 行
        assertEquals(13, result.entries.size)
        assertTrue(result.sheetNames.contains("电子信息与通信技术实验中心课表"))
        assertTrue(result.missingFields.isEmpty())
    }

    @Test
    fun parsesPeriodVariants() {
        assertEquals(listOf(5 to 2), LabSheetImporter.parsePeriods("5-6"))
        assertEquals(listOf(9 to 4), LabSheetImporter.parsePeriods("9-12"))
        assertEquals(listOf(1 to 4), LabSheetImporter.parsePeriods("1、2、3、4"))
        assertEquals(listOf(5 to 4), LabSheetImporter.parsePeriods("5~8"))
        assertEquals(listOf(9 to 2), LabSheetImporter.parsePeriods("9.、10"))
        assertEquals(listOf(1 to 2), LabSheetImporter.parsePeriods("1——2"))
        assertEquals(listOf(9 to 2), LabSheetImporter.parsePeriods("9，10"))
        assertEquals(listOf(5 to 3), LabSheetImporter.parsePeriods("5、6、7"))
        // 非连续：拆成两块
        assertEquals(listOf(1 to 2, 5 to 2), LabSheetImporter.parsePeriods("1、2、5、6"))
        assertTrue(LabSheetImporter.parsePeriods("").isEmpty())
    }

    @Test
    fun parsesWeekAndWeekdayVariants() {
        assertEquals(listOf(9), LabSheetImporter.parseWeeks("9"))
        assertEquals(listOf(9), LabSheetImporter.parseWeeks("第9周"))
        assertEquals(listOf(9, 10), LabSheetImporter.parseWeeks("9-10"))
        assertEquals(listOf(2, 3), LabSheetImporter.parseWeeks("2、3"))
        assertEquals(1, LabSheetImporter.parseWeekday("一"))
        assertEquals(6, LabSheetImporter.parseWeekday("六"))
        assertEquals(7, LabSheetImporter.parseWeekday("日"))
        assertEquals(3, LabSheetImporter.parseWeekday("3"))
    }

    @Test
    fun normalizesMessyCellsFromRealFile() {
        val entries = parseFixture().entries

        // 数值星期
        assertTrue(entries.any { it.displayName == "组态软件应用及化工厂组态设计" && it.weekday == 1 })
        // 多班级（中文顿号）
        val multiClass = entries.first { it.classText.contains("电气24-1BF、电气24-2BF") }
        assertTrue(multiClass.classTokens.containsAll(listOf("电气24-1BF", "电气24-2BF")))
        // 多空格分隔的两个班
        assertTrue(entries.any { it.classText.contains("自动化23-1班-3组") && it.classTokens.size >= 2 })
        // “9.、10” → 第9-10节
        val gpio = entries.first { it.displayName.contains("GPIO") }
        assertEquals(9, gpio.startNode)
        assertEquals(2, gpio.nodeCount)
        // 实验分室为空时，房间号照样保留
        assertTrue(entries.any { it.labRoom.isBlank() && it.room.isNotBlank() })
        // 多房间号原样保留
        assertTrue(entries.any { it.room.contains("18404") && it.room.contains("17301") })
        // “9-10” 这种周次范围
        assertTrue(entries.any { it.weeks == listOf(9, 10) })
    }

    // ---------- 筛选 ----------

    @Test
    fun filtersByClassAndKeywords() {
        val entries = parseFixture().entries
        val byClass = LabSheetImporter.filter(entries, LabSheetImporter.Filter(classes = setOf("自动24-1BF-1")))
        assertEquals(1, byClass.size)
        assertTrue(byClass.all { it.classTokens.contains("自动24-1BF-1") })
        // 精确匹配：选父班级（自动24-1BF）不会连带命中其分组（-1/-2）
        assertTrue(LabSheetImporter.filter(entries, LabSheetImporter.Filter(classes = setOf("自动24-1BF"))).isEmpty())

        val byInclude = LabSheetImporter.filter(entries, LabSheetImporter.Filter(include = listOf("锡焊")))
        assertEquals(1, byInclude.size)
        assertEquals("锡焊技术", byInclude[0].displayName)

        val byExclude = LabSheetImporter.filter(entries, LabSheetImporter.Filter(exclude = listOf("模拟电路实验")))
        assertTrue(byExclude.isNotEmpty())
        assertTrue(byExclude.none { it.courseName == "模拟电路实验" })

        // 班级 + 关键词组合
        val combined = LabSheetImporter.filter(
            entries,
            LabSheetImporter.Filter(classes = setOf("电气24-1BF"), include = listOf("DSP"))
        )
        assertTrue(combined.isNotEmpty())
        assertTrue(combined.all { it.classText.contains("电气24-1BF") })
    }

    // ---------- 转换成课表 ----------

    @Test
    fun convertsToCoursesWithNote() {
        val entries = parseFixture().entries
        val one = entries.first { it.displayName == "单容水箱对象特性测试" && it.weekday == 1 }
        val (courses, skipped) = LabSheetImporter.convert(listOf(one), timetable())
        assertEquals(0, skipped)
        val c = courses.single()
        assertEquals(LabSheetImporter.XLSX_COURSE_NUMBER, c.courseNumber)
        assertEquals("单容水箱对象特性测试", c.courseName)
        assertEquals(9, c.weeks.single())
        assertEquals(1, c.day)
        assertEquals(5, c.startNode)
        assertEquals(2, c.nodeCount)
        assertEquals("实验", c.property)
        assertTrue(c.room.contains("过程控制实验室"))
        assertTrue(c.room.contains("16404/405"))
        assertTrue(c.note.contains("课程：过程控制"))
        assertTrue(c.note.contains("类别：验证"))
        assertTrue(c.note.contains("班级：自动24-1BF-1"))
        // 卡片名字用实验项目，课程名放在备注里
        assertTrue(!c.courseName.contains("过程控制"))
    }

    @Test
    fun convertsDateAndTimeFormat() {
        val rows = listOf(
            listOf("日期", "开始时间", "结束时间", "实验项目", "专业班级", "实验分室", "房间号", "指导老师"),
            listOf("2026/9/22", "10:00", "11:30", "气垫导轨测重力加速度", "电信25-1BF", "实验室A", "101", "张老师")
        )
        val result = LabSheetImporter.parse(listOf(XlsxSheet("日期表", rows)))
        assertEquals(1, result.entries.size)
        val e = result.entries.single()
        assertEquals(LocalDate.of(2026, 9, 22), e.date)
        assertEquals(LocalTime.of(10, 0), e.startTime)
        val (courses, skipped) = LabSheetImporter.convert(result.entries, timetable())
        assertEquals(0, skipped)
        val c = courses.single()
        assertEquals(3, c.weeks.single())   // 9/22 = 第3周（9/7 开学）
        assertEquals(2, c.day)              // 周二
        assertEquals(3, c.startNode)        // 10:00-11:30 → 第3-4节
        assertEquals(2, c.nodeCount)
    }

    @Test
    fun parsesFullWidthSeparators() {
        assertEquals(listOf(5 to 2), LabSheetImporter.parsePeriods("5～6"))
        assertEquals(listOf(9 to 2), LabSheetImporter.parsePeriods("9－10"))
        assertEquals(listOf(1 to 1, 3 to 1), LabSheetImporter.parsePeriods("1；3"))
        assertEquals(16, LabSheetImporter.parseWeeks("1～16").size)
        assertEquals(listOf(1, 16), LabSheetImporter.parseWeeks("1、16"))
    }

    @Test
    fun readsDateAndTimeFromSingleCellFallback() {
        // 1) 时间列里带日期（整串写在时间列）
        val rowsTime = listOf(
            listOf("时间", "实验项目", "专业班级"),
            listOf("2026/9/22 10:00-11:30", "气垫导轨测重力加速度", "电信25-1BF")
        )
        val r1 = LabSheetImporter.parse(listOf(XlsxSheet("时间列", rowsTime)))
        assertEquals(1, r1.entries.size)
        assertEquals(LocalDate.of(2026, 9, 22), r1.entries[0].date)
        assertEquals(LocalTime.of(10, 0), r1.entries[0].startTime)
        assertEquals(LocalTime.of(11, 30), r1.entries[0].endTime)
        val (c1, s1) = LabSheetImporter.convert(r1.entries, timetable())
        assertEquals(0, s1)
        assertEquals(3, c1.single().weeks.single())
        assertEquals(3, c1.single().startNode)

        // 2) 日期列里带时间范围（整串写在日期列）
        val rowsDate = listOf(
            listOf("日期", "实验项目", "专业班级"),
            listOf("2026/9/22 10:00-11:30", "气垫导轨测重力加速度", "电信25-1BF")
        )
        val r2 = LabSheetImporter.parse(listOf(XlsxSheet("日期列", rowsDate)))
        assertEquals(1, r2.entries.size)
        assertEquals(LocalDate.of(2026, 9, 22), r2.entries[0].date)
        assertEquals(LocalTime.of(11, 30), r2.entries[0].endTime)
        val (c2, s2) = LabSheetImporter.convert(r2.entries, timetable())
        assertEquals(0, s2)
        assertEquals(3, c2.single().weeks.single())
    }

    @Test
    fun ignoresNumberOnlyColumnsForCourseNameAndTeacher() {
        val rows = listOf(
            listOf("周次", "星期", "节次", "课程号", "实验项目", "专业班级", "教师号"),
            listOf("9", "一", "5-6", "4121G3075", "单容水箱对象特性测试", "自动24-1BF-1", "10000016")
        )
        val result = LabSheetImporter.parse(listOf(XlsxSheet("编号列", rows)))
        val e = result.entries.single()
        assertEquals("", e.courseName)              // 课程号不能被当成课程名
        assertEquals("单容水箱对象特性测试", e.displayName)
        assertEquals("", e.teacher)                 // 教师号不能被当成老师
    }

    @Test
    fun readsBuiltinChineseDateFormatAndRoundsTime() {
        val sheet = """
            <?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>
            <row r="1"><c r="A1" s="0"><v>46297</v></c><c r="B1" s="1"><v>0.3347222222222222</v></c></row>
            </sheetData></worksheet>
        """.trimIndent()
        val styles = """
            <?xml version="1.0" encoding="UTF-8"?>
            <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
            <cellXfs count="2"><xf numFmtId="27"/><xf numFmtId="20"/></cellXfs>
            </styleSheet>
        """.trimIndent()
        val sheets = XlsxReader.read(ByteArrayInputStream(miniXlsx(sheet, styles)))
        val row = sheets.single().rows.single()
        // 内置中文日期格式（27）要转成日期而不是裸露的序列号
        assertTrue(Regex("\\d{4}/\\d{1,2}/\\d{1,2}").matches(row[0]))
        // 时间要四舍五入，08:02 不能变成 08:01
        assertEquals("8:02", row[1])
    }

    private fun miniXlsx(sheetXml: String, stylesXml: String? = null): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { zip ->
            fun put(name: String, body: String) {
                zip.putNextEntry(java.util.zip.ZipEntry(name))
                zip.write(body.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            if (stylesXml != null) put("xl/styles.xml", stylesXml)
            put("xl/worksheets/sheet1.xml", sheetXml)
        }
        return out.toByteArray()
    }

    // ---------- 合并 ----------

    @Test
    fun mergeReplacesPreviousXlsxBatchKeepingOthers() {
        val entries = parseFixture().entries.filter { it.classText.contains("自动24-1BF-1") }
        val base = timetable(listOf(normalCourse(), vpnExpCourse(), oldXlsxCourse()))
        val (merged, skipped) = LabSheetImporter.merge(base, entries)
        assertEquals(0, skipped)
        // 旧 xlsx 被替换
        assertTrue(merged.courses.none { it.courseName == "旧的 xlsx 实验" })
        // 普通课、VPN 实验课保留
        assertTrue(merged.courses.any { it.courseName == "概率论与数理统计A" })
        assertTrue(merged.courses.any { it.courseNumber == ExpImporter.EXP_COURSE_NUMBER })
        // 新学期/开学日期不被改动
        assertEquals("2026-09-07", merged.startDate)
        // 新导入的实验课在
        assertTrue(merged.courses.any {
            it.courseNumber == LabSheetImporter.XLSX_COURSE_NUMBER &&
                it.courseName == "单容水箱对象特性测试"
        })
        assertNotNull(merged.courses.firstOrNull { it.note.contains("类别") })
    }
}
