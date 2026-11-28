package lab.cal.mobile

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import lab.cal.mobile.agent.SandboxCodeRunner
import lab.cal.mobile.chat.ChatController
import lab.cal.mobile.web.HttpFetcher
import lab.cal.mobile.web.WebSearch
import lab.cal.mobile.diagnostics.DeviceMonitor
import lab.cal.mobile.inference.LlamaBackend
import lab.cal.mobile.models.ModelLibrary
import lab.cal.mobile.models.ModelManager
import lab.cal.mobile.settings.SettingsStore
import lab.cal.mobile.storage.CalDatabase
import java.io.File

/** Injeção de dependências manual (sem frameworks). Um processo = uma "sessão" de uso. */
class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext
    val sessionStart: Long = System.currentTimeMillis()
    val db: CalDatabase = CalDatabase.open(appContext)
    val settings = SettingsStore(appContext)
    val monitor = DeviceMonitor(appContext)
    val library = ModelLibrary(db.models(), File(appContext.filesDir, "models"))
    val backend = LlamaBackend(appContext.applicationInfo.nativeLibraryDir)
    val models = ModelManager(backend) { monitor.availRam() }
    val chat = ChatController(db, backend, sessionStart).apply {
        webSearch = WebSearch(HttpFetcher())
        codeRunner = SandboxCodeRunner(appContext)
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        // recuperação após encerramento inesperado: respostas pela metade viram "interrompidas"
        scope.launch { db.messages().markInterrupted() }
    }
}

class CalApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
