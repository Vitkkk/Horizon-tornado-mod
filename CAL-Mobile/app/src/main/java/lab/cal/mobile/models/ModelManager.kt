package lab.cal.mobile.models

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import lab.cal.mobile.diagnostics.MemoryEstimate
import lab.cal.mobile.diagnostics.MemoryEstimator
import lab.cal.mobile.inference.CALModelBackend
import lab.cal.mobile.inference.LoadConfig
import lab.cal.mobile.storage.ModelEntity

enum class MemoryRisk { OK, WARNING, HIGH }

data class LoadAssessment(
    val estimate: MemoryEstimate,
    val availableBytes: Long,
    val risk: MemoryRisk,
    val suggestedContext: Int?,
)

class MemoryRiskException(val assessment: LoadAssessment) :
    Exception("risco de falta de memória: estimativa ${assessment.estimate.totalBytes / 1_048_576} MB, livres ${assessment.availableBytes / 1_048_576} MB")

data class LoadedModel(val modelId: String, val entityId: String, val contextSize: Int, val threads: Int, val loadMillis: Long)

/** Mantém no máximo um GGUF carregado e decide quando recarregar. */
class ModelManager(
    val backend: CALModelBackend,
    private val availableRam: () -> Long,
) {
    private val mutex = Mutex()
    private val _loaded = MutableStateFlow<LoadedModel?>(null)
    val loaded: StateFlow<LoadedModel?> = _loaded.asStateFlow()

    fun assess(entity: ModelEntity, nCtx: Int): LoadAssessment {
        val est = MemoryEstimator.estimate(entity.sizeBytes, entity.kvBytesPerToken, nCtx)
        val avail = availableRam()
        val alreadyLoaded = _loaded.value?.entityId == entity.id
        val effectiveAvail = if (alreadyLoaded) avail + est.totalBytes else avail
        val risk = when {
            est.totalBytes > effectiveAvail * 0.9 -> MemoryRisk.HIGH
            est.totalBytes > effectiveAvail * 0.6 -> MemoryRisk.WARNING
            else -> MemoryRisk.OK
        }
        val suggested = if (risk == MemoryRisk.OK) null else
            MemoryEstimator.maxContextFor((effectiveAvail * 0.6).toLong(), entity.sizeBytes, entity.kvBytesPerToken)
                ?.let { (it / 256) * 256 }?.coerceIn(0, nCtx)
        return LoadAssessment(est, avail, risk, suggested)
    }

    /** Carrega se necessário. Com [force]=false recusa quando o risco de memória é alto. */
    suspend fun ensureLoaded(modelId: String, entity: ModelEntity, nCtx: Int, threads: Int, force: Boolean = false): LoadedModel =
        mutex.withLock {
            val cur = _loaded.value
            if (cur != null && cur.entityId == entity.id && cur.contextSize == nCtx && cur.threads == threads) return cur
            if (!force) {
                val a = assess(entity, nCtx)
                if (a.risk == MemoryRisk.HIGH) throw MemoryRiskException(a)
            }
            _loaded.value = null
            val t0 = System.currentTimeMillis()
            backend.load(LoadConfig(entity.filePath, nCtx, threads))
            LoadedModel(modelId, entity.id, nCtx, threads, System.currentTimeMillis() - t0).also { _loaded.value = it }
        }

    suspend fun unload() = mutex.withLock {
        backend.unload()
        _loaded.value = null
    }
}
