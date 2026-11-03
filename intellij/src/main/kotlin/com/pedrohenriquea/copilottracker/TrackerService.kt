package com.pedrohenriquea.copilottracker

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.messages.Topic
import java.nio.file.Path
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Estado mudou (auditoria, status, sessões): barra de status e painel redesenham. */
fun interface TrackerListener {
    fun changed()

    companion object {
        val TOPIC = Topic.create("CopilotTracker.changed", TrackerListener::class.java)
    }
}

/**
 * Serviço único da IDE: um poller, um leitor de conversas e um contador de
 * atividade para todos os projetos abertos (todas as janelas rodam no mesmo
 * processo). Guarda em cache o que a interface mostra, relido a cada 10 s.
 */
@Service(Service.Level.APP)
class TrackerService : Disposable {
    /** Pasta de dados compartilhada por todas as IDEs JetBrains do usuário. */
    val dataDir: Path = PathManager.getConfigDir().parent.resolve("copilot-branch-tracker")
    val store = Store(dataDir)
    val tracker = ActivityTracker(store) { readConfig().idleMinutes * 60_000L }
    val poller: Poller
    val watcher: ChatWatcher
    val agentWatcher: AgentWatcher
    private val agentDirs = AgentDirs(dataDir.resolve("agent-dirs.json"))
    /** Pastas do agente atribuídas por palpite (projeto em foco), até o workspace.xml do projeto ser gravado. */
    private val guessedDirs = java.util.concurrent.ConcurrentHashMap<String, Project>()

    private val scheduler = AppExecutorUtil.getAppScheduledExecutorService()
    private var pollTask: ScheduledFuture<*>? = null
    private var soonTask: ScheduledFuture<*>? = null
    private val tasks = ArrayList<ScheduledFuture<*>>()
    private var started = false

    @Volatile var auditCache: Audit? = null
        private set
    @Volatile var liveCache = 0.0
        private set
    @Volatile var autoCache: List<AuditRow> = emptyList()
        private set
    private var wasAuditing: Boolean? = null

    init {
        TrackerLog.file = dataDir.resolve("tracker.log")
        poller = Poller(store, Notifier, tracker::flush)
        poller.onStatus = { refresh() }
        poller.onAudit = { ended ->
            refresh()
            if (ended?.reason == "inatividade") {
                Notifier.announce(ended, "sem uso desde ${fmtTime(ended.end!!)}, auditoria encerrada", warn = true)
            }
        }
        watcher = ChatWatcher(store, ::contextOf) { pollSoon() }
        agentWatcher = AgentWatcher(store, ::agentDirContext, { pollSoon() }) { dir, turns, fallback ->
            if (poller.reconcile(dir, turns, fallback) > 0) refresh()
        }
    }

    /**
     * Projeto e branch de uma pasta do agente: o projeto aberto cujo
     * workspace.xml aponta para ela; sem isso, com `guess`, o projeto em foco
     * (pasta nova, ainda não gravada); senão, a última branch vista nela.
     */
    private fun agentDirContext(dir: String, guess: Boolean): BranchContext? {
        val open = ProjectManager.getInstance().openProjects.filter { !it.isDisposed }
        val project = open.firstOrNull { copilotDirOf(it) == dir }
            ?: guessedDirs[dir]?.takeIf { !it.isDisposed }
            ?: if (guess) (open.singleOrNull() ?: IdeFocusManager.getGlobalInstance().lastFocusedFrame?.project)?.also { guessedDirs[dir] = it } else null
        val ctx = project?.let(GitInfo::current)
        if (ctx != null) agentDirs.put(dir, ctx)
        return ctx ?: agentDirs.get(dir)
    }

    /** Liga timers e leitores na primeira abertura de projeto. */
    @Synchronized
    fun ensureStarted() {
        if (started) return
        started = true
        TrackerLog.info("Iniciado. Dados em $dataDir")
        tracker.start()
        watcher.start()
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(ConfigListener.TOPIC, ConfigListener { before, after ->
            onConfigChanged(before, after)
        })
        tasks += scheduler.scheduleWithFixedDelay(::safeScan, 1, watcher.intervalMs / 1000, TimeUnit.SECONDS)
        tasks += scheduler.scheduleWithFixedDelay({ tracker.tick(); tracker.flush() }, 15, 15, TimeUnit.SECONDS)
        // Outras IDEs podem iniciar ou finalizar a auditoria, e turnos chegam a qualquer momento.
        tasks += scheduler.scheduleWithFixedDelay(::refresh, 10, 10, TimeUnit.SECONDS)
        // Cronômetro: redesenha a cada segundo só com a auditoria em andamento, sem ler arquivo.
        tasks += scheduler.scheduleWithFixedDelay({
            if (auditCache?.let { it.end == null } == true) publish()
        }, 1, 1, TimeUnit.SECONDS)
        reschedule()
        scheduler.schedule({ poller.poll() }, 5, TimeUnit.SECONDS)
        refresh()
    }

    private fun safeScan() {
        try {
            watcher.scan()
            agentWatcher.scan()
        } catch (e: Throwable) {
            TrackerLog.error("Falha no leitor de conversas", e)
        }
    }

    /** Com auditoria aberta, consulta a cada 2 min para o total dela acompanhar o uso. */
    @Synchronized
    fun reschedule() {
        pollTask?.cancel(false)
        val cfg = readConfig()
        val minutes = if (store.readState().audit != null) minOf(2, cfg.pollMinutes) else cfg.pollMinutes
        pollTask = scheduler.scheduleWithFixedDelay({ poller.poll() }, minutes.toLong(), minutes.toLong(), TimeUnit.MINUTES)
    }

    /**
     * Turnos novos no chat: lê a fonte em 90 s, para o crescimento ir para eles
     * e não se misturar com os próximos. Turnos seguidos não adiam a leitura.
     */
    @Synchronized
    fun pollSoon() {
        refresh()
        if (soonTask?.isDone == false) return
        soonTask = scheduler.schedule({ poller.poll() }, 90, TimeUnit.SECONDS)
    }

    /** Projeto e branch de uma conversa do Copilot, pelo nome do projeto gravado nela. */
    private fun contextOf(projectName: String?): BranchContext {
        val open = ProjectManager.getInstance().openProjects.filter { !it.isDisposed }
        val project = open.firstOrNull { it.name == projectName }
            ?: open.singleOrNull()
            ?: IdeFocusManager.getGlobalInstance().lastFocusedFrame?.project
        return project?.let(GitInfo::current) ?: BranchContext(projectName ?: "(sem projeto)", "-")
    }

    /** Relê o estado compartilhado e avisa a interface. */
    fun refresh() {
        try {
            val audit = poller.activeAudit()
            auditCache = audit
            liveCache = if (audit != null) poller.liveCredits(audit) else 0.0
            autoCache = if (readConfig().mode == Mode.AUTO) {
                auditRows(store, audit, reportOptions(daysAgo(1))).filter { it.kind == "auto" }
            } else emptyList()
            val auditing = audit != null
            if (auditing != wasAuditing) {
                wasAuditing = auditing
                // Durante a auditoria, consultas mais frequentes (outra IDE pode ter iniciado).
                if (started) reschedule()
            }
        } catch (e: Exception) {
            TrackerLog.error("Falha ao montar as sessões automáticas: ${e.message}")
        }
        publish()
    }

    private fun publish() {
        ApplicationManager.getApplication().invokeLater {
            ApplicationManager.getApplication().messageBus.syncPublisher(TrackerListener.TOPIC).changed()
        }
    }

    private fun onConfigChanged(before: Config, after: Config) {
        val sourceChanged = before.scope != after.scope || before.account != after.account ||
            before.githubUser != after.githubUser || before.apiUrl != after.apiUrl
        if (before.mode != after.mode || before.autoGapMinutes != after.autoGapMinutes || before.autoLabelPattern != after.autoLabelPattern) {
            refresh()
            if (!sourceChanged && before.pollMinutes == after.pollMinutes) return
        }
        if (before.pollMinutes != after.pollMinutes) reschedule()
        if (before.githubUser != after.githubUser) poller.resetUser()
        if (sourceChanged || before.pollMinutes != after.pollMinutes) scheduler.schedule({ poller.poll() }, 1500, TimeUnit.MILLISECONDS)
    }

    /** Descrição curta da fonte consultada. */
    fun describeSource(): String {
        val cfg = readConfig()
        if (cfg.account.isEmpty()) return "não configurada"
        if (cfg.scope == Scope.SESSION) return "sessão do Copilot de ${cfg.account} (estimado pela cota)"
        if (cfg.apiUrl.isNotEmpty()) return "URL personalizada (${resolveEndpoint(cfg)})"
        val label = when (cfg.scope) {
            Scope.ENTERPRISE -> "enterprise"
            Scope.USER -> "conta pessoal"
            else -> "organização"
        }
        return "$label ${cfg.account}"
    }

    override fun dispose() {
        tasks.forEach { it.cancel(false) }
        pollTask?.cancel(false)
        soonTask?.cancel(false)
        tracker.dispose()
    }

    companion object {
        fun get(): TrackerService = ApplicationManager.getApplication().getService(TrackerService::class.java)
    }
}

/** Notificações do plugin (grupo "Copilot Tracker"). */
object Notifier : PollerUi {
    private fun group() = NotificationGroupManager.getInstance().getNotificationGroup("Copilot Tracker")

    private fun project(): Project? = IdeFocusManager.getGlobalInstance().lastFocusedFrame?.project

    fun info(message: String, vararg actions: Pair<String, () -> Unit>) = show(message, NotificationType.INFORMATION, actions)
    fun warn(message: String, vararg actions: Pair<String, () -> Unit>) = show(message, NotificationType.WARNING, actions)

    private fun show(message: String, type: NotificationType, actions: Array<out Pair<String, () -> Unit>>) {
        val n = group().createNotification("Copilot Tracker", message, type)
        for ((text, run) in actions) n.addAction(NotificationAction.createSimpleExpiring(text) { run() })
        n.notify(project())
    }

    override fun offerSession() {
        val accounts = try {
            copilotAccounts().map { it.user }.distinct()
        } catch (_: Exception) {
            emptyList()
        }
        val who = accounts.singleOrNull()?.let { " ($it)" } ?: ""
        info(
            "Usar o login do GitHub Copilot desta IDE$who para medir o consumo (sessão do Copilot, sem token)?",
            "Usar sessão do Copilot" to { Commands.useSession(project()) },
            "Configurar token" to { Commands.setToken(project()) },
        )
    }

    override fun notifyError(message: String, tokenProblem: Boolean) {
        warn(
            message,
            "Ver logs" to { Commands.showLogs(project()) },
            if (tokenProblem) "Trocar token" to { Commands.setToken(project()) } else "Configurar conexão" to { Commands.configure(project()) },
        )
    }

    /** Resumo de uma auditoria encerrada, com atalho para o painel. */
    fun announce(a: Audit, prefix: String, warn: Boolean = false) {
        val text = "$prefix \"${auditName(a)}\": ${"%.2f".format(a.credits)} créditos em ${fmtDuration((a.end ?: System.currentTimeMillis()) - a.start)}."
        val open = "Abrir painel" to { Commands.openDashboard(project()) }
        if (warn) warn(text, open) else info(text, open)
    }
}

fun fmtDuration(ms: Long): String {
    val m = maxOf(0, ms / 60_000)
    return if (m < 60) "$m min" else "${m / 60}h${(m % 60).toString().padStart(2, '0')}"
}

fun fmtClock(ms: Long): String {
    val s = maxOf(0, ms / 1000)
    fun pad(n: Long) = n.toString().padStart(2, '0')
    return "${pad(s / 3600)}:${pad(s / 60 % 60)}:${pad(s % 60)}"
}

fun fmtTime(t: Long): String =
    java.time.Instant.ofEpochMilli(t).atZone(java.time.ZoneId.systemDefault()).toLocalTime().withNano(0).toString()

fun fmtTokens(n: Long): String = if (n >= 1000) "%.1f mil".format(n / 1000.0) else n.toString()
