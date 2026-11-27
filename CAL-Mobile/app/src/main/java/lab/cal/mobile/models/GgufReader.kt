package lab.cal.mobile.models

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

class GgufException(message: String) : Exception(message)

/** Metadados lidos do cabeçalho GGUF (sem carregar os pesos). */
data class GgufInfo(
    val version: Int,
    val tensorCount: Long,
    val kvCount: Long,
    val architecture: String,
    val name: String?,
    val fileType: Int?,
    val contextLength: Long?,
    val blockCount: Long?,
    val embeddingLength: Long?,
    val headCount: Long?,
    val headCountKv: Long?,
    val keyLength: Long?,
    val valueLength: Long?,
    val vocabSize: Long?,
    val tokenizerModel: String?,
    val hasChatTemplate: Boolean,
    val paramCount: Long,
    val dataOffset: Long,
    val expectedFileSize: Long?,
    val fileSize: Long,
    val tensorTypes: Map<String, Int>,
    val warnings: List<String>,
) {
    val quantization: String get() = fileType?.let { FILE_TYPE_NAMES[it] ?: "tipo $it" } ?: dominantType()
    private fun dominantType() = tensorTypes.maxByOrNull { it.value }?.key ?: "?"

    /** Bytes por token do KV cache em f16 (estimativa; depende da arquitetura). */
    fun kvBytesPerToken(): Long? {
        val layers = blockCount ?: return null
        val headsKv = headCountKv ?: headCount ?: return null
        val kDim = keyLength ?: (embeddingLength?.let { e -> headCount?.let { h -> if (h > 0) e / h else null } }) ?: return null
        val vDim = valueLength ?: kDim
        return layers * headsKv * (kDim + vDim) * 2L
    }

    companion object {
        val FILE_TYPE_NAMES = mapOf(
            0 to "F32", 1 to "F16", 2 to "Q4_0", 3 to "Q4_1", 7 to "Q8_0", 8 to "Q5_0", 9 to "Q5_1",
            10 to "Q2_K", 11 to "Q3_K_S", 12 to "Q3_K_M", 13 to "Q3_K_L", 14 to "Q4_K_S", 15 to "Q4_K_M",
            16 to "Q5_K_S", 17 to "Q5_K_M", 18 to "Q6_K", 19 to "IQ2_XXS", 20 to "IQ2_XS", 21 to "Q2_K_S",
            22 to "IQ3_XS", 23 to "IQ3_XXS", 24 to "IQ1_S", 25 to "IQ4_NL", 26 to "IQ3_S", 27 to "IQ3_M",
            28 to "IQ2_S", 29 to "IQ2_M", 30 to "IQ4_XS", 31 to "IQ1_M", 32 to "BF16", 36 to "TQ1_0",
            37 to "TQ2_0", 38 to "MXFP4_MOE",
        )
    }
}

/**
 * Leitor do formato GGUF (v2/v3) — https://github.com/ggml-org/ggml/blob/master/docs/gguf.md
 * Lê só cabeçalho, metadados e descrições de tensores, em streaming; nunca os pesos.
 */
object GgufReader {
    private const val MAGIC = 0x46554747 // "GGUF" little-endian
    private const val MAX_STRING = 64L * 1024 * 1024
    private const val MAX_ARRAY = 16L * 1024 * 1024

    /** (tamanho do bloco, bytes por bloco) de cada ggml_type (ggml/src/ggml.c, type_traits). */
    private val TYPE_SIZES: Map<Int, Pair<Int, Int>> = mapOf(
        0 to (1 to 4), 1 to (1 to 2), 2 to (32 to 18), 3 to (32 to 20), 6 to (32 to 22), 7 to (32 to 24),
        8 to (32 to 34), 9 to (32 to 36), 10 to (256 to 84), 11 to (256 to 110), 12 to (256 to 144),
        13 to (256 to 176), 14 to (256 to 210), 15 to (256 to 292), 16 to (256 to 66), 17 to (256 to 74),
        18 to (256 to 98), 19 to (256 to 50), 20 to (32 to 18), 21 to (256 to 110), 22 to (256 to 82),
        23 to (256 to 136), 24 to (1 to 1), 25 to (1 to 2), 26 to (1 to 4), 27 to (1 to 8), 28 to (1 to 8),
        29 to (256 to 56), 30 to (1 to 2), 34 to (256 to 54), 35 to (256 to 66), 39 to (32 to 17),
    )
    private val TYPE_NAMES = mapOf(
        0 to "F32", 1 to "F16", 2 to "Q4_0", 3 to "Q4_1", 6 to "Q5_0", 7 to "Q5_1", 8 to "Q8_0", 9 to "Q8_1",
        10 to "Q2_K", 11 to "Q3_K", 12 to "Q4_K", 13 to "Q5_K", 14 to "Q6_K", 15 to "Q8_K", 16 to "IQ2_XXS",
        17 to "IQ2_XS", 18 to "IQ3_XXS", 19 to "IQ1_S", 20 to "IQ4_NL", 21 to "IQ3_S", 22 to "IQ2_S",
        23 to "IQ4_XS", 24 to "I8", 25 to "I16", 26 to "I32", 27 to "I64", 28 to "F64", 29 to "IQ1_M",
        30 to "BF16", 34 to "TQ1_0", 35 to "TQ2_0", 39 to "MXFP4",
    )

    private class Le(input: InputStream) {
        private val s = BufferedInputStream(input, 1 shl 16)
        var pos = 0L
        fun u8(): Int { val b = s.read(); if (b < 0) throw EOFException(); pos++; return b }
        fun u32(): Long = (u8().toLong()) or (u8().toLong() shl 8) or (u8().toLong() shl 16) or (u8().toLong() shl 24)
        fun i32(): Int = u32().toInt()
        fun u64(): Long { val lo = u32(); val hi = u32(); return lo or (hi shl 32) }
        fun skip(n: Long) {
            var left = n
            while (left > 0) {
                val k = s.skip(left)
                if (k <= 0) { u8(); left-- } else { left -= k; pos += k }
            }
        }
        fun bytes(n: Int): ByteArray {
            val b = ByteArray(n)
            var off = 0
            while (off < n) { val k = s.read(b, off, n - off); if (k < 0) throw EOFException(); off += k }
            pos += n
            return b
        }
        fun close() = s.close()
    }

    fun read(file: File): GgufInfo {
        if (!file.isFile) throw GgufException("arquivo não encontrado")
        return FileInputStream(file).use { read(it, file.length()) }
    }

    fun read(input: InputStream, fileSize: Long): GgufInfo {
        val r = Le(input)
        try {
            if (r.i32() != MAGIC) throw GgufException("não é um arquivo GGUF (assinatura 'GGUF' ausente)")
            val version = r.i32()
            if (version !in 2..3) throw GgufException("versão GGUF $version não suportada (esperado 2 ou 3)")
            val nTensors = r.u64()
            val nKv = r.u64()
            if (nTensors !in 0..1_000_000 || nKv !in 0..1_000_000) throw GgufException("cabeçalho GGUF corrompido")
            val scalars = HashMap<String, Any>()
            val arrayLens = HashMap<String, Long>()
            for (i in 0 until nKv) {
                val key = readString(r, 65536)
                val type = r.i32()
                if (type == 9) {
                    val itemType = r.i32()
                    val n = r.u64()
                    if (n !in 0..MAX_ARRAY) throw GgufException("array '$key' com tamanho inválido")
                    arrayLens[key] = n
                    for (j in 0 until n) readValue(r, itemType, keep = false)
                } else {
                    scalars[key] = readValue(r, type, keep = true) ?: ""
                }
            }
            val alignment = (scalars["general.alignment"] as? Number)?.toLong() ?: 32L
            var params = 0L
            var maxEnd = 0L
            var unknownTypes = false
            val typeCounts = HashMap<String, Int>()
            for (t in 0 until nTensors) {
                readString(r, 65536)
                val nDims = r.i32()
                if (nDims !in 1..8) throw GgufException("tensor com $nDims dimensões (arquivo corrompido)")
                var elements = 1L
                val dims = LongArray(nDims) { r.u64() }
                for (d in dims) {
                    if (d < 0) throw GgufException("dimensão negativa (arquivo corrompido)")
                    elements *= d
                }
                val type = r.i32()
                val offset = r.u64()
                params += elements
                typeCounts.merge(TYPE_NAMES[type] ?: "tipo$type", 1, Int::plus)
                val ts = TYPE_SIZES[type]
                if (ts == null) unknownTypes = true
                else {
                    val bytes = elements / ts.first * ts.second
                    maxEnd = maxOf(maxEnd, offset + bytes)
                }
            }
            val dataOffset = ((r.pos + alignment - 1) / alignment) * alignment
            val expected = if (unknownTypes) null else dataOffset + maxEnd
            val warnings = mutableListOf<String>()
            if (expected != null && fileSize in 1 until expected) {
                throw GgufException("arquivo truncado: ${fileSize} bytes, os tensores exigem $expected bytes")
            }
            if (unknownTypes) warnings += "contém tipos de tensor desconhecidos por este leitor; tamanho não verificado"
            val arch = scalars["general.architecture"] as? String
                ?: throw GgufException("metadado general.architecture ausente")
            fun num(k: String) = (scalars["$arch.$k"] as? Number)?.toLong()
            val tmpl = scalars["tokenizer.chat_template"] as? String
            return GgufInfo(
                version = version, tensorCount = nTensors, kvCount = nKv, architecture = arch,
                name = scalars["general.name"] as? String,
                fileType = (scalars["general.file_type"] as? Number)?.toInt(),
                contextLength = num("context_length"), blockCount = num("block_count"),
                embeddingLength = num("embedding_length"), headCount = num("attention.head_count"),
                headCountKv = num("attention.head_count_kv"), keyLength = num("attention.key_length"),
                valueLength = num("attention.value_length"),
                vocabSize = arrayLens["tokenizer.ggml.tokens"],
                tokenizerModel = scalars["tokenizer.ggml.model"] as? String,
                hasChatTemplate = !tmpl.isNullOrBlank(),
                paramCount = params, dataOffset = dataOffset, expectedFileSize = expected, fileSize = fileSize,
                tensorTypes = typeCounts, warnings = warnings,
            )
        } catch (e: EOFException) {
            throw GgufException("arquivo terminou antes do fim do cabeçalho (truncado ou corrompido)")
        } finally {
            r.close()
        }
    }

    private fun readString(r: Le, max: Long): String {
        val n = r.u64()
        if (n !in 0..max) throw GgufException("texto com tamanho inválido ($n bytes) no cabeçalho")
        return String(r.bytes(n.toInt()), Charsets.UTF_8)
    }

    private fun readValue(r: Le, type: Int, keep: Boolean): Any? = when (type) {
        0 -> r.u8()
        1 -> r.u8().toByte().toInt()
        2 -> r.u8() or (r.u8() shl 8)
        3 -> (r.u8() or (r.u8() shl 8)).toShort().toInt()
        4 -> r.u32()
        5 -> r.i32()
        6 -> Float.fromBits(r.i32())
        7 -> r.u8() != 0
        8 -> {
            val n = r.u64()
            if (n !in 0..MAX_STRING) throw GgufException("texto de metadado com tamanho inválido")
            if (keep) String(r.bytes(n.toInt()), Charsets.UTF_8) else { r.skip(n); null }
        }
        10 -> r.u64()
        11 -> r.u64()
        12 -> Double.fromBits(r.u64())
        else -> throw GgufException("tipo de metadado desconhecido ($type)")
    }
}
