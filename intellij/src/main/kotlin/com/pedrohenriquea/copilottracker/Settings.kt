package com.pedrohenriquea.copilottracker

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.util.xmlb.XmlSerializerUtil

/** auto = cada pedido do chat vai para a branch do projeto da conversa; manual = só auditorias iniciadas pelo usuário. */
enum class Mode { AUTO, MANUAL }

/** De onde vem a leitura do consumo. */
enum class Scope(val id: String) {
    SESSION("session"), USER("user"), ORGANIZATION("organization"), ENTERPRISE("enterprise");

    companion object {
        fun of(id: String?): Scope = entries.firstOrNull { it.id == id } ?: SESSION
    }
}

/** Configuração gravada pela IDE (copilotBranchTracker.xml), igual para todos os projetos. */
@Service(Service.Level.APP)
@State(name = "CopilotBranchTracker", storages = [Storage("copilotBranchTracker.xml")])
class TrackerSettings : PersistentStateComponent<TrackerSettings.Data> {
    class Data {
        var mode: String = "auto"
        var autoGapMinutes: Int = 30
        var autoLabelPattern: String = "[A-Z][A-Z0-9]+-\\d+"
        var scope: String = "session"
        var account: String = ""
        var githubUser: String = ""
        var apiUrl: String = ""
        var pollMinutes: Int = 10
        var idleMinutes: Int = 5
        var lagMinutes: Int = 0
        var auditIdleMinutes: Int = 30
        /** Mensagem de boas-vindas já mostrada. */
        var welcomed: Boolean = false
    }

    private var data = Data()

    override fun getState(): Data = data
    override fun loadState(state: Data) {
        XmlSerializerUtil.copyBean(state, data)
    }

    /** Altera a configuração e avisa o serviço (como o onDidChangeConfiguration do VS Code). */
    fun update(change: (Data) -> Unit) {
        val before = config()
        change(data)
        val after = config()
        if (before != after) {
            ApplicationManager.getApplication().messageBus.syncPublisher(ConfigListener.TOPIC).changed(before, after)
        }
    }

    fun config(): Config = Config(
        scope = Scope.of(data.scope),
        account = data.account.trim(),
        githubUser = data.githubUser.trim(),
        apiUrl = data.apiUrl.trim(),
        pollMinutes = maxOf(2, data.pollMinutes),
        idleMinutes = maxOf(1, data.idleMinutes),
        lagMinutes = maxOf(0, data.lagMinutes),
        auditIdleMinutes = maxOf(5, data.auditIdleMinutes),
        mode = if (data.mode == "manual") Mode.MANUAL else Mode.AUTO,
        autoGapMinutes = maxOf(5, data.autoGapMinutes),
        autoLabelPattern = data.autoLabelPattern.trim(),
    )

    companion object {
        fun get(): TrackerSettings = ApplicationManager.getApplication().getService(TrackerSettings::class.java)
    }
}

data class Config(
    val scope: Scope,
    val account: String,
    val githubUser: String,
    val apiUrl: String,
    val pollMinutes: Int,
    val idleMinutes: Int,
    val lagMinutes: Int,
    /** Minutos sem atividade para encerrar sozinha uma auditoria esquecida. */
    val auditIdleMinutes: Int,
    val mode: Mode,
    /** Pausa entre pedidos na mesma branch que encerra uma sessão automática. */
    val autoGapMinutes: Int,
    /** Regex que tira o nome da tarefa do nome da branch (vazio = sem nome automático). */
    val autoLabelPattern: String,
)

fun readConfig(): Config = TrackerSettings.get().config()

fun interface ConfigListener {
    fun changed(before: Config, after: Config)

    companion object {
        val TOPIC = com.intellij.util.messages.Topic.create("CopilotTracker.config", ConfigListener::class.java)
    }
}
