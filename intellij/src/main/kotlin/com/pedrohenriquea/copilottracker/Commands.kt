package com.pedrohenriquea.copilottracker

import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.InputValidator
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.dsl.builder.bind
import com.intellij.ui.dsl.builder.panel
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.ToolWindowManager
import java.awt.datatransfer.StringSelection
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/** Roda `work` fora da thread de interface, com progresso, e chama `done` de volta nela. */
fun <T> background(project: Project?, title: String, work: () -> T, done: (Result<T>) -> Unit) {
    object : Task.Backgroundable(project, title, false) {
        private var result: Result<T>? = null
        override fun run(indicator: ProgressIndicator) {
            result = runCatching(work)
        }

        override fun onFinished() {
            done(result ?: Result.failure(IllegalStateException("Tarefa interrompida.")))
        }
    }.queue()
}

private const val TITLE = "Copilot Tracker"

private class Choice(var index: Int)

/** Escolha entre opções (como a QuickPick do VS Code). Devolve o índice ou -1 se cancelado. */
fun choose(project: Project?, message: String, options: List<String>, initial: Int = 0, title: String = TITLE): Int {
    val choice = Choice(initial.coerceIn(0, options.lastIndex))
    val dialog = object : DialogWrapper(project) {
        init {
            this.title = title
            init()
        }

        override fun createCenterPanel() = panel {
            row { text(StringUtil.escapeXmlEntities(message).replace("\n", "<br>")) }
            buttonsGroup {
                options.forEachIndexed { i, o -> row { radioButton(o, i) } }
            }.bind(choice::index)
        }
    }
    return if (dialog.showAndGet()) choice.index else -1
}

/** Comandos do plugin: chamados pelas ações do menu, pela barra de status e pelo painel. */
object Commands {
    private val svc get() = TrackerService.get()

    fun startAudit(project: Project?) {
        val s = svc
        if (s.poller.current is PollStatus.NeedsSetup) {
            Notifier.warn(
                "Para medir o consumo, conecte uma conta primeiro.",
                "Usar sessão do Copilot" to { useSession(project) },
                "Outras opções" to { configure(project) },
            )
            return
        }
        val ctx = project?.let(GitInfo::current)
        if (ctx == null) {
            Notifier.warn("Abra um projeto para iniciar a auditoria na branch dele.")
            return
        }
        val open = s.poller.activeAudit()
        if (open != null) {
            val ok = Messages.showOkCancelDialog(
                project, "Já existe uma auditoria em andamento: \"${auditName(open)}\".", TITLE,
                "Finalizar e iniciar nova", "Cancelar", Messages.getWarningIcon(),
            )
            if (ok != Messages.OK) return
            stopAudit(project) { if (s.poller.activeAudit() == null) startAudit(project) }
            return
        }
        val label = Messages.showInputDialog(
            project,
            if (readConfig().mode == Mode.AUTO) "Nome da tarefa (opcional). Os turnos do chat desta branch até finalizar entram na auditoria.\nex.: PROJ-123 ajuste no login"
            else "Nome da tarefa (opcional). Todo o consumo até finalizar vai para esta branch.\nex.: PROJ-123 ajuste no login",
            "Auditoria em ${ctx.repo} / ${ctx.branch}", null,
        ) ?: return
        background(project, "Copilot Tracker: lendo o consumo atual...", { s.poller.startAudit(ctx.repo, ctx.branch, label.trim()) }) { r ->
            s.refresh()
            r.onSuccess { a -> TrackerLog.info("Auditoria iniciada: ${auditName(a)}") }
                .onFailure { e -> Notifier.warn(e.message ?: e.toString()) }
        }
    }

    fun stopAudit(project: Project?, then: (() -> Unit)? = null) {
        val s = svc
        if (s.poller.activeAudit() == null) {
            Notifier.info("Nenhuma auditoria em andamento.")
            return
        }
        background(project, "Copilot Tracker: lendo o consumo final...", { s.poller.stopAudit() }) { r ->
            s.refresh()
            val (a, closed) = r.getOrNull() ?: return@background
            when {
                closed -> Notifier.announce(a, "Auditoria finalizada")
                s.poller.current != PollStatus.Ok ->
                    Notifier.announce(a, "Auditoria finalizada sem a leitura final (fecha na próxima leitura bem-sucedida)", warn = true)
                else -> Notifier.announce(a, "Auditoria finalizada; o total fecha após o atraso configurado (lagMinutes)")
            }
            then?.invoke()
        }
    }

    fun toggleAudit(project: Project?) = if (svc.poller.activeAudit() != null) stopAudit(project) else startAudit(project)

    fun discardAudit(project: Project?) {
        val s = svc
        val open = s.poller.activeAudit()
        if (open == null) {
            Notifier.info("Nenhuma auditoria em andamento.")
            return
        }
        val dest = if (readConfig().mode == Mode.AUTO) "a sessão automática da branch." else "\"$OUTSIDE_AUDIT_REPO\"."
        val ok = Messages.showOkCancelDialog(
            project, "Os ${"%.2f".format(open.credits + s.poller.liveCredits(open))} créditos dela passam para $dest",
            "Descartar a auditoria \"${auditName(open)}\"?", "Descartar", "Cancelar", Messages.getWarningIcon(),
        )
        if (ok != Messages.OK) return
        s.poller.discardAudit()
        s.refresh()
    }

    fun switchMode(project: Project?) {
        val mode = readConfig().mode
        val pick = choose(
            project, "Como o consumo é ligado às tarefas?",
            listOf(
                "Automático: cada turno do Copilot Chat vai para o projeto/branch da conversa, sem clique",
                "Manual: só conta o que estiver dentro de uma auditoria iniciada por você",
            ),
            if (mode == Mode.AUTO) 0 else 1, "Copilot Tracker: modo de medição",
        )
        val picked = when (pick) {
            0 -> Mode.AUTO
            1 -> Mode.MANUAL
            else -> return
        }
        if (picked == mode) return
        TrackerSettings.get().update { it.mode = if (picked == Mode.AUTO) "auto" else "manual" }
        TrackerLog.info("Modo alterado para ${if (picked == Mode.AUTO) "automático" else "manual"}.")
    }

    /**
     * Usa o login do plugin GitHub Copilot (apps.json) para ler a cota. Pede
     * confirmação: é o equivalente ao "Permitir" do VS Code.
     */
    fun useSession(project: Project?, chooseOther: Boolean = false) {
        val accounts = try {
            copilotAccounts()
        } catch (e: Exception) {
            emptyList()
        }
        val users = accounts.map { it.user }.distinctBy { it.lowercase() }
        if (users.isEmpty()) {
            Notifier.warn(
                "Nenhum login do GitHub Copilot encontrado em ${copilotConfigDir()}. Entre no GitHub Copilot pela IDE ou use um token.",
                "Configurar token" to { setToken(project) },
            )
            return
        }
        val user = if (users.size == 1 && !chooseOther) users[0] else {
            val i = choose(project, "Qual conta acompanhar?", users)
            if (i < 0) return
            users[i]
        }
        val ok = Messages.showOkCancelDialog(
            project,
            "O plugin vai usar o login do GitHub Copilot de \"$user\" (${copilotConfigDir().resolve("apps.json")}) só para ler a cota de créditos " +
                "em ${accounts.first { it.user.equals(user, true) }.apiBase}/copilot_internal/user. O token não é copiado nem gravado.",
            "Usar a sessão do Copilot?", "Usar", "Cancelar", Messages.getQuestionIcon(),
        )
        if (ok != Messages.OK) return
        saveSessionConfig(user)
        TrackerLog.info("Conexão alterada para ${svc.describeSource()}")
        applyAndCheck(project)
    }

    fun configure(project: Project?) {
        val cfg = readConfig()
        val options = listOf(
            "Sessão do Copilot (sem token)", "Conta pessoal (Copilot Pro/Pro+)", "Organização", "Enterprise", "URL personalizada",
        )
        val current = when {
            cfg.scope == Scope.SESSION -> 0
            cfg.apiUrl.isNotEmpty() -> 4
            cfg.scope == Scope.USER -> 1
            cfg.scope == Scope.ENTERPRISE -> 3
            else -> 2
        }
        val pick = choose(
            project,
            "Onde o Copilot é cobrado?\n\nSessão: login do Copilot na IDE, estimado pela cota mensal.\n" +
                "Conta pessoal, organização ou enterprise: API de billing (…/settings/billing/ai_credit/usage), com token.",
            options, current,
        )
        if (pick < 0) return
        if (pick == 0) return useSession(project, chooseOther = true)

        var apiUrl = ""
        if (pick == 4) {
            apiUrl = Messages.showInputDialog(
                project, "{account} é trocado pela conta. Os parâmetros year, month, day e user são adicionados automaticamente.",
                "URL do endpoint de uso de AI credits", null,
                cfg.apiUrl.ifEmpty { "https://api.github.com/organizations/{account}/settings/billing/ai_credit/usage" },
                object : InputValidator {
                    override fun checkInput(s: String?) = s?.trim()?.matches(Regex("^https?://\\S+$")) == true
                    override fun canClose(s: String?) = checkInput(s)
                },
            )?.trim() ?: return
        }
        val title = when (pick) {
            1 -> "Seu login no GitHub"
            2 -> "Slug da organização"
            3 -> "Slug da enterprise"
            else -> "Conta usada no {account}"
        }
        val account = Messages.showInputDialog(
            project, "Como aparece na URL do GitHub (ex.: github.com/minha-org → minha-org).", title, null, cfg.account,
            object : InputValidator {
                override fun checkInput(s: String?) = !s.isNullOrBlank()
                override fun canClose(s: String?) = checkInput(s)
            },
        )?.trim() ?: return
        TrackerSettings.get().update {
            it.scope = when (pick) {
                1 -> Scope.USER.id
                3 -> Scope.ENTERPRISE.id
                4 -> if (cfg.scope == Scope.SESSION) Scope.ORGANIZATION.id else cfg.scope.id
                else -> Scope.ORGANIZATION.id
            }
            it.apiUrl = apiUrl
            it.account = account
        }
        TrackerLog.info("Conexão alterada para ${svc.describeSource()}")
        if (Tokens.get() == null) setToken(project) else applyAndCheck(project)
    }

    /** Consulta logo após uma mudança feita pelos comandos; erros já viram aviso no poller. */
    private fun applyAndCheck(project: Project?) {
        val s = svc
        background(project, "Copilot Tracker: consultando API", { s.poller.poll(force = true) }) {
            s.refresh()
            if (s.poller.current == PollStatus.Ok) Notifier.info("Conexão OK com ${s.describeSource()}.")
        }
    }

    fun pollNow(project: Project?) {
        val s = svc
        background(project, "Copilot Tracker: consultando API", { s.poller.poll(force = true) }) { s.refresh() }
    }

    fun setToken(project: Project?) {
        val token = Messages.showPasswordDialog(
            project, "Token do GitHub com leitura de billing.\nFica guardado no cofre de senhas da IDE, não nas configurações.",
            "Token do GitHub", null,
        )?.trim()
        if (token.isNullOrEmpty()) return
        Tokens.set(token)
        TrackerLog.info("Token atualizado.")
        svc.poller.resetUser()
        // Na sessão do Copilot o token não é usado: pede para escolher onde ele vale.
        if (readConfig().account.isEmpty() || readConfig().scope == Scope.SESSION) configure(project) else applyAndCheck(project)
    }

    fun clearToken(project: Project?) {
        Tokens.set(null)
        TrackerLog.info("Token removido.")
        Notifier.info("Token removido.")
        pollNow(project)
    }

    fun testConnection(project: Project?) {
        val s = svc
        background(project, "Copilot Tracker: testando conexão...", { s.poller.test() }) { r ->
            r.onSuccess {
                TrackerLog.info("Teste OK: ${it.source} (usuário ${it.user}) → ${"%.2f".format(it.total.credits)} créditos ${it.period}")
                Notifier.info("Conexão OK. ${it.user} tem ${"%.1f".format(it.total.credits)} créditos ${it.period} em ${s.describeSource()}.")
            }.onFailure { e ->
                val message = describeError(e)
                TrackerLog.error("Teste falhou: $message")
                Notifier.notifyError(message, "401" in message && readConfig().scope != Scope.SESSION)
            }
        }
    }

    private data class Check(val at: Long, val credits: Double, val source: String)
    private var check: Check? = null

    /**
     * Conferência da detecção de turnos: a 1ª execução marca o total da fonte;
     * a seguinte mostra quanto ele cresceu, quantos turnos do chat foram vistos
     * no intervalo e quanto foi atribuído a eles.
     */
    fun verifyChat(project: Project?) {
        val s = svc
        background(project, "Copilot Tracker: lendo a fonte...", { s.poller.test() }) { r ->
            val t = r.getOrElse { e ->
                val message = describeError(e)
                TrackerLog.error("Conferência: leitura da fonte falhou: $message")
                Notifier.notifyError(message, false)
                return@background
            }
            fun begin() {
                check = Check(System.currentTimeMillis(), t.total.credits, t.source)
                TrackerLog.info("Conferência iniciada: ${"%.2f".format(t.total.credits)} créditos ${t.period} em ${t.source}.")
                Notifier.info(
                    "Conferência iniciada (${"%.1f".format(t.total.credits)} créditos ${t.period}). Faça alguns pedidos no Copilot Chat, " +
                        "espere dois ou três minutos e rode o comando de novo.",
                )
            }
            val c = check
            if (c == null || c.source != t.source) return@background begin()
            val since = c.at
            val turns = s.store.readRequests(localDate(since - Store.DAY_MS)).filter { it.at > since }.distinctBy { it.id }
            val ids = turns.map { it.id }.toSet()
            val attributed = s.store.readCredits(localDate(since - Store.DAY_MS)).filter { it.q in ids }.sumOf { it.c }
            val src = t.total.credits - c.credits
            val summary = "Desde ${fmtTime(since)}: a fonte cresceu ${"%.2f".format(src)} créditos; ${turns.size} turno(s) do chat " +
                "detectados, com ${"%.2f".format(attributed)} créditos atribuídos até a última leitura."
            TrackerLog.info("Conferência: $summary Fonte ${t.source}.")
            for (q in turns) TrackerLog.info("  ${fmtTime(q.t)} ${q.r} / ${q.b} · ${q.m} (${q.mode})")
            Notifier.info(
                "$summary Se você fez pedidos e nenhum turno apareceu, a leitura das conversas do Copilot falhou: veja os logs.",
                "Recomeçar" to { begin() }, "Ver logs" to { showLogs(project) },
            )
        }
    }

    fun diagnoseSession(project: Project?) {
        val accounts = try {
            copilotAccounts()
        } catch (_: Exception) {
            emptyList()
        }
        if (accounts.isEmpty()) {
            Notifier.warn("Nenhum login do GitHub Copilot encontrado em ${copilotConfigDir()}.")
            return
        }
        val users = accounts.map { it.user }.distinctBy { it.lowercase() }
        val user = if (users.size == 1) users[0] else {
            val i = choose(project, "Qual conta diagnosticar?", users)
            if (i < 0) return
            users[i]
        }
        val logins = accounts.filter { it.user.equals(user, true) }
        val acc = logins.first()
        TrackerLog.info("Diagnóstico da cota: conta ${acc.user}, ${logins.size} login(s) do Copilot")
        // Um diagnóstico por login (aplicativo OAuth); vale o primeiro que trouxer a cota.
        val run = {
            val all = logins.map { diagnose(it) }
            val best = all.firstOrNull { it.usable } ?: all.first()
            best.copy(text = all.joinToString("\n") { it.text })
        }
        background(project, "Copilot Tracker: diagnosticando a cota...", run) { r ->
            val d = r.getOrElse { e ->
                val message = describeError(e)
                TrackerLog.error("Diagnóstico falhou: $message")
                Notifier.warn("Diagnóstico falhou. $message", "Ver logs" to { showLogs(project) })
                return@background
            }
            val cfg = readConfig()
            val inUse = cfg.scope == Scope.SESSION && cfg.account.equals(acc.user, true)
            val actions = mutableListOf<Pair<String, () -> Unit>>("Copiar resultado" to {
                CopyPasteManager.getInstance().setContents(StringSelection(d.text))
            }, "Ver logs" to { showLogs(project) })
            if (d.usable && !inUse) actions.add(0, "Usar esta conta no rastreio" to {
                saveSessionConfig(acc.user)
                TrackerLog.info("Conexão alterada pelo diagnóstico: sessão do Copilot de ${acc.user}")
            })
            Notifier.info("Diagnóstico de ${acc.user}. ${d.summary}", *actions.toTypedArray())
        }
    }

    fun showLogs(project: Project?) {
        val file = TrackerLog.file ?: return
        if (!Files.exists(file)) Files.writeString(file, "")
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file) ?: return
        if (project != null) FileEditorManager.getInstance(project).openFile(vf, true) else RevealFileAction.openFile(file)
    }

    fun openDashboard(project: Project?) {
        if (project == null) return
        ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)?.activate(null)
    }

    fun exportCsv(project: Project?) {
        val s = svc
        val wrapper = FileChooserFactory.getInstance()
            .createSaveFileDialog(FileSaverDescriptor("Exportar CSV", "Auditorias e sessões do Copilot", "csv"), project)
            .save("auditorias-copilot-${localDate()}.csv") ?: return
        val csv = toCsv(auditRows(s.store, s.store.readState().audit, reportOptions()))
        Files.writeString(wrapper.file.toPath(), csv, StandardCharsets.UTF_8)
        Notifier.info("CSV exportado: ${wrapper.file}")
    }

    fun openDataFolder() {
        Files.createDirectories(svc.dataDir)
        RevealFileAction.openDirectory(svc.dataDir)
    }

    /** Comandos que o painel pode disparar (mesmos ids da extensão do VS Code). */
    fun run(id: String, project: Project?) {
        when (id) {
            "copilotTracker.startAudit" -> startAudit(project)
            "copilotTracker.stopAudit" -> stopAudit(project)
            "copilotTracker.discardAudit" -> discardAudit(project)
            "copilotTracker.pollNow" -> pollNow(project)
            "copilotTracker.exportCsv" -> exportCsv(project)
            "copilotTracker.showLogs" -> showLogs(project)
            "copilotTracker.configure" -> configure(project)
            "copilotTracker.setToken" -> setToken(project)
            "copilotTracker.useSession" -> useSession(project)
            "copilotTracker.switchMode" -> switchMode(project)
        }
    }
}

const val TOOL_WINDOW_ID = "Copilot Tracker"
