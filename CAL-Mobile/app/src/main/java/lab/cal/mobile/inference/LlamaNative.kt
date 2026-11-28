package lab.cal.mobile.inference

/**
 * Declarações JNI de app/src/main/cpp/cal_llama.cpp (llama.cpp fixado em third_party/llama.cpp).
 * Todas as chamadas devem vir de UMA única thread (ver LlamaBackend.dispatcher).
 */
object LlamaNative {
    const val STOP_NONE = 0
    const val STOP_EOG = 1
    const val STOP_CTX_FULL = 2
    const val STOP_ERROR = 3

    @Volatile
    private var ready = false

    /**
     * No Android carrega libcal_llama.so e registra os backends de CPU do ggml que estão em
     * [nativeLibDir]. Nos testes JVM do host, a propriedade "cal.host.jni" aponta para a .so do host.
     */
    @Synchronized
    fun ensureLoaded(nativeLibDir: String?) {
        if (ready) return
        // "cal.host.jni" só é honrada fora do Android (testes na JVM do host); no aparelho a
        // biblioteca vem sempre do próprio APK via loadLibrary.
        val onAndroid = System.getProperty("java.vm.name").orEmpty().contains("Dalvik", ignoreCase = true)
        val hostLib = if (onAndroid) null else System.getProperty("cal.host.jni")
        if (!hostLib.isNullOrBlank()) System.load(hostLib) else System.loadLibrary("cal_llama")
        backendInit(nativeLibDir ?: "")
        ready = true
    }

    @JvmStatic external fun backendInit(nativeLibDir: String)
    @JvmStatic external fun systemInfo(): String
    @JvmStatic external fun lastError(): String
    @JvmStatic external fun loadModel(path: String, useMmap: Boolean): Long
    @JvmStatic external fun freeModel(model: Long)
    @JvmStatic external fun modelInfoJson(model: Long): String
    @JvmStatic external fun tokenize(model: Long, text: String, addSpecial: Boolean, parseSpecial: Boolean): IntArray
    @JvmStatic external fun createSession(model: Long, nCtx: Int, nThreads: Int, nBatch: Int): Long
    @JvmStatic external fun freeSession(session: Long)
    @JvmStatic external fun setSampling(
        session: Long, temp: Float, topK: Int, topP: Float, minP: Float,
        repeatPenalty: Float, repeatLastN: Int, seed: Int,
    )
    @JvmStatic external fun formatChat(
        session: Long, roles: Array<String>, contents: Array<String>,
        addGenerationPrompt: Boolean, enableThinking: Boolean,
    ): String?
    @JvmStatic external fun prefill(session: Long, prompt: String): Int
    @JvmStatic external fun nextToken(session: Long): String?
    @JvmStatic external fun stopReason(session: Long): Int
    /** Últimos tokens gerados, com os especiais visíveis (⟨id texto⟩), para depurar o fim da resposta. */
    @JvmStatic external fun debugTail(session: Long): String
    @JvmStatic external fun tokensInContext(session: Long): Int
    @JvmStatic external fun reusedTokens(session: Long): Int
    @JvmStatic external fun contextSize(session: Long): Int
    @JvmStatic external fun clearCache(session: Long)
}
