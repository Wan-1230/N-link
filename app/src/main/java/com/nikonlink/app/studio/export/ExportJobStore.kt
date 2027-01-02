package com.nikonlink.app.studio

import android.content.Context
import com.nikonlink.app.camera.gallery.CameraFile
import com.nikonlink.app.camera.gallery.CameraFileFormat
import com.nikonlink.app.camera.gallery.PreviewShareExporter
import com.nikonlink.app.camera.gallery.export.BrandLogos
import com.nikonlink.app.camera.gallery.export.CropMath
import com.nikonlink.app.camera.gallery.export.CuratedFilters
import com.nikonlink.app.camera.gallery.export.ExportQueue
import com.nikonlink.app.camera.gallery.export.ExportStyle
import com.nikonlink.app.camera.gallery.export.ExportTemplates
import com.nikonlink.app.camera.gallery.export.LutLibrary
import com.nikonlink.app.camera.gallery.export.LutStore
import com.nikonlink.app.camera.gallery.export.Np3Curve
import com.nikonlink.app.camera.gallery.export.WatermarkSpec
import com.nikonlink.app.camera.share.ShareDraft
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 出片任务日志。它只保存可重建的输入和任务状态，成片仍由 PublishFiles 负责生成。
 * 文件采用临时 JSON 后替换，应用被强制结束时不会得到半份任务描述。
 */
@Singleton
internal class ExportJobStore @Inject constructor(
    @ApplicationContext context: Context
) {
    private val file = File(context.filesDir, "export_jobs.json")
    private val lutStore = LutStore(File(context.filesDir, "luts"))

    data class TaskRecord(
        val index: Int,
        val name: String,
        val state: ExportQueue.State,
        val error: String?
    )

    data class Job(
        val id: String,
        val save: Boolean,
        val directory: String,
        val items: List<ShareDraft.ShareItem>,
        val edits: PublishEdits,
        val tasks: List<TaskRecord>,
        val itemEdits: List<PublishEdits> = emptyList(),
    ) {
        fun editsFor(index: Int): PublishEdits = itemEdits.getOrNull(index) ?: edits
    }

    fun newId(): String = UUID.randomUUID().toString()

    @Synchronized
    fun create(
        id: String,
        save: Boolean,
        directory: String,
        items: List<ShareDraft.ShareItem>,
        edits: PublishEdits,
        itemEdits: List<PublishEdits> = List(items.size) { edits },
    ) {
        val jobs = readAll().filterNot { it.id == id } + Job(
            id = id,
            save = save,
            directory = directory,
            items = items,
            edits = edits,
            tasks = items.mapIndexed { index, item ->
                TaskRecord(index, item.fileName, ExportQueue.State.QUEUED, null)
            },
            itemEdits = itemEdits,
        )
        writeAll(jobs)
    }

    @Synchronized
    fun update(id: String, tasks: List<ExportQueue.Task>) {
        val current = readAll().firstOrNull { it.id == id } ?: return
        val next = current.copy(
            tasks = tasks.map { task -> TaskRecord(task.index, task.name, task.state, task.error) }
        )
        writeAll(readAll().map { if (it.id == id) next else it })
    }

    @Synchronized
    fun updateTask(id: String, index: Int, state: ExportQueue.State, error: String? = null) {
        val current = readAll().firstOrNull { it.id == id } ?: return
        val next = current.copy(
            tasks = current.tasks.map { task ->
                if (task.index == index) task.copy(state = state, error = error) else task
            }
        )
        writeAll(readAll().map { if (it.id == id) next else it })
    }

    @Synchronized
    fun remove(id: String) {
        writeAll(readAll().filterNot { it.id == id })
    }

    @Synchronized
    fun pendingIds(): List<String> = readAll()
        .filter { job -> job.tasks.any { it.state == ExportQueue.State.QUEUED || it.state == ExportQueue.State.RUNNING } }
        .map { it.id }

    @Synchronized
    fun read(id: String): Job? = readAll().firstOrNull { it.id == id }

    @Synchronized
    private fun readAll(): List<Job> = runCatching {
        if (!file.isFile) return emptyList()
        val array = JSONArray(file.readText())
        buildList(array.length()) {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                decodeJob(item)?.let(::add)
            }
        }
    }.getOrDefault(emptyList())

    private fun decodeJob(item: JSONObject): Job? = runCatching {
        val items = item.optJSONArray("items")?.let(::decodeItems).orEmpty()
        val tasks = item.optJSONArray("tasks")?.let(::decodeTasks).orEmpty()
        val fallbackEdits = decodeEdits(item.optJSONObject("edits") ?: JSONObject())
        val decodedItemEdits = item.optJSONArray("itemEdits")?.let { arr ->
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i)
                    add(if (obj != null) decodeEdits(obj) else fallbackEdits)
                }
            }
        }.orEmpty()
        val itemEdits = if (decodedItemEdits.size == items.size) decodedItemEdits
            else List(items.size) { fallbackEdits }
        Job(
            id = item.optString("id").takeIf { it.isNotBlank() } ?: return null,
            save = item.optBoolean("save", true),
            directory = item.optString("directory"),
            items = items,
            edits = fallbackEdits,
            tasks = tasks.ifEmpty {
                items.mapIndexed { index, source ->
                    TaskRecord(index, source.fileName, ExportQueue.State.QUEUED, null)
                }
            },
            itemEdits = itemEdits,
        )
    }.getOrNull()

    private fun decodeTasks(array: JSONArray): List<TaskRecord> = buildList(array.length()) {
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val state = runCatching { ExportQueue.State.valueOf(item.optString("state")) }
                .getOrDefault(ExportQueue.State.QUEUED)
            add(TaskRecord(item.optInt("index", index), item.optString("name"), state,
                item.optString("error").takeIf { it.isNotBlank() }))
        }
    }

    private fun decodeItems(array: JSONArray): List<ShareDraft.ShareItem> = buildList(array.length()) {
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val format = formatOf(item.optString("format"))
            val camera = item.optJSONObject("camera")?.let { decodeCameraFile(it) }
            add(
                ShareDraft.ShareItem(
                    fileName = item.optString("fileName"),
                    size = item.optLong("size", 0L),
                    format = format,
                    cameraFile = camera,
                    localUri = item.optString("localUri").takeIf { it.isNotBlank() }
                )
            )
        }
    }

    private fun decodeCameraFile(item: JSONObject): CameraFile = CameraFile(
        handle = item.optInt("handle"),
        fileName = item.optString("fileName"),
        size = item.optLong("size"),
        formatCode = item.optInt("formatCode"),
        storageId = item.optInt("storageId", -1),
        format = formatOf(item.optString("format")),
        captureTimeMillis = item.optLong("captureTimeMillis", 0L).takeIf { it > 0 },
        protectionStatus = item.optInt("protectionStatus", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE },
        pairedJpegHandle = item.optInt("pairedJpegHandle", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE },
        rating = item.optInt("rating", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
    )

    private fun decodeEdits(item: JSONObject): PublishEdits {
        val cropJson = item.optJSONObject("crop") ?: JSONObject()
        val optionsJson = item.optJSONObject("options") ?: JSONObject()
        val markJson = item.optJSONObject("mark") ?: JSONObject()
        val lutId = optionsJson.optString("lutId").takeIf { it.isNotBlank() }
        val lutEntry = lutId?.let { id -> runCatching { lutStore.list().firstOrNull { it.id == id } }.getOrNull() }
        val lut = lutEntry?.let { runCatching { lutStore.loadLut(it) }.getOrNull() }
        val curve = optionsJson.optJSONArray("np3Curve")?.let { values ->
            IntArray(values.length()) { values.optInt(it) }.takeIf { it.size == 256 }
        }
        val template = ExportTemplates.byId(optionsJson.optString("templateId"))
        val mark = WatermarkSpec(
            text = markJson.optString("text").takeIf { it.isNotBlank() },
            imagePath = markJson.optString("imagePath").takeIf { it.isNotBlank() },
            anchor = runCatching { WatermarkSpec.Anchor.valueOf(markJson.optString("anchor")) }
                .getOrDefault(WatermarkSpec.Anchor.BOTTOM_RIGHT),
            sizeRatio = markJson.optDouble("sizeRatio", 0.035).toFloat(),
            opacity = markJson.optDouble("opacity", 0.85).toFloat(),
            color = markJson.optInt("color", 0xFFFFFFFF.toInt()),
            shadow = markJson.optBoolean("shadow", true),
            rotationDeg = markJson.optDouble("rotationDeg", 0.0).toFloat()
        )
        val options = PreviewShareExporter.ExportOptions(
            style = runCatching { ExportStyle.valueOf(optionsJson.optString("style")) }
                .getOrDefault(ExportStyle.NONE),
            lut = lut,
            lutStrength = optionsJson.optDouble("lutStrength", 1.0).toFloat(),
            template = template,
            brandLogoId = BrandLogos.validId(optionsJson.optString("brandLogoId")),
            customLine = optionsJson.optString("customLine").takeIf { it.isNotBlank() },
            grain = optionsJson.optInt("grain", 0),
            grainCoarseness = optionsJson.optInt("grainCoarseness", 1),
            grainHighlightShare = optionsJson.optInt("grainHighlightShare", 35),
            np3Curve = curve,
            np3Strength = optionsJson.optDouble("np3Strength", 1.0).toFloat(),
            filter = CuratedFilters.byId(optionsJson.optString("filterId").takeIf { it.isNotBlank() }),
            filterStrength = optionsJson.optInt("filterStrength", 100)
        )
        return PublishEdits(
            quality = runCatching { PublishQuality.valueOf(item.optString("quality")) }
                .getOrDefault(PublishQuality.STANDARD),
            keepGps = item.optBoolean("keepGps", false),
            fastStart = item.optBoolean("fastStart", false),
            crop = PublishCrop(
                aspect = runCatching { CropMath.Aspect.valueOf(cropJson.optString("aspect")) }
                    .getOrDefault(CropMath.Aspect.FREE),
                portrait = cropJson.optBoolean("portrait", false),
                x = cropJson.optDouble("x", .5).toFloat(),
                y = cropJson.optDouble("y", .5).toFloat(),
                width = cropJson.optDouble("width", 1.0).toFloat(),
                height = cropJson.optDouble("height", 1.0).toFloat(),
                turns = cropJson.optInt("turns", 0),
                angle = cropJson.optInt("angle", 0)
            ),
            options = options,
            lutEntry = lutEntry,
            curveName = item.optString("curveName").takeIf { it.isNotBlank() },
            mark = mark
        )
    }

    @Synchronized
    private fun writeAll(jobs: List<Job>) {
        val array = JSONArray()
        jobs.forEach { job -> array.put(encodeJob(job)) }
        val temp = File(file.parentFile, "${file.name}.tmp")
        runCatching {
            file.parentFile?.mkdirs()
            temp.writeText(array.toString())
            if (!temp.renameTo(file)) {
                file.delete()
                check(temp.renameTo(file)) { "无法替换出片任务日志" }
            }
        }.onFailure { temp.delete() }
    }

    private fun encodeJob(job: Job): JSONObject = JSONObject().apply {
        put("id", job.id)
        put("save", job.save)
        put("directory", job.directory)
        put("items", JSONArray().apply { job.items.forEach { put(encodeItem(it)) } })
        put("edits", encodeEdits(job.edits))
        if (job.itemEdits.isNotEmpty()) {
            put("itemEdits", JSONArray().apply { job.itemEdits.forEach { put(encodeEdits(it)) } })
        }
        put("tasks", JSONArray().apply {
            job.tasks.forEach { task ->
                put(JSONObject().apply {
                    put("index", task.index)
                    put("name", task.name)
                    put("state", task.state.name)
                    put("error", task.error ?: "")
                })
            }
        })
    }

    private fun encodeItem(item: ShareDraft.ShareItem): JSONObject = JSONObject().apply {
        put("fileName", item.fileName)
        put("size", item.size)
        put("format", item.format.name)
        put("localUri", item.localUri ?: "")
        item.cameraFile?.let { put("camera", encodeCameraFile(it)) }
    }

    private fun encodeCameraFile(file: CameraFile): JSONObject = JSONObject().apply {
        put("handle", file.handle)
        put("fileName", file.fileName)
        put("size", file.size)
        put("formatCode", file.formatCode)
        put("storageId", file.storageId)
        put("format", file.format.name)
        put("captureTimeMillis", file.captureTimeMillis ?: 0L)
        put("protectionStatus", file.protectionStatus ?: Int.MIN_VALUE)
        put("pairedJpegHandle", file.pairedJpegHandle ?: Int.MIN_VALUE)
        put("rating", file.rating ?: Int.MIN_VALUE)
    }

    private fun encodeEdits(edits: PublishEdits): JSONObject = JSONObject().apply {
        put("quality", edits.quality.name)
        put("keepGps", edits.keepGps)
        put("fastStart", edits.fastStart)
        put("curveName", edits.curveName ?: "")
        put("crop", JSONObject().apply {
            put("aspect", edits.crop.aspect.name)
            put("portrait", edits.crop.portrait)
            put("x", edits.crop.x)
            put("y", edits.crop.y)
            put("width", edits.crop.width)
            put("height", edits.crop.height)
            put("turns", edits.crop.turns)
            put("angle", edits.crop.angle)
        })
        put("options", JSONObject().apply {
            put("style", edits.options.style.name)
            put("lutId", edits.lutEntry?.id ?: "")
            put("lutStrength", edits.options.lutStrength)
            put("templateId", edits.options.template?.id ?: "")
            put("brandLogoId", edits.options.brandLogoId)
            put("customLine", edits.options.customLine ?: "")
            put("grain", edits.options.grain)
            put("grainCoarseness", edits.options.grainCoarseness)
            put("grainHighlightShare", edits.options.grainHighlightShare)
            put("np3Strength", edits.options.np3Strength)
            put("np3Curve", edits.options.np3Curve?.let { curve -> JSONArray().apply { curve.forEach { put(it) } } })
            put("filterId", edits.options.filter?.id ?: "")
            put("filterStrength", edits.options.filterStrength)
        })
        put("mark", JSONObject().apply {
            put("text", edits.mark.text ?: "")
            put("imagePath", edits.mark.imagePath ?: "")
            put("anchor", edits.mark.anchor.name)
            put("sizeRatio", edits.mark.sizeRatio)
            put("opacity", edits.mark.opacity)
            put("color", edits.mark.color)
            put("shadow", edits.mark.shadow)
            put("rotationDeg", edits.mark.rotationDeg)
        })
    }

    private fun formatOf(name: String): CameraFileFormat =
        runCatching { CameraFileFormat.valueOf(name) }.getOrDefault(CameraFileFormat.OTHER)
}
