package cn.hnist.timetable

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import cn.hnist.timetable.data.TimetableRepo
import cn.hnist.timetable.importer.LabEntry
import cn.hnist.timetable.importer.LabSheetImporter
import cn.hnist.timetable.importer.XlsxReader
import cn.hnist.timetable.reminder.Reminders
import cn.hnist.timetable.ui.CrashGuard
import cn.hnist.timetable.ui.EdgeToEdge
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import kotlin.concurrent.thread

/**
 * 从 Excel（.xlsx）导入实验课表。
 *
 * 流程：系统文件选择器选文件 → 后台解析（自动识别表头/多 sheet 合并）→
 * 按专业班级 / 关键词筛选并预览 → 只把命中的实验安排合并进现有课表。
 */
class XlsxImportActivity : AppCompatActivity() {

    private lateinit var repo: TimetableRepo
    private lateinit var btnPick: MaterialButton
    private lateinit var tvFileInfo: TextView
    private lateinit var btnClasses: MaterialButton
    private lateinit var tvClasses: TextView
    private lateinit var etInclude: TextInputEditText
    private lateinit var etExclude: TextInputEditText
    private lateinit var tvPreviewTitle: TextView
    private lateinit var previewBox: LinearLayout
    private lateinit var btnImport: MaterialButton
    private lateinit var tvStatus: TextView

    private var entries: List<LabEntry> = emptyList()
    private var classTokens: List<Pair<String, Int>> = emptyList()
    private var parseToken = 0
    private val selectedClasses = LinkedHashSet<String>()

    private val prefs by lazy { getSharedPreferences("xlsx_import", Context.MODE_PRIVATE) }

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) loadFile(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashGuard.install(this)
        setContentView(R.layout.activity_xlsx_import)
        EdgeToEdge.setup(this, findViewById(R.id.root))
        repo = TimetableRepo(this)

        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        btnPick = findViewById(R.id.btnPick)
        tvFileInfo = findViewById(R.id.tvFileInfo)
        btnClasses = findViewById(R.id.btnClasses)
        tvClasses = findViewById(R.id.tvClasses)
        etInclude = findViewById(R.id.etInclude)
        etExclude = findViewById(R.id.etExclude)
        tvPreviewTitle = findViewById(R.id.tvPreviewTitle)
        previewBox = findViewById(R.id.previewBox)
        btnImport = findViewById(R.id.btnImport)
        tvStatus = findViewById(R.id.tvStatus)

        // 恢复上次的筛选条件
        selectedClasses += prefs.getStringSet(KEY_CLASSES, emptySet()).orEmpty()
        etInclude.setText(prefs.getString(KEY_INCLUDE, "").orEmpty())
        etExclude.setText(prefs.getString(KEY_EXCLUDE, "").orEmpty())

        btnPick.setOnClickListener {
            picker.launch(
                arrayOf(
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    "application/octet-stream",
                    "*/*"
                )
            )
        }
        btnClasses.setOnClickListener { showClassDialog() }
        btnImport.setOnClickListener { doImport() }
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = refreshPreview()
        }
        etInclude.addTextChangedListener(watcher)
        etExclude.addTextChangedListener(watcher)

        refreshFiltersOnly()
    }

    // ---------- 解析文件 ----------

    private fun loadFile(uri: Uri) {
        val name = queryDisplayName(uri)
        val token = ++parseToken
        // 开始解析就先清空旧结果并锁住操作，避免解析期间误导入上一个文件的数据
        entries = emptyList()
        classTokens = emptyList()
        btnPick.isEnabled = false
        btnClasses.isEnabled = false
        btnImport.isEnabled = false
        previewBox.removeAllViews()
        tvPreviewTitle.text = "正在解析…"
        tvFileInfo.text = "正在解析：$name …"
        tvStatus.text = ""
        thread {
            try {
                val sheets = contentResolver.openInputStream(uri)?.use { XlsxReader.read(it) }
                    ?: throw IllegalStateException("无法读取文件")
                if (sheets.isEmpty()) throw IllegalStateException("不是有效的 .xlsx 文件，或文件里没有工作表")
                val result = LabSheetImporter.parse(sheets)
                runOnUiThread {
                    if (token != parseToken || isFinishing || isDestroyed) return@runOnUiThread
                    btnPick.isEnabled = true
                    if (result.entries.isEmpty()) {
                        tvFileInfo.text = "解析完成，但没有找到可用的实验安排。\n" +
                            "可能表头列名不一致" +
                            if (result.missingFields.isNotEmpty()) "（缺少：${result.missingFields.joinToString("、")}）" else ""
                        entries = emptyList()
                        classTokens = emptyList()
                        refreshPreview()
                        return@runOnUiThread
                    }
                    entries = result.entries
                    classTokens = result.classTokens
                    btnClasses.isEnabled = classTokens.isNotEmpty()
                    // 上次选的班级如果这个文件里没有，就丢掉
                    selectedClasses.retainAll(classTokens.map { it.first }.toSet())
                    tvFileInfo.text = buildString {
                        append("已解析：").append(result.sheetNames.joinToString("、"))
                        append("（表头第 ").append(result.headerRow + 1).append(" 行）")
                        append("\n共 ").append(result.totalRows).append(" 行表格数据，识别出 ")
                        append(result.entries.size).append(" 条实验安排")
                        if (result.missingFields.isNotEmpty()) {
                            append("\n注意：缺少列 → ").append(result.missingFields.joinToString("、"))
                        }
                    }
                    refreshPreview()
                }
            } catch (t: Throwable) {
                // 包括 OutOfMemoryError 等：提示而不是直接崩进程
                runOnUiThread {
                    if (token != parseToken || isFinishing || isDestroyed) return@runOnUiThread
                    entries = emptyList()
                    classTokens = emptyList()
                    btnPick.isEnabled = true
                    btnClasses.isEnabled = false
                    tvFileInfo.text = "解析失败：${t.message ?: "不是有效的 .xlsx 文件（或文件过大）"}"
                    refreshPreview()
                }
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String {
        var name = uri.lastPathSegment ?: "所选文件"
        runCatching {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) name = c.getString(0) ?: name }
        }
        return name
    }

    // ---------- 筛选 ----------

    private fun currentFilter(): LabSheetImporter.Filter {
        fun words(text: CharSequence?): List<String> =
            text?.toString().orEmpty().split(Regex("[，,、;；\\s]+"))
                .map { it.trim() }.filter { it.isNotBlank() }
        return LabSheetImporter.Filter(
            classes = selectedClasses.toSet(),
            include = words(etInclude.text),
            exclude = words(etExclude.text)
        )
    }

    private fun refreshFiltersOnly() {
        val count = selectedClasses.size
        tvClasses.text = if (count == 0) {
            "未选择（默认导入全部班级）"
        } else {
            "已选 $count 个班级：" + selectedClasses.take(3).joinToString("、") +
                if (count > 3) " 等" else ""
        }
    }

    private fun refreshPreview() {
        refreshFiltersOnly()
        if (entries.isEmpty()) {
            tvPreviewTitle.text = "筛选结果：尚未选择文件"
            previewBox.removeAllViews()
            btnImport.isEnabled = false
            btnClasses.isEnabled = classTokens.isNotEmpty()
            return
        }
        val filtered = LabSheetImporter.filter(entries, currentFilter())
        tvPreviewTitle.text = "筛选结果：${filtered.size} 条（原始 ${entries.size} 条）"
        btnImport.isEnabled = filtered.isNotEmpty()
        previewBox.removeAllViews()
        val show = filtered.take(120)
        for (e in show) {
            val tv = TextView(this)
            tv.text = describe(e)
            tv.setTextColor(getColor(R.color.text_secondary))
            tv.textSize = 12f
            tv.setPadding(0, dp(3f).toInt(), 0, dp(3f).toInt())
            previewBox.addView(tv)
        }
        if (filtered.size > show.size) {
            val more = TextView(this)
            more.text = "…… 还有 ${filtered.size - show.size} 条未显示（导入时会全部导入）"
            more.setTextColor(getColor(R.color.text_secondary))
            more.textSize = 12f
            previewBox.addView(more)
        }
    }

    private fun describe(e: LabEntry): String {
        val weekPart = when {
            e.weeks.isNotEmpty() -> "第" + e.weeks.joinToString("、") + "周"
            e.date != null -> e.date.toString()
            else -> "周次?"
        }
        val dayPart = when {
            e.date != null -> LabSheetImporter.weekdayName(e.date.dayOfWeek.value)
            e.weekday != null -> LabSheetImporter.weekdayName(e.weekday)
            else -> "星期?"
        }
        val nodePart = when {
            e.startNode != null && e.nodeCount != null ->
                "第${e.startNode}-${e.startNode + e.nodeCount - 1}节"
            e.startTime != null && e.endTime != null -> "${e.startTime}-${e.endTime}"
            else -> "节次?"
        }
        return buildString {
            append("• ").append(weekPart).append(" ").append(dayPart).append(" ").append(nodePart)
            append("  ").append(e.displayName)
            if (e.room.isNotBlank()) append("  ").append(e.room)
            if (e.teacher.isNotBlank()) append("  ").append(e.teacher)
        }
    }

    private fun showClassDialog() {
        if (classTokens.isEmpty()) {
            Toast.makeText(this, "请先选择一个 xlsx 文件", Toast.LENGTH_SHORT).show()
            return
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f).toInt(), dp(8f).toInt(), dp(16f).toInt(), 0)
        }
        val search = EditText(this).apply {
            hint = "搜索班级"
            setSingleLine()
            setTextColor(getColor(R.color.text_primary))
        }
        root.addView(search)
        val scroll = ScrollView(this)
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listBox)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(380f).toInt()
            )
        )

        fun rebuild(keyword: String) {
            listBox.removeAllViews()
            classTokens.forEach { (name, count) ->
                if (keyword.isNotBlank() && !name.contains(keyword, ignoreCase = true)) return@forEach
                val cb = CheckBox(this)
                cb.text = "$name（$count）"
                cb.isChecked = name in selectedClasses
                cb.setOnCheckedChangeListener { _, checked ->
                    if (checked) selectedClasses += name else selectedClasses -= name
                }
                listBox.addView(cb)
            }
        }
        rebuild("")
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = rebuild(s?.toString().orEmpty())
        })

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("选择专业班级")
            .setView(root)
            .setNeutralButton("全选", null)
            .setNegativeButton("清空", null)
            .setPositiveButton("确定", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                classTokens.forEach { selectedClasses += it.first }
                rebuild(search.text.toString())
            }
            dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                selectedClasses.clear()
                rebuild("")
            }
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                dialog.dismiss()
                refreshPreview()
            }
        }
        dialog.show()
    }

    // ---------- 导入 ----------

    private fun doImport() {
        val timetable = repo.load()
        if (timetable == null) {
            Toast.makeText(this, "请先在主页导入课表，再导入实验课表", Toast.LENGTH_LONG).show()
            return
        }
        val filtered = LabSheetImporter.filter(entries, currentFilter())
        if (filtered.isEmpty()) {
            Toast.makeText(this, "筛选后没有可导入的实验安排", Toast.LENGTH_SHORT).show()
            return
        }
        val (merged, skipped) = LabSheetImporter.merge(timetable, filtered)
        repo.save(merged)
        saveFilters()
        Reminders.reschedule(this)
        val ok = filtered.size - skipped
        val msg = buildString {
            append("已导入 ").append(ok).append(" 条实验课")
            if (skipped > 0) append("，跳过 ").append(skipped).append(" 条（缺时间/周次或节次无法映射）")
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun saveFilters() {
        prefs.edit()
            .putStringSet(KEY_CLASSES, selectedClasses.toSet())
            .putString(KEY_INCLUDE, etInclude.text?.toString().orEmpty())
            .putString(KEY_EXCLUDE, etExclude.text?.toString().orEmpty())
            .apply()
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    companion object {
        private const val KEY_CLASSES = "classes"
        private const val KEY_INCLUDE = "include"
        private const val KEY_EXCLUDE = "exclude"
    }
}
