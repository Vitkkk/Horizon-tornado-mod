package lab.cal.mobile.models

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import lab.cal.mobile.inference.ModelCapabilities
import lab.cal.mobile.storage.ModelDao
import lab.cal.mobile.storage.ModelEntity
import java.io.File
import java.io.IOException
import java.util.UUID

enum class ModelKind { GGUF, WEBVIEW, PLANNED }

/** Entrada do seletor de modelos. */
data class ModelOption(
    val id: String,
    val title: String,
    val subtitle: String,
    val kind: ModelKind,
    val capabilities: ModelCapabilities,
    val available: Boolean,
    val entity: ModelEntity? = null,
)

object BuiltinModels {
    const val BORN = "cal-born-0.1"
    const val CAL05 = "cal-0.5"
    const val CAL10 = "cal-1.0"

    /** Catálogo fixo; GGUFs importados entram depois. CAL Cosmo fica fora desta versão. */
    fun options(cal05: ModelEntity?): List<ModelOption> = listOf(
        ModelOption(CAL05, "CAL 0.5", if (cal05 != null) "Qwen3-1.7B + QLoRA · ${cal05.quantization} · llama.cpp"
        else "Importe o GGUF quantizado em Modelos", ModelKind.GGUF, ModelCapabilities.TEXT_ONLY, cal05 != null, cal05),
        ModelOption(BORN, "CAL BORN 0.1", "Experimental · 33.728 parâmetros · roda em WebView isolada",
            ModelKind.WEBVIEW, ModelCapabilities.WEBVIEW_EXPERIMENT, true),
        ModelOption(CAL10, "CAL 1.0", "Em desenvolvimento · indisponível", ModelKind.PLANNED, ModelCapabilities.NONE, false),
    )
}

data class ImportProgress(val name: String, val copied: Long, val total: Long)

/** Importação de GGUF pelo Storage Access Framework, sem carregar o arquivo inteiro na RAM. */
class ModelLibrary(private val dao: ModelDao, private val modelsDir: File) {

    val imported: Flow<List<ModelEntity>> = dao.observe()

    suspend fun cal05(): ModelEntity? = dao.bySlot(BuiltinModels.CAL05)
    suspend fun get(id: String): ModelEntity? = dao.get(id)

    suspend fun importFrom(
        resolver: ContentResolver,
        uri: Uri,
        onProgress: (ImportProgress) -> Unit,
    ): ModelEntity = withContext(Dispatchers.IO) {
        var name = "modelo.gguf"
        var size = -1L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getString(0)?.let { name = it }
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
        modelsDir.mkdirs()
        if (size > 0 && modelsDir.usableSpace < size + 256L * 1024 * 1024) {
            throw IOException("espaço insuficiente: o arquivo tem ${size / 1_048_576} MB e restam ${modelsDir.usableSpace / 1_048_576} MB")
        }
        val id = UUID.randomUUID().toString()
        val part = File(modelsDir, "$id.part")
        val dest = File(modelsDir, "$id.gguf")
        try {
            val input = resolver.openInputStream(uri) ?: throw IOException("não foi possível abrir o arquivo")
            input.use { ins ->
                val head = ByteArray(4)
                if (ins.read(head) != 4 || String(head, Charsets.US_ASCII) != "GGUF") {
                    throw GgufException("não é um arquivo GGUF (assinatura ausente)")
                }
                part.outputStream().use { out ->
                    out.write(head)
                    val buf = ByteArray(1 shl 20)
                    var copied = 4L
                    var lastReport = 0L
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        copied += n
                        if (copied - lastReport > 8L * 1024 * 1024) {
                            onProgress(ImportProgress(name, copied, size))
                            lastReport = copied
                        }
                    }
                    onProgress(ImportProgress(name, copied, size))
                }
            }
            val info = GgufReader.read(part)
            if (!part.renameTo(dest)) throw IOException("falha ao salvar o modelo")
            val entity = ModelEntity(
                id = id,
                displayName = info.name?.takeIf { it.isNotBlank() } ?: name.removeSuffix(".gguf"),
                filePath = dest.absolutePath,
                originalName = name,
                sizeBytes = dest.length(),
                architecture = info.architecture,
                quantization = info.quantization,
                paramCount = info.paramCount,
                contextLength = info.contextLength,
                blockCount = info.blockCount,
                kvBytesPerToken = info.kvBytesPerToken(),
                hasChatTemplate = info.hasChatTemplate,
                slot = null,
                importedAt = System.currentTimeMillis(),
            )
            dao.upsert(entity)
            entity
        } catch (t: Throwable) {
            part.delete()
            dest.delete()
            throw t
        }
    }

    suspend fun assignToCal05(id: String) {
        dao.clearSlot(BuiltinModels.CAL05)
        dao.setSlot(id, BuiltinModels.CAL05)
    }

    suspend fun delete(entity: ModelEntity) = withContext(Dispatchers.IO) {
        File(entity.filePath).delete()
        dao.delete(entity.id)
    }

    /** Revalida o arquivo salvo (detecta corrupção posterior à importação). */
    suspend fun revalidate(entity: ModelEntity): GgufInfo = withContext(Dispatchers.IO) { GgufReader.read(File(entity.filePath)) }
}
