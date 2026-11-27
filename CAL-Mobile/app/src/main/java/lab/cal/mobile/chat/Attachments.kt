package lab.cal.mobile.chat

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import lab.cal.mobile.inference.ContentPart
import java.io.IOException

/** Lê arquivos de texto/código localmente para anexar ao contexto (nunca executa nada). */
object TextAttachments {
    const val MAX_BYTES = 48 * 1024

    val MIME_TYPES = arrayOf("text/*", "application/json", "application/xml", "application/javascript",
        "application/x-sh", "application/octet-stream")

    suspend fun read(resolver: ContentResolver, uri: Uri): ContentPart.TextFile = withContext(Dispatchers.IO) {
        var name = "arquivo.txt"
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { name = it }
        }
        val bytes = resolver.openInputStream(uri)?.use { ins ->
            val buf = ByteArray(MAX_BYTES + 1)
            var n = 0
            while (n < buf.size) {
                val k = ins.read(buf, n, buf.size - n)
                if (k < 0) break
                n += k
            }
            buf.copyOf(n)
        } ?: throw IOException("não foi possível abrir $name")
        decode(name, bytes)
    }

    fun decode(name: String, bytes: ByteArray): ContentPart.TextFile {
        val probe = bytes.copyOf(minOf(bytes.size, 4096))
        if (probe.any { it == 0.toByte() }) throw IOException("$name parece binário; anexe arquivos de texto ou código")
        val truncated = bytes.size > MAX_BYTES
        var text = String(bytes.copyOf(minOf(bytes.size, MAX_BYTES)), Charsets.UTF_8)
        if (truncated) text = text.trimEnd('�')
        return ContentPart.TextFile(name, text, truncated)
    }
}
