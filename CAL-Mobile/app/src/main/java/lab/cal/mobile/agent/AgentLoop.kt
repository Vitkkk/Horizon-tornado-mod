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
    data class Token(val text: String) : AgentEvent            // texto do modelo (vai para o registro)
    data class Append(val text: String) : AgentEvent           // texto do app no registro: execução, tentativas, resultado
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
 * Modo agente: o modelo escreve código + testes, o app executa numa sandbox, mostra o resultado,
 * devolve os erros ao modelo e ele corrige — tudo num REGISTRO contínuo (nada é apagado):
 * plano e código do modelo → painel de execução → "tentativa 2 — corrigindo" → … → conclusão do
 * modelo com os fatos reais → resumo do app (o que passou, o que falhou, código final).
 * Cada geração é real (mesmo backend do chat); nenhum resultado é simulado.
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
        val log = StringBuilder()
        val app: suspend (String) -> Unit = { text -> log.append(text); onEvent(AgentEvent.Append(text)) }
        val modelSink: suspend (String) -> Unit = { text -> log.append(text); onEvent(AgentEvent.Token(text)) }

        var turns = listOf(system, firstUser)
        var lastStats: GenerationStats? = null
        var lastRun: RunResult? = null
        var lastRunAttempt = 0
        var lastCode: String? = null

        suspend fun finish(v: Verification, error: String? = null): AgentOutcome {
            // conclusão escrita pelo modelo a partir dos FATOS (só quando algo foi executado)
            if (v == Verification.PASSED || v == Verification.FAILED || v == Verification.NO_TESTS) {
                onEvent(AgentEvent.Phase("agente: escrevendo a conclusão"))
                app("\n\n**Conclusão**\n\n")
                val facts = factsFor(v, steps, attempts, lastRun, lastRunAttempt)
                val gen = generate(listOf(ChatTurn(Role.SYSTEM, SYSTEM_CONCLUSION),
                    ChatTurn(Role.USER, "Tarefa: $task\n\nResultado real (executado pelo app):\n$facts\n\nEscreva a conclusão.")),
                    sp, 200, onEvent, modelSink)
                gen.stats?.let { lastStats = it }
            }
            app(summary(v, steps, lang, attempts, lastRun, lastRunAttempt, lastCode, error))
            return AgentOutcome(log.toString().trim(), v, steps, lang.name, lastStats, error)
        }

        for (attempt in 1..attempts) {
            if (shouldStop()) { app("\n\n> ⏹ Interrompido pelo usuário."); return finish(Verification.CANCELLED) }
            onEvent(AgentEvent.AttemptStarted(attempt, attempts))
            if (attempt > 1) app("\n\n**🔧 Tentativa $attempt de $attempts — corrigindo**\n\n")
            onEvent(AgentEvent.Phase(if (!lang.executable) "escrevendo código em ${lang.name}"
                else if (attempt == 1) "agente: planejando e escrevendo código e testes" else "agente: corrigindo (tentativa $attempt de $attempts)"))
            val gen = generate(turns, sp, stepMaxTokens, onEvent, modelSink)
            gen.stats?.let { lastStats = it }
            if (gen.cancelled || shouldStop()) { app("\n\n> ⏹ Interrompido pelo usuário."); return finish(Verification.CANCELLED) }
            if (gen.error != null) { app("\n\n> ❌ Erro na geração: ${gen.error}"); return finish(Verification.ERROR, gen.error) }
            if (!lang.executable) {
                lastCode = Markdown.codeBlocks(gen.text).firstOrNull()?.code
                steps += AgentStep(attempt, lastCode, null, "não executado: o aparelho só executa JavaScript nesta versão", gen.tokens)
                onEvent(AgentEvent.StepDone(steps.last()))
                return finish(Verification.NOT_EXECUTABLE)
            }
            val block = pickJavaScriptBlock(gen.text)
            val code = block?.code
            val truncated = block != null && !block.closed && gen.stats?.stopReason == StopReason.MAX_TOKENS
            val feedback: String
            if (truncated) {
                steps += AgentStep(attempt, code, null, "resposta cortada no limite de tokens antes de terminar o código", gen.tokens)
                onEvent(AgentEvent.StepDone(steps.last()))
                app(panel("⚠️ A resposta foi cortada no limite de tamanho antes de o código terminar — o código não foi executado.",
                    "Vou pedir uma versão mais curta."))
                feedback = "Sua resposta foi cortada no limite de tamanho antes de o bloco de código terminar. Escreva de novo, mais curto: " +
                    "uma frase dizendo o que vai encurtar, depois a solução e só 2 a 4 testes com valores pequenos, num bloco ```javascript fechado."
            } else if (code == null) {
                steps += AgentStep(attempt, null, null, "a resposta não tinha bloco de código", gen.tokens)
                onEvent(AgentEvent.StepDone(steps.last()))
                app(panel("⚠️ Não encontrei um bloco de código JavaScript na resposta.", "Vou pedir o código de novo."))
                feedback = "Sua resposta não tinha um bloco ```javascript com o código. Responda com o código completo e os testes " +
                    "dentro de um bloco ```javascript."
            } else if (runner == null) {
                lastCode = code
                steps += AgentStep(attempt, code, null, "sem executor de código neste app", gen.tokens)
                onEvent(AgentEvent.StepDone(steps.last()))
                return finish(Verification.SANDBOX_UNAVAILABLE, "sem executor de código")
            } else {
                onEvent(AgentEvent.Phase("agente: executando os testes (tentativa $attempt de $attempts)"))
                val run = runner.runJavaScript(code, timeoutMs)
                lastRun = run
                lastRunAttempt = attempt
                lastCode = code
                steps += AgentStep(attempt, code, run, null, gen.tokens)
                onEvent(AgentEvent.StepDone(steps.last()))
                app(runPanel(run, attempt, attempts))
                if (run.unavailable != null) return finish(Verification.SANDBOX_UNAVAILABLE, run.unavailable)
                if (run.ok && run.hasChecks) return finish(Verification.PASSED)
                feedback = if (run.ok) {
                    "O código rodou sem erros, mas não tem nenhum teste. Diga em uma frase quais testes vai acrescentar, depois responda " +
                        "com o código completo e testes test(\"descrição\", () => assertEqual(obtido, esperado)) num bloco ```javascript."
                } else describe(run)
            }
            // mantém só a última tentativa no contexto: prompt menor e o prefixo (sistema + tarefa) reaproveitado no KV cache
            turns = listOf(system, firstUser, ChatTurn(Role.ASSISTANT, gen.text), ChatTurn(Role.USER, feedback))
        }
        val run = lastRun
        return finish(when {
            run == null -> Verification.NO_CODE
            run.ok && !run.hasChecks -> Verification.NO_TESTS
            else -> Verification.FAILED
        })
    }

    private class Gen(val text: String, val tokens: Int, val stats: GenerationStats?, val cancelled: Boolean, val error: String?)

    private suspend fun generate(
        turns: List<ChatTurn>, sp: SamplingParams, maxTokens: Int,
        onEvent: suspend (AgentEvent) -> Unit, sink: suspend (String) -> Unit,
    ): Gen {
        val text = StringBuilder()
        var stats: GenerationStats? = null
        var error: String? = null
        try {
            backend.generate(GenerationRequest(turns, sp, maxTokens)).collect { ev ->
                when (ev) {
                    is GenerationEvent.PromptProcessed -> onEvent(AgentEvent.PromptProcessed(ev.promptTokens))
                    is GenerationEvent.Token -> { text.append(ev.text); sink(ev.text) }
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
Antes do bloco, diga em uma ou duas frases o seu plano. Não diga que os testes passaram: quem executa os testes e mostra o
resultado é o app.
""".trim()

        val SYSTEM_CONCLUSION = """
Você é o CAL. Escreva para o usuário a conclusão de uma tarefa de programação, em português, em 2 a 4 frases curtas:
o que o código faz e o resultado REAL dos testes (o que passou e o que falhou), usando só os fatos fornecidos.
Se os testes falharam, diga isso claramente. Não escreva código.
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
            append("Comece com uma frase dizendo qual foi o erro e o que vai mudar; depois o código completo corrigido (solução e testes) ")
            append("num bloco ```javascript.")
        }

        /** Painel do app no registro (citação em Markdown, desenhada como um quadro na tela). */
        fun panel(vararg lines: String): String = "\n\n" + lines.joinToString("\n") { "> $it" } + "\n\n"

        /** Painel com a execução: cada teste, erros, saída do console e o placar. */
        fun runPanel(r: RunResult, attempt: Int, attempts: Int): String {
            val lines = mutableListOf("**▶ Executando os testes** · tentativa $attempt de $attempts · JavaScript (sandbox isolada)")
            if (r.unavailable != null) return panel(*(lines + "⚠️ Não foi possível executar: ${r.unavailable}").toTypedArray())
            r.tests.take(12).forEach { t -> lines += if (t.ok) "✅ ${t.name.take(80)}" else "❌ ${t.name.take(80)} — ${(t.error ?: "falhou").take(160)}" }
            if (r.tests.size > 12) lines += "… mais ${r.tests.size - 12} teste(s)"
            r.logs.take(4).forEach { lines += "💬 console: ${it.take(140)}" }
            if (r.timedOut) lines += "⏱ ${r.error ?: "tempo esgotado"}"
            else if (r.error != null) lines += "❌ Erro: ${r.error.take(220)}"
            lines += when {
                r.timedOut -> "**Não terminou** · ${r.durationMs} ms"
                r.error != null && r.tests.isEmpty() -> "**Falhou antes dos testes** · ${r.durationMs} ms"
                r.tests.isNotEmpty() -> "**${r.passed} de ${r.tests.size} testes passaram**" + (if (r.error != null) " · e houve um erro" else "") + " · ${r.durationMs} ms"
                r.assertions > 0 -> "**${r.assertions} verificações passaram** · ${r.durationMs} ms"
                else -> "**Rodou sem erros, mas sem testes** · ${r.durationMs} ms"
            }
            return panel(*lines.toTypedArray())
        }

        private fun runLine(r: RunResult): String = when {
            r.unavailable != null -> "não executado"
            r.timedOut -> "tempo esgotado"
            r.error != null && r.tests.isEmpty() -> "erro: ${r.error.take(80)}"
            r.tests.isNotEmpty() -> "${r.passed} de ${r.tests.size} testes passaram" + if (r.error != null) " (e um erro)" else ""
            r.assertions > 0 -> "${r.assertions} verificações passaram"
            else -> "sem testes"
        }

        /** Fatos para a conclusão do modelo (nada além do que o app mediu). */
        fun factsFor(v: Verification, steps: List<AgentStep>, attempts: Int, run: RunResult?, runAttempt: Int): String = buildString {
            append(when (v) {
                Verification.PASSED -> "PASSOU nos testes na tentativa $runAttempt de $attempts."
                Verification.FAILED -> "NÃO PASSOU nos testes depois de ${steps.size} tentativa(s)."
                else -> "O código rodou, mas não tinha testes; não foi verificado."
            })
            run?.tests?.take(8)?.forEach { t ->
                append("\n- teste \"${t.name.take(60)}\": ").append(if (t.ok) "passou" else "falhou (${(t.error ?: "").take(100)})")
            }
            run?.error?.let { append("\n- erro: ${it.take(140)}") }
            steps.filter { it.attempt < runAttempt }.forEach { s ->
                append("\n- tentativa ${s.attempt}: ").append(s.result?.let(::runLine) ?: (s.note ?: "sem execução"))
            }
        }

        /** Resumo final do app: status verificado, testes da última execução, histórico e código. */
        fun summary(
            v: Verification, steps: List<AgentStep>, lang: AgentLanguage, attempts: Int, run: RunResult?, runAttempt: Int,
            code: String?, error: String?,
        ): String = buildString {
            append("\n\n---\n### Resultado\n\n")
            append(when (v) {
                Verification.PASSED -> {
                    val r = run!!
                    val what = if (r.tests.isNotEmpty()) "${r.passed} de ${r.tests.size} testes passaram" else "${r.assertions} verificações passaram"
                    "✅ **Testado automaticamente:** $what na tentativa $runAttempt de $attempts (JavaScript, sandbox isolada)."
                }
                Verification.FAILED -> "⚠️ **Não passou nos testes** depois de ${steps.size} tentativa(s)."
                Verification.NO_TESTS -> "⚠️ **Executou sem erros, mas o código não tinha testes**, então não foi verificado."
                Verification.NO_CODE -> "⚠️ **Nenhum código JavaScript encontrado** depois de ${steps.size} tentativa(s)."
                Verification.NOT_EXECUTABLE -> "⚠️ **Não testado:** o aparelho só executa JavaScript nesta versão; este código em ${lang.name} não foi executado."
                Verification.SANDBOX_UNAVAILABLE -> "⚠️ **Não testado:** ${error ?: "sandbox indisponível"}."
                Verification.CANCELLED -> "⏹ **Interrompido** antes de terminar."
                Verification.ERROR -> "⚠️ **Erro na geração:** ${error ?: "desconhecido"}."
            })
            if (run != null && (run.tests.isNotEmpty() || run.error != null)) {
                append("\n\n**Testes da versão ${if (v == Verification.PASSED) "final" else "mais recente"}** (tentativa $runAttempt)\n")
                run.tests.take(12).forEach { t ->
                    append("\n- ").append(if (t.ok) "✅ " else "❌ ").append(t.name.take(80))
                    if (!t.ok) append(" — ").append((t.error ?: "falhou").take(140))
                }
                if (run.timedOut) append("\n- ⏱ tempo esgotado (provável laço infinito)")
                else run.error?.let { append("\n- ❌ erro: ").append(it.take(160)) }
            }
            if (steps.size > 1) {
                append("\n\n**Tentativas:** ")
                append(steps.joinToString(" · ") { s -> "${s.attempt}) " + (s.result?.let(::runLine) ?: (s.note ?: "sem execução")) })
            }
            if (code != null) {
                val title = when (v) {
                    Verification.PASSED -> "Código final (testado)"
                    Verification.FAILED -> "Último código executado (com falhas)"
                    Verification.NO_TESTS -> "Código (sem testes)"
                    else -> "Código (não testado)"
                }
                append("\n\n**$title**\n\n```${lang.fence}\n").append(code.trimEnd()).append("\n```")
            }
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
