package com.dingdan.assistant

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.paddle.ocr.PaddleOCR
import com.paddle.ocr.util.OpenCVUtils
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Human-reviewed history screenshot dataset collector. Raw evidence is never overwritten. */
class RemarkTrainingActivity : ComponentActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val db by lazy { RemarkSampleDb(this) }
    private val client = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS).callTimeout(120, TimeUnit.SECONDS).build()

    private lateinit var status: TextView
    private lateinit var sampleList: LinearLayout
    private lateinit var preview: ImageView
    private lateinit var typeSpinner: Spinner
    private lateinit var groupInput: EditText
    private lateinit var rawOcr: EditText
    private lateinit var correctedText: EditText
    private lateinit var modelOutput: EditText
    private lateinit var goldJson: EditText
    private lateinit var selectedLabel: TextView
    private var selectedId: Long? = null
    @Volatile private var paddleOcr: PaddleOCR? = null
    private var busy = false

    private val importLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) importImages(uris)
    }
    private val exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/x-ndjson")) { uri ->
        if (uri != null) exportConfirmed(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        refreshList()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun label(value: String, size: Float = 13f, bold: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(0xFF17212B.toInt())
            if (bold) setTypeface(null, 1)
            setPadding(0, dp(5), 0, dp(5))
        }
    private fun action(value: String, color: Int, callback: () -> Unit) =
        Button(this).apply {
            text = value
            setTextColor(-1)
            setBackgroundTintList(android.content.res.ColorStateList.valueOf(color))
            setOnClickListener { if (!busy) callback() }
        }
    private fun edit(hintText: String, multiline: Boolean = false) = EditText(this).apply {
        hint = hintText
        textSize = 13f
        if (multiline) {
            minLines = 3
            maxLines = 10
            gravity = android.view.Gravity.TOP
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        setPadding(dp(10), dp(8), dp(10), dp(8))
        setBackgroundColor(-1)
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFF2F4F6.toInt())
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(12))
            setBackgroundColor(0xFF172A3A.toInt())
        }
        header.addView(TextView(this).apply {
            text = "历史订单备注训练工作台"
            textSize = 20f
            setTextColor(-1)
            setTypeface(null, 1)
        })
        header.addView(TextView(this).apply {
            text = "原始证据保留｜人工标准答案｜仅确认样本可导出"
            textSize = 12f
            setTextColor(0xFFD5DEE4.toInt())
        })
        root.addView(header)
        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(24))
        }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        body.addView(label("一、批量导入历史截图", 16f, true))
        body.addView(action("从相册批量选择截图", 0xFFE45B42.toInt()) {
            importLauncher.launch(arrayOf("image/*"))
        })
        body.addView(label("支持同时选择多张列表页、详情页截图。导入后逐张分类和确认。", 12f))
        status = label("等待导入")
        body.addView(status)

        body.addView(label("二、样本列表", 16f, true))
        sampleList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(sampleList)

        body.addView(label("三、当前样本", 16f, true))
        selectedLabel = label("尚未选择样本", 13f, true)
        body.addView(selectedLabel)
        preview = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(0xFF202830.toInt())
        }
        body.addView(preview, LinearLayout.LayoutParams(-1, dp(230)))

        typeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@RemarkTrainingActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("未分类", "订单列表页", "订单详情页"))
        }
        body.addView(label("截图类型"))
        body.addView(typeSpinner)
        groupInput = edit("同一订单的列表页和详情页填写相同关联编号")
        body.addView(label("订单关联编号"))
        body.addView(groupInput)

        rawOcr = edit("原始 OCR 结果（只读证据）", true).apply { isEnabled = false }
        body.addView(label("原始 OCR（不可覆盖）"))
        body.addView(rawOcr)
        correctedText = edit("人工核对后的完整备注文字", true)
        body.addView(label("人工修正文本"))
        body.addView(correctedText)
        modelOutput = edit("模型原始响应（不作为标准答案）", true)
        body.addView(label("模型输出（原始记录）"))
        body.addView(modelOutput)
        goldJson = edit("人工确认的标准 JSON", true)
        body.addView(label("人工标准答案 JSON"))
        body.addView(goldJson)

        body.addView(action("保存当前样本（待确认）", 0xFF246B8E.toInt()) { saveCurrent("PENDING") })
        body.addView(action("标记为人工确认样本", 0xFF23834B.toInt()) { saveCurrent("CONFIRMED") })
        body.addView(action("标记为无效样本", 0xFF8A5A5A.toInt()) { saveCurrent("REJECTED") })
        body.addView(action("使用模型分析当前备注", 0xFF7653A5.toInt()) { analyzeCurrent() })
        body.addView(action("导出已确认样本 JSONL", 0xFF426B55.toInt()) {
            exportLauncher.launch("dingdan_remark_training.jsonl")
        })
        body.addView(label("隐私提醒：导出或发送模型前，请检查并脱敏姓名、电话、详细地址等个人信息。模型输出不会自动成为标准答案。", 12f))
        setContentView(root)
    }

    private fun importImages(uris: List<Uri>) {
        if (busy) return
        setBusy(true)
        status.text = "正在导入 " + uris.size + " 张截图…"
        scope.launch {
            var success = 0
            var failed = 0
            for (uri in uris) {
                try {
                    val record = withContext(Dispatchers.IO) {
                        val bitmap = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                            ?: error("无法读取图片")
                        require(bitmap.width >= 100 && bitmap.height >= 100) { "图片尺寸过小" }
                        val dir = File(filesDir, "remark_training/images")
                        check(dir.mkdirs() || dir.isDirectory)
                        val file = File(dir, UUID.randomUUID().toString() + ".jpg")
                        file.outputStream().use { out ->
                            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 94, out))
                        }
                        val name = queryDisplayName(uri)
                        bitmap.recycle()
                        db.insert(file.absolutePath, name)
                    }
                    success++
                    status.text = "已导入 " + success + "/" + uris.size + " 张，正在 OCR…"
                    runOcr(record.id)
                } catch (e: Exception) {
                    failed++
                }
            }
            refreshList()
            setBusy(false)
            status.text = "导入完成：成功 " + success + " 张，失败 " + failed + " 张"
        }
    }

    private fun queryDisplayName(uri: Uri): String {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment.orEmpty()
    }

    private suspend fun runOcr(id: Long) {
        val sample = db.get(id) ?: return
        val bitmap = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(sample.imagePath) } ?: return
        val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        try {
            var ppText = ""
            var ppError = ""
            try {
                ppText = withContext(Dispatchers.IO) {
                    val engine = paddleOcr ?: run {
                        System.loadLibrary("opencv_java4")
                        check(OpenCVUtils.init(this@RemarkTrainingActivity)) { "OpenCV 初始化失败" }
                        PaddleOCR.create(this@RemarkTrainingActivity).also { paddleOcr = it }
                    }
                    engine.recognize(bitmap).results.joinToString("\n") { it.text }.trim()
                }
            } catch (e: Exception) {
                ppError = e.localizedMessage ?: e.javaClass.simpleName
            }
            val mlText = recognizer.process(InputImage.fromBitmap(bitmap, 0)).awaitResult().text
            val evidence = JSONObject()
                .put("pp_ocr_v6", ppText)
                .put("pp_error", ppError)
                .put("ml_kit_chinese", mlText)
                .put("agreement", ppText.isNotBlank() && ppText == mlText)
                .toString()
            val editable = if (mlText.isNotBlank()) mlText else ppText
            db.update(id, mapOf("ocr_raw" to evidence, "corrected_text" to editable))
        } finally {
            recognizer.close()
            bitmap.recycle()
        }
    }

    private fun refreshList() {
        sampleList.removeAllViews()
        val records = db.all()
        if (records.isEmpty()) {
            sampleList.addView(label("暂无样本"))
            return
        }
        records.forEach { sample ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setBackgroundColor(if (sample.id == selectedId) 0xFFDCEAF2.toInt() else -1)
            }
            val info = TextView(this).apply {
                text = "#" + sample.id + "  " + typeLabel(sample.type) + "  " + sample.status + "\n" + sample.displayName
                textSize = 12f
                setTextColor(0xFF17212B.toInt())
                setPadding(dp(6), dp(8), dp(6), dp(8))
            }
            row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(Button(this).apply {
                text = "打开"
                setOnClickListener { selectSample(sample.id) }
            })
            sampleList.addView(row)
        }
    }

    private fun typeLabel(type: String) = when (type) {
        "LIST" -> "列表页"
        "DETAIL" -> "详情页"
        else -> "未分类"
    }

    private fun selectSample(id: Long) {
        val sample = db.get(id) ?: return
        selectedId = id
        selectedLabel.text = "样本 #" + sample.id + "｜" + sample.status + "｜" + sample.displayName
        preview.setImageBitmap(BitmapFactory.decodeFile(sample.imagePath))
        typeSpinner.setSelection(when (sample.type) { "LIST" -> 1; "DETAIL" -> 2; else -> 0 })
        groupInput.setText(sample.groupId)
        rawOcr.setText(sample.ocrRaw)
        correctedText.setText(sample.correctedText)
        modelOutput.setText(sample.modelRaw)
        goldJson.setText(sample.goldJson)
        refreshList()
        status.text = "已载入样本 #" + id
    }

    private fun saveCurrent(newStatus: String) {
        val id = selectedId ?: run { status.text = "请先从样本列表选择一张截图"; return }
        val corrected = correctedText.text.toString().trim()
        val gold = goldJson.text.toString().trim()
        if (newStatus == "CONFIRMED") {
            if (typeSpinner.selectedItemPosition == 0) { status.text = "请先选择列表页或详情页"; return }
            if (corrected.isBlank()) { status.text = "人工修正文本不能为空"; return }
            try { JSONObject(gold) } catch (_: Exception) {
                status.text = "标准答案必须是合法 JSON 对象"; return
            }
        }
        val type = when (typeSpinner.selectedItemPosition) { 1 -> "LIST"; 2 -> "DETAIL"; else -> "UNKNOWN" }
        db.update(id, mapOf(
            "type" to type,
            "group_id" to groupInput.text.toString().trim(),
            "corrected_text" to corrected,
            "model_raw" to modelOutput.text.toString(),
            "gold_json" to gold,
            "status" to newStatus
        ))
        refreshList()
        status.text = "样本 #" + id + " 已保存：" + newStatus
        selectedLabel.text = "样本 #" + id + "｜" + newStatus
    }

    private fun analyzeCurrent() {
        val id = selectedId ?: run { status.text = "请先选择样本"; return }
        val prefs = getSharedPreferences("api_config", MODE_PRIVATE)
        val base = prefs.getString("base", "").orEmpty().trim().trimEnd('/')
        val key = prefs.getString("key", "").orEmpty().trim()
        val model = prefs.getString("model", "").orEmpty().trim()
        val text = correctedText.text.toString().trim()
        if (base.isBlank() || key.isBlank() || model.isBlank()) { status.text = "请先在主界面配置模型 API"; return }
        if (text.isBlank()) { status.text = "请先核对 OCR 文本"; return }

        android.app.AlertDialog.Builder(this)
            .setTitle("发送备注文本给云端模型？")
            .setMessage("本次只发送当前备注文本，不上传截图。请先检查并删除姓名、电话、详细地址等个人信息。模型结果仅作参考，不会自动成为标准答案。")
            .setNegativeButton("取消", null)
            .setPositiveButton("确认发送") { _, _ ->
                setBusy(true)
                status.text = "正在调用模型分析备注…"
                scope.launch {
                    try {
                        val answer = withContext(Dispatchers.IO) {
                            val prompt = """你是货运订单备注结构化解析器。严格区分车辆要求与货物属性，不确定字段必须为null，不能猜测。额外费用只有明确由司机承担且金额明确时才填写。保留风险、歧义和原文依据。只返回合法JSON，字段如下：
{"vehicle_type":null,"vehicle_length_m":null,"vehicle_volume_m3":null,"cargo_name":null,"cargo_weight_kg":null,"cargo_volume_m3":null,"cargo_length_m":null,"freight_yuan":null,"pickup_count":null,"delivery_count":null,"driver_extra_cost_yuan":null,"extra_cost_items":[],"toll_requirement":null,"arrival_time":null,"personnel_requirement":null,"loading_unloading":null,"risks":[],"unclear_items":[],"evidence":[],"summary":""}
重量kg、长度米、体积立方米、金额人民币元。原始备注：""" + text
                            val body = JSONObject().put("model", model).put("temperature", 0.1)
                                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
                            val request = Request.Builder().url(base + "/chat/completions")
                                .header("Authorization", "Bearer " + key)
                                .post(body.toString().toRequestBody("application/json".toMediaType())).build()
                            client.newCall(request).execute().use { response ->
                                val raw = response.body?.string().orEmpty()
                                if (!response.isSuccessful) error("HTTP " + response.code + ": " + raw.take(500))
                                JSONObject(raw).getJSONArray("choices").getJSONObject(0)
                                    .getJSONObject("message").optString("content", raw)
                            }
                        }
                        modelOutput.setText(answer)
                        db.update(id, mapOf("model_raw" to answer))
                        status.text = "模型分析完成。请人工核对并填写标准答案，再确认样本。"
                    } catch (e: Exception) {
                        status.text = "模型分析失败：" + e.localizedMessage
                    } finally { setBusy(false) }
                }
            }.show()
    }

    private fun exportConfirmed(uri: Uri) {
        scope.launch {
            try {
                val records = withContext(Dispatchers.IO) { db.confirmed() }
                require(records.isNotEmpty()) { "没有已确认样本可导出" }
                val lines = records.joinToString("\\n") { sample ->
                    JSONObject()
                        .put("sample_id", sample.id)
                        .put("task", "remark_to_structured_fields")
                        .put("screenshot_type", sample.type)
                        .put("order_group_id", sample.groupId)
                        .put("input_text", sample.correctedText)
                        .put("target_json", JSONObject(sample.goldJson))
                        .put("source_image_name", File(sample.imagePath).name)
                        .toString()
                } + "\\n"
                contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(lines) }
                    ?: error("无法创建导出文件")
                status.text = "导出完成：" + records.size + " 条人工确认样本。请脱敏后再上传训练仓库。"
            } catch (e: Exception) {
                status.text = "导出失败：" + e.localizedMessage
            }
        }
    }

    private fun setBusy(value: Boolean) { busy = value }

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { c ->
        addOnSuccessListener { if (c.isActive) c.resume(it) }
        addOnFailureListener { if (c.isActive) c.resumeWithException(it) }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        db.close()
        val engine = paddleOcr
        paddleOcr = null
        if (engine != null) CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try { engine.release() } catch (_: Exception) { }
        }
    }
}

private data class RemarkSample(
    val id: Long, val imagePath: String, val displayName: String, val type: String,
    val groupId: String, val ocrRaw: String, val correctedText: String,
    val modelRaw: String, val goldJson: String, val status: String
)

private class RemarkSampleDb(context: Context) :
    android.database.sqlite.SQLiteOpenHelper(context, "remark_training.db", null, 1) {
    override fun onCreate(db: android.database.sqlite.SQLiteDatabase) {
        db.execSQL("""CREATE TABLE samples (
            _id INTEGER PRIMARY KEY AUTOINCREMENT,
            image_path TEXT NOT NULL,
            display_name TEXT NOT NULL,
            type TEXT NOT NULL DEFAULT 'UNKNOWN',
            group_id TEXT NOT NULL DEFAULT '',
            ocr_raw TEXT NOT NULL DEFAULT '',
            corrected_text TEXT NOT NULL DEFAULT '',
            model_raw TEXT NOT NULL DEFAULT '',
            gold_json TEXT NOT NULL DEFAULT '',
            status TEXT NOT NULL DEFAULT 'PENDING',
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL
        )""")
        db.execSQL("CREATE INDEX idx_samples_status ON samples(status)")
        db.execSQL("CREATE INDEX idx_samples_group ON samples(group_id)")
    }
    override fun onUpgrade(db: android.database.sqlite.SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    fun insert(path: String, name: String): RemarkSample {
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("image_path", path); put("display_name", name)
            put("created_at", now); put("updated_at", now)
        }
        val id = writableDatabase.insertOrThrow("samples", null, values)
        return get(id)!!
    }
    fun update(id: Long, fields: Map<String, String>) {
        val values = ContentValues()
        fields.forEach { (key, value) -> values.put(key, value) }
        values.put("updated_at", System.currentTimeMillis())
        writableDatabase.update("samples", values, "_id=?", arrayOf(id.toString()))
    }
    fun get(id: Long): RemarkSample? =
        readableDatabase.query("samples", null, "_id=?", arrayOf(id.toString()), null, null, null).use {
            if (it.moveToFirst()) read(it) else null
        }
    fun all(): List<RemarkSample> =
        readableDatabase.query("samples", null, null, null, null, null, "_id DESC").use { c ->
            buildList { while (c.moveToNext()) add(read(c)) }
        }
    fun confirmed(): List<RemarkSample> =
        readableDatabase.query("samples", null, "status='CONFIRMED'", null, null, null, "_id ASC").use { c ->
            buildList { while (c.moveToNext()) add(read(c)) }
        }
    private fun read(c: android.database.Cursor) = RemarkSample(
        c.getLong(c.getColumnIndexOrThrow("_id")),
        c.getString(c.getColumnIndexOrThrow("image_path")),
        c.getString(c.getColumnIndexOrThrow("display_name")),
        c.getString(c.getColumnIndexOrThrow("type")),
        c.getString(c.getColumnIndexOrThrow("group_id")),
        c.getString(c.getColumnIndexOrThrow("ocr_raw")),
        c.getString(c.getColumnIndexOrThrow("corrected_text")),
        c.getString(c.getColumnIndexOrThrow("model_raw")),
        c.getString(c.getColumnIndexOrThrow("gold_json")),
        c.getString(c.getColumnIndexOrThrow("status"))
    )
}
