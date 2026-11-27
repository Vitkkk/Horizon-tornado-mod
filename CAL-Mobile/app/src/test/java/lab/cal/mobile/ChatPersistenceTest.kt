package lab.cal.mobile

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import lab.cal.mobile.chat.ChatController
import lab.cal.mobile.inference.BackendState
import lab.cal.mobile.inference.CALModelBackend
import lab.cal.mobile.inference.ChatTurn
import lab.cal.mobile.inference.GenerationEvent
import lab.cal.mobile.inference.GenerationRequest
import lab.cal.mobile.inference.GenerationStats
import lab.cal.mobile.inference.LoadConfig
import lab.cal.mobile.inference.ModelCapabilities
import lab.cal.mobile.inference.Role
import lab.cal.mobile.inference.StopReason
import lab.cal.mobile.inference.toPlainText
import lab.cal.mobile.settings.AppSettings
import lab.cal.mobile.settings.Budget
import lab.cal.mobile.storage.CalDatabase
import lab.cal.mobile.storage.MemoryEntity
import lab.cal.mobile.storage.MessageEntity
import lab.cal.mobile.storage.MessageRole
import lab.cal.mobile.storage.MessageStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Backend FALSO usado apenas para testar a orquestração (persistência, regerar, editar,
 * orçamentos, truncamento). A inferência real é testada em NativeInferenceHostTest.
 */
class ScriptedBackend(private val reply: List<String> = listOf("Olá", ",", " tudo", " bem")) : CALModelBackend {
    val requests = mutableListOf<GenerationRequest>()
    override val state: StateFlow<BackendState> = MutableStateFlow(BackendState.Unloaded)
    override fun capabilities() = ModelCapabilities.TEXT_ONLY
    override suspend fun load(config: LoadConfig) {}
    override suspend fun unload() {}
    override suspend fun countTokens(text: String) = text.length / 4 + 1
    override suspend fun countPromptTokens(turns: List<ChatTurn>) = turns.sumOf { it.toPlainText(capabilities()).length / 4 + 4 }
    override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
        requests += request
        val n = minOf(reply.size, request.maxNewTokens)
        emit(GenerationEvent.PromptProcessed(10, 0, 5))
        reply.take(n).forEach { emit(GenerationEvent.Token(it)) }
        emit(GenerationEvent.Finished(GenerationStats(10, 0, n, 7, 30, 100.0, 10 + n, 4096,
            if (n < reply.size) StopReason.MAX_TOKENS else StopReason.END_OF_TURN)))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatPersistenceTest {
    private lateinit var ctx: Context
    private lateinit var db: CalDatabase
    private val dbName = "test-cal.db"

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.deleteDatabase(dbName)
        db = Room.databaseBuilder(ctx, CalDatabase::class.java, dbName).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() { db.close(); ctx.deleteDatabase(dbName) }

    @Test
    fun sendCreatesConversationAndSurvivesReopen() = runBlocking {
        val chat = ChatController(db, ScriptedBackend(), sessionStart = 0)
        val cid = chat.send(null, "Qual é a capital da França?", null, "cal-0.5", AppSettings())
        val msgs = db.messages().list(cid)
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT), msgs.map { it.role })
        assertEquals("Olá, tudo bem", msgs[1].content)
        assertEquals("cal-0.5", msgs[1].modelId)
        assertEquals(MessageStatus.DONE, msgs[1].status)
        assertTrue(msgs[1].statsJson!!.contains("\"tps\""))
        assertEquals(4L, db.usage().outputSince(0))
        // fecha e reabre o banco: tudo continua lá (equivale a fechar e reabrir o app)
        db.close()
        db = Room.databaseBuilder(ctx, CalDatabase::class.java, dbName).allowMainThreadQueries().build()
        val again = db.messages().list(cid)
        assertEquals(2, again.size)
        val convs = db.conversations().observe("", null).first()
        assertEquals("Qual é a capital da França?", convs.single().title)
        assertEquals(2, convs.single().messageCount)
    }

    @Test
    fun separateConversationsSearchRenameDelete() = runBlocking {
        val chat = ChatController(db, ScriptedBackend(), 0)
        val a = chat.send(null, "fale de gatos", null, "cal-0.5", AppSettings())
        val b = chat.send(null, "fale de kotlin", null, "outro-modelo", AppSettings())
        assertTrue(a != b)
        assertEquals(1, db.conversations().observe("kotlin", null).first().size)
        assertEquals(listOf(b), db.conversations().observe("", "outro-modelo").first().map { it.id })
        db.conversations().rename(a, "Gatos", 1)
        assertEquals("Gatos", db.conversations().get(a)!!.title)
        db.conversations().delete(a)
        assertTrue(db.messages().list(a).isEmpty())        // cascata
        assertEquals(1, db.conversations().observe("", null).first().size)
    }

    @Test
    fun regenerateAndEditLastUser() = runBlocking {
        val backend = ScriptedBackend()
        val chat = ChatController(db, backend, 0)
        val cid = chat.send(null, "primeira", null, "cal-0.5", AppSettings())
        chat.regenerate(cid, "cal-0.5", AppSettings())
        assertEquals(2, db.messages().list(cid).size)
        chat.editLastUser(cid, "editada", "cal-0.5", AppSettings())
        val msgs = db.messages().list(cid)
        assertEquals("editada", msgs.first { it.role == MessageRole.USER }.content)
        assertEquals(2, msgs.size)
        assertEquals("editada", backend.requests.last().turns.last().toPlainText(ModelCapabilities.TEXT_ONLY))
        assertEquals(3, backend.requests.size)
    }

    @Test
    fun budgetBlocksAndCaps() = runBlocking {
        val chat = ChatController(db, ScriptedBackend(), 0)
        val s = AppSettings(sessionBudget = Budget(true, 6))
        val cid = chat.send(null, "um", null, "cal-0.5", s)            // gera 4
        chat.send(cid, "dois", null, "cal-0.5", s)                      // limitado a 2
        val third = chat.send(cid, "três", null, "cal-0.5", s)          // bloqueado
        val msgs = db.messages().list(third)
        assertTrue(msgs.any { it.role == MessageRole.NOTICE && it.content.contains("limitada a 2") })
        assertTrue(msgs.last().role == MessageRole.NOTICE && msgs.last().content.contains("atingido"))
        assertEquals(6L, db.usage().outputSince(0))
    }

    @Test
    fun truncationIsAnnouncedNotSilent() = runBlocking {
        val backend = ScriptedBackend()
        val chat = ChatController(db, backend, 0)
        val s = AppSettings(contextSize = 512, maxNewTokens = 128)
        var cid: Long? = null
        repeat(6) { i -> cid = chat.send(cid, "mensagem $i " + "texto ".repeat(60), null, "cal-0.5", s) }
        val notices = db.messages().list(cid!!).filter { it.role == MessageRole.NOTICE }
        assertTrue(notices.any { it.content.contains("não foram enviadas ao modelo") })
        val lastReq = backend.requests.last()
        assertTrue(lastReq.turns.size < 1 + 6 * 2)
        assertEquals(Role.USER, lastReq.turns.last().role)
    }

    @Test
    fun memoriesGoToSystemPrompt() = runBlocking {
        val backend = ScriptedBackend()
        db.memories().insert(MemoryEntity(text = "O usuário programa em Kotlin.", createdAt = 0, updatedAt = 0))
        db.memories().insert(MemoryEntity(text = "Memória desativada", enabled = false, createdAt = 0, updatedAt = 0))
        ChatController(db, backend, 0).send(null, "oi", null, "cal-0.5", AppSettings())
        val sys = backend.requests.single().turns.first().toPlainText(ModelCapabilities.TEXT_ONLY)
        assertTrue(sys.contains("programa em Kotlin"))
        assertTrue(!sys.contains("desativada"))
    }

    @Test
    fun recoversInterruptedGeneration() = runBlocking {
        val cid = ChatController(db, ScriptedBackend(), 0).createConversation("x", "cal-0.5")
        db.messages().insert(MessageEntity(conversationId = cid, role = MessageRole.ASSISTANT, content = "pela met", modelId = "cal-0.5",
            createdAt = 0, status = MessageStatus.GENERATING))
        assertEquals(1, db.messages().markInterrupted())     // o que o app faz ao abrir
        assertEquals(MessageStatus.INTERRUPTED, db.messages().list(cid).single().status)
    }
}
