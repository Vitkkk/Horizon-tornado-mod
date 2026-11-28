package lab.cal.mobile.agent

import kotlinx.coroutines.CancellationException
import lab.cal.mobile.chat.Markdown
import lab.cal.mobile.chat.MdBlock
import lab.cal.mobile.inference.CALModelBackend
import lab.cal.mobile.inference.ChatTurn
import lab.cal.mobile.inference.GenerationEvent
import lab.cal.mobile.inference.GenerationRequest
import lab.cal.mobile.inference.GenerationStats
import lab.cal.mobile.inference.Role
import lab.cal.mobile.inference.SamplingParams
import lab.cal.mobile.inference.StopReason
import lab.cal.mobile.util.Json

/** Uma tentativa do agente: o código que o modelo escreveu e o que aconteceu ao executá-lo. */
data class AgentStep(
    val attempt: Int,
    val code: String?,
    val result: RunResult?,
    val note: String? = null,
    val generatedTokens: Int = 0,
)

enum class Verification { PASSED, FAILED, NO_TESTS, NO_CODE, NOT_EXECUTABLE, SANDBOX_UNAVAILABLE, CANCELLED, ERROR }

data class AgentOutcome(
    val finalText: String,
    val verification: Verification,
    val steps: List<AgentStep>,
    val language: String,
    val lastStats: GenerationStats?,
    val error: String? = null,
)

sealed interface AgentEvent {
    data class Phase(val text: String) : AgentEvent
    data class AttemptStarted(val attempt: Int, val max: Int) : AgentEvent
    data class Token(val text: String) : AgentEvent
    data class PromptProcessed(val promptTokens: Int) : AgentEvent
    data class StepDone(val step: AgentStep) : AgentEvent
    data class Generation(val stats: GenerationStats) : AgentEvent
}

/** Linguagem pedida na tarefa. Só JavaScript é executável no aparelho nesta versão. */
data class AgentLanguage(val name: String, val fence: String, val executable: Boolean) {
    companion object {
        val JS = AgentLanguage("JavaScript", "javascript", true)
        private val others = listOf(
            Regex("\\bpython\\b|\\bpy\\b") to AgentLanguage("Python", "python", false),
            Regex("\\bkotlin\\b") to AgentLanguage("Kotlin", "kotlin", false),
            Regex("\\btypescript\\b|\\bts\\b") to AgentLanguage("TypeScript", "typescript", false),
            Regex("\\bjava\\b") to AgentLanguage("Java", "java", false),
            Regex("c\\+\\+|\\bcpp\\b") to AgentLanguage("C++", "cpp", false),
            Regex("c#|\\bcsharp\\b|\\.net\\b") to AgentLanguage("C#", "csharp", false),
            Regex("\\brust\\b") to AgentLanguage("Rust", "rust", false),
            Regex("\\bgolang\\b|\\bem go\\b|\\bgo lang\\b") to AgentLanguage("Go", "go", false),
            Regex("\\bphp\\b") to AgentLanguage("PHP", "php", false),
            Regex("\\bruby\\b") to AgentLanguage("Ruby", "ruby", false),
            Regex("\\bswift\\b") to AgentLanguage("Swift", "swift", false),
            Regex("\\bdart\\b|\\bflutter\\b") to AgentLanguage("Dart", "dart", false),
            Regex("\\bsql\\b") to AgentLanguage("SQL", "sql", false),
            Regex("\\bbash\\b|\\bshell\\b") to AgentLanguage("Bash", "bash", false),
            Regex("\\blinguagem c\\b|\\bem c\\b") to AgentLanguage("C", "c", false),
        )

        fun detect(task: String): AgentLanguage {
            val t = task.lowercase()
            if (Regex("\\bjavascript\\b|\\bjs\\b|\\bnode(\\.?js)?\\b|\\becmascript\\b").containsMatchIn(t)) return JS
            return others.firstOrNull { it.first.containsMatchIn(t) }?.second ?: JS
        }
    }
}

/**
 * Modo agente: o modelo escreve código + testes, o app executa numa sandbox, devolve o resultado ao
 * modelo e repete até os testes passarem ou acabarem as tentativas. Cada geração é real (mesmo
 * backend do chat); nenhum resultado é simulado.
 */
class AgentLoop(private val backend: CALModelBackend, private val runner: CodeRunner?) {

    suspend fun run(
        task: String,
        sampling: SamplingParams,
        maxAttempts: Int,
        stepMaxTokens: Int,
        timeoutMs: Long = 5_000,
        shouldStop: () -> Boolean = { false },
        onEvent: suspend (AgentEvent) -> Unit,
    ): AgentOutcome {
        val lang = AgentLanguage.detect(task)
        val steps = mutableListOf<AgentStep>()
        val attempts = maxAttempts.coerceIn(1, 8)
        // código pede pouca criatividade: temperatura baixa deixa o modelo pequeno mais consistente
        val sp = sampling.copy(temperature = minOf(sampling.temperature, 0.3f))
        val system = ChatTurn(Role.SYSTEM, if (lang.executable) SYSTEM_JS else systemOther(lang))
        val firstUser = ChatTurn(Role.USER, task)
        var turns = listOf(system, firstUser)
        var lastText = ""
        var lastStats: GenerationStats? = null
        var lastRun: RunResult? = null
        var lastRunAttempt = 0

        for (attempt in 1..attempts) {
            if (shouldStop()) return outcome(lastText, Verification.CANCELLED, steps, lang, lastStats, attempts, lastRun, lastRunAttempt)
            onEvent(AgentEvent.AttemptStarted(attempt, attempts))
            onEvent(AgentEvent.Phase(if (!lang.executable) "escrevendo código em ${lang.name}"
                else if (attempt == 1) "agente: escrevendo código e testes" else "agente: corrigindo (tentativa $attempt de $attempts)"))
            val gen = generate(turns, sp, stepMaxTokens, onEvent)
            gen.stats?.let { lastStats = it }
            if (gen.cancelled || shouldStop()) {
                return outcome(gen.text.ifBlank { lastText }, Verification.CANCELLED, steps, lang, lastStats, attempts, lastRun, lastRunAttempt)
            }
            if (gen.error != null) {
                return outcome(lastText, Verification.ERROR, steps, lang, lastStats, attempts, lastRun, lastRunAttempt, gen.error)
            }
            lastText = gen.text
            if (!lang.executable) {
                steps += AgentStep(attempt, Markdown.codeBlocks(gen.text).firstOrNull()?.code, null,
                    "não executado: o aparelho só executa JavaScript nesta versão", gen.tokens)
                onEvent(AgentEvent.StepDone(steps.last()))
                return outcome(lastText, Verification.NOT_EXECUTABLE, steps, lang, lastStats, attempts, null, 0)
            }
            val block = pickJavaScriptBlock(gen.text)
            val code = block?.code
            val truncated = block != null && !block.closed && gen.stats?.stopReason == StopReason.MAX_TOKENS
            val feedback: String
            if (truncated) {
                steps += AgentStep(attempt, code, null, "resposta cortada no limite de tokens antes de terminar o código", gen.tokens)
                onEvent(AgentEvent.StepDone(steps.last()))
                feedback = "Sua resposta foi cortada no limite de tamanho antes de o bloco de código terminar. Escreva de novo, mais curto: " +
                    "a solução e só 2 a 4 testes com valores pequenos, num bloco ```javascript fechado."
            } else if (code == null) {
                steps += AgentStep(attempt, null, null, "a resposta não tinha bloco de código", gen.tokens)
                onEvent(AgentEvent.StepDone(steps.last()))
                feedback = "Sua resposta não tinha um bloco ```javascript com o código. Responda com o código completo e os testes " +
                    "dentro de um bloco ```javascript."
            } else if (runner == null) {
                steps += AgentStep(attempt, code, null, "sem executor de código neste app", gen.tokens)
                onEvent(AgentEvent.StepDone(steps.last()))
                return outcome(lastText, Verification.SANDBOX_UNAVAILABLE, steps, lang, lastStats, attempts, null, 0, "sem executor de código")
            } else {
                onEvent(AgentEvent.Phase("agente: executando os testes (tentativa $attempt de $attempts)"))
                val run = runner.runJavaScript(code, timeoutMs)
                lastRun = run
                lastRunAttempt = attempt
                steps += AgentStep(attempt, code, run, null, gen.tokens)
                onEvent(AgentEvent.StepDone(steps.last()))
                if (run.unavailable != null) {
                    return outcome(lastText, Verification.SANDBOX_UNAVAILABLE, steps, lang, lastStats, attempts, run, attempt, run.unavailable)
                }
                if (run.ok && run.hasChecks) return outcome(lastText, Verification.PASSED, steps, lang, lastStats, attempts, run, attempt)
                feedback = if (run.ok) {
                    "O código rodou sem erros, mas não tem nenhum teste. Acrescente testes com test(\"descrição\", () => " +
                        "assertEqual(obtido, esperado)) e responda com o código completo num bloco ```javascript."
                } else describe(run)
            }
            // mantém só a última tentativa no contexto: prompt menor e o prefixo (sistema + tarefa) reaproveitado no KV cache
            turns = listOf(system, firstUser, ChatTurn(Role.ASSISTANT, gen.text), ChatTurn(Role.USER, feedback))
        }
        val v = when {
            lastRun == null -> Verification.NO_CODE
            lastRun.ok && !lastRun.hasChecks -> Verification.NO_TESTS
            else -> Verification.FAILED
        }
        return outcome(lastText, v, steps, lang, lastStats, attempts, lastRun, lastRunAttempt)
    }

    private class Gen(val text: String, val tokens: Int, val stats: GenerationStats?, val cancelled: Boolean, val error: String?)

    private suspend fun generate(turns: List<ChatTurn>, sp: SamplingParams, maxTokens: Int, onEvent: suspend (AgentEvent) -> Unit): Gen {
        val text = StringBuilder()
        var stats: GenerationStats? = null
        var error: String? = null
        try {
            backend.generate(GenerationRequest(turns, sp, maxTokens)).collect { ev ->
                when (ev) {
                    is GenerationEvent.PromptProcessed -> onEvent(AgentEvent.PromptProcessed(ev.promptTokens))
                    is GenerationEvent.Token -> { text.append(ev.text); onEvent(AgentEvent.Token(ev.text)) }
                    is GenerationEvent.Finished -> { stats = ev.stats; onEvent(AgentEvent.Generation(ev.stats)) }
                    is GenerationEvent.Failed -> error = ev.message
                }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            error = t.message ?: t.toString()
        }
        val st = stats
        return Gen(text.toString(), st?.generatedTokens ?: 0, st, st?.stopReason == StopReason.CANCELLED, error)
    }

    private fun outcome(
        text: String, v: Verification, steps: List<AgentStep>, lang: AgentLanguage, stats: GenerationStats?,
        attempts: Int, run: RunResult?, runAttempt: Int, error: String? = null,
    ): AgentOutcome {
        val footer = when (v) {
            Verification.PASSED -> {
                val total = run!!.tests.size.takeIf { it > 0 }
                val what = if (total != null) "${run.passed} de $total testes passaram" else "${run.assertions} verificações passaram"
                "✅ **Testado automaticamente:** $what na tentativa $runAttempt de $attempts (JavaScript, sandbox isolada)."
            }
            Verification.FAILED -> "⚠️ **Não passou nos testes** depois de ${steps.size} tentativa(s). " + shortFailure(run)
            Verification.NO_TESTS -> "⚠️ **Executou sem erros, mas o código não tinha testes**, então não foi verificado."
            Verification.NO_CODE -> "⚠️ **Nenhum código JavaScript encontrado** na resposta depois de ${steps.size} tentativa(s)."
            Verification.NOT_EXECUTABLE -> "⚠️ **Não testado:** o aparelho só executa JavaScript nesta versão; este código em ${lang.name} não foi executado."
            Verification.SANDBOX_UNAVAILABLE -> "⚠️ **Não testado:** ${error ?: "sandbox indisponível"}."
            Verification.CANCELLED -> "⏹ Modo agente interrompido."
            Verification.ERROR -> "⚠️ Erro na geração: ${error ?: "desconhecido"}."
        }
        val body = text.trimEnd()
        val final = when (v) {
            // não verificado: o aviso vem primeiro e só o código é mostrado (a explicação do modelo pode afirmar que "os testes passaram")
            Verification.FAILED, Verification.NO_TESTS, Verification.NO_CODE -> {
                val last = steps.lastOrNull { it.result != null }?.code ?: steps.lastOrNull { it.code != null }?.code ?: pickJavaScript(body)
                if (last != null) "$footer\n\nÚltima versão do código:\n\n```javascript\n$last\n```" else footer
            }
            else -> if (body.isEmpty()) footer else "$body\n\n---\n$footer"
        }
        return AgentOutcome(final, v, steps, lang.name, stats, error)
    }

    companion object {
        val SYSTEM_JS = """
Você é o CAL em modo agente de programação. O seu código será EXECUTADO e TESTADO automaticamente antes de ser entregue ao usuário.
Ambiente: JavaScript puro (ECMAScript moderno). Não há Node.js, navegador, DOM, rede, arquivos, require, import, setTimeout nem async.
Responda com UM bloco ```javascript contendo:
1) a solução;
2) de 2 a 4 testes curtos, com valores pequenos que você consegue conferir de cabeça, usando
   test("descrição", () => { assertEqual(obtido, esperado); }). Confira se cada valor esperado está certo.
Funções disponíveis: test(nome, fn), assertEqual(obtido, esperado), assert(condição, mensagem), console.log(...).
Exemplo:
```javascript
function dobro(n) {
  return n * 2;
}
test("dobro de 3", () => assertEqual(dobro(3), 6));
test("dobro de 0", () => assertEqual(dobro(0), 0));
```
Depois do bloco, explique em uma ou duas frases o que o código faz.
""".trim()

        fun systemOther(lang: AgentLanguage) = """
Você é o CAL, assistente de programação. Escreva o código pedido em ${lang.name}, completo e correto, dentro de um bloco ```${lang.fence}.
Depois do bloco, explique em poucas frases como usar. Avise que o código não foi executado no aparelho.
""".trim()

        private val JS_FENCES = setOf("javascript", "js", "node", "nodejs", "mjs", "cjs", "ecmascript", "")

        private val CHECKS = Regex("\\b(test|it|assert\\w*|console\\.assert)\\s*[.(]")

        /**
         * O código JavaScript da resposta. Se a solução e os testes vierem em blocos separados (o
         * primeiro sem testes), junta os blocos na ordem; senão usa o primeiro.
         */
        fun pickJavaScriptBlock(text: String): MdBlock.Code? {
            val blocks = Markdown.codeBlocks(text).filter { it.language in JS_FENCES && it.code.isNotBlank() }
            val first = blocks.firstOrNull() ?: return null
            if (blocks.size == 1 || CHECKS.containsMatchIn(first.code)) return first
            return MdBlock.Code(first.language, blocks.joinToString("\n\n") { it.code }, blocks.all { it.closed })
        }

        fun pickJavaScript(text: String): String? = pickJavaScriptBlock(text)?.code

        /** Mensagem de retorno ao modelo com o que deu errado. */
        fun describe(r: RunResult): String = buildString {
            append("Executei o seu código e ele NÃO passou:\n")
            if (r.timedOut) append("- ").append(r.error ?: "tempo esgotado").append('\n')
            else if (r.error != null) append("- Erro: ").append(r.error.take(400)).append('\n')
            if (r.tests.isNotEmpty()) {
                append("- Testes: ${r.passed} passaram, ${r.failed} falharam.\n")
                r.tests.filter { !it.ok }.take(6).forEach { t ->
                    append("  - \"").append(t.name.take(80)).append("\": ").append((t.error ?: "falhou").take(200)).append('\n')
                }
            }
            if (r.logs.isNotEmpty()) {
                append("- Saída do console.log:\n")
                r.logs.take(8).forEach { append("  ").append(it.take(160)).append('\n') }
            }
            append("Primeiro confira se o valor esperado de cada teste que falhou está realmente certo: se o TESTE estiver errado, ")
            append("corrija o teste; se o CÓDIGO estiver errado, corrija o código. ")
            append("Responda com o código completo corrigido (solução e testes) num bloco ```javascript.")
        }

        private fun shortFailure(r: RunResult?): String = when {
            r == null -> ""
            r.timedOut -> "Último problema: tempo esgotado (provável laço infinito)."
            r.error != null -> "Último erro: ${r.error.take(160)}"
            r.failed > 0 -> "Último resultado: ${r.passed} de ${r.tests.size} testes passaram; falhou \"${r.tests.first { !it.ok }.name.take(60)}\": " +
                (r.tests.first { !it.ok }.error ?: "").take(120)
            else -> ""
        }

        /** Etapas em JSON para salvar junto da mensagem (exibidas no cartão "Etapas do agente"). */
        fun stepsJson(o: AgentOutcome): String = Json.encode(mapOf(
            "verification" to o.verification.name,
            "language" to o.language,
            "steps" to o.steps.map { s ->
                mapOf(
                    "attempt" to s.attempt,
                    "code" to s.code,
                    "note" to s.note,
                    "tokens" to s.generatedTokens,
                    "result" to s.result?.let { r ->
                        mapOf(
                            "ok" to r.ok, "passed" to r.passed, "failed" to r.failed, "assertions" to r.assertions,
                            "error" to r.error, "timedOut" to r.timedOut, "ms" to r.durationMs, "unavailable" to r.unavailable,
                            "tests" to r.tests.map { t -> mapOf("name" to t.name, "ok" to t.ok, "error" to t.error) },
                            "logs" to r.logs.take(20),
                        )
                    },
                )
            },
        ))
    }
}
