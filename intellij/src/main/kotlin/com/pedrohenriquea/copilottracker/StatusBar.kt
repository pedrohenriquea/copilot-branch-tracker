package com.pedrohenriquea.copilottracker

import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.util.Consumer
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryChangeListener
import java.awt.Component
import java.awt.event.MouseEvent

private const val WIDGET_ID = "CopilotTracker.audit"

class TrackerWidgetFactory : StatusBarWidgetFactory {
    override fun getId() = WIDGET_ID
    override fun getDisplayName() = "Copilot Tracker: auditoria"
    override fun isAvailable(project: Project) = true
    override fun createWidget(project: Project): StatusBarWidget = TrackerWidget(project)
}

/**
 * Item único da barra de status. Modo automático: créditos da sessão da branch
 * atual; clique abre o painel. Modo manual: "● Auditar" inicia. Com auditoria em
 * andamento, cronômetro e créditos; clique finaliza. Problemas de conexão
 * aparecem no mesmo item.
 */
class TrackerWidget(private val project: Project) : StatusBarWidget, StatusBarWidget.TextPresentation {
    private var statusBar: StatusBar? = null

    override fun ID() = WIDGET_ID
    override fun getPresentation() = this

    override fun install(statusBar: StatusBar) {
        this.statusBar = statusBar
        val update = { statusBar.updateWidget(WIDGET_ID) }
        val bus = project.messageBus.connect(this)
        bus.subscribe(TrackerListener.TOPIC, TrackerListener { update() })
        bus.subscribe(GitRepository.GIT_REPO_CHANGE, GitRepositoryChangeListener { update() })
        bus.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun selectionChanged(event: FileEditorManagerEvent) = update()
        })
    }

    private data class View(val text: String, val tooltip: String, val click: () -> Unit)

    private fun view(): View {
        val s = TrackerService.get()
        val a = s.auditCache
        val ctx = GitInfo.current(project)
        val ps = s.poller.current
        val auto = readConfig().mode == Mode.AUTO
        val esc = StringUtil::escapeXmlEntities
        val problem = when (ps) {
            is PollStatus.Error -> "<b>Erro ao ler o consumo</b><br>${esc(ps.message)}<hr>"
            is PollStatus.NeedsSetup -> "<b>Conexão pendente</b><br>${esc(ps.message)}<hr>"
            else -> ""
        }
        val warn = if (ps is PollStatus.Error) "⚠ " else ""
        if (a == null) {
            if (ps is PollStatus.NeedsSetup) {
                return View("⚙ Copilot Tracker", "<html>$problem Clique para usar a sessão do Copilot.</html>") { Commands.useSession(project) }
            }
            if (auto) {
                val session = ctx?.let { openAutoSession(s.autoCache, it.repo, it.branch) }
                val text = warn + (if (session != null) "◉ ${"%.1f".format(session.credits)} cr" else "◉ Auto") +
                    (ctx?.let { " · ${session?.label ?: it.branch}" } ?: "")
                val body = if (ctx == null) "Abra um projeto: os turnos do Copilot Chat vão para a branch dele."
                else "Turnos do Copilot Chat neste projeto vão para ${esc(ctx.repo)} / ${esc(ctx.branch)}.<br><br>" + (
                    if (session != null) "Sessão desde ${fmtTime(session.start)}: ${"%.2f".format(session.credits)} créditos em ${session.reqIds.size} turno(s)."
                    else "Sem turnos nesta branch nos últimos ${readConfig().autoGapMinutes} min."
                    )
                return View(text, "<html>$problem<b>Modo automático</b><br>$body<br><br>Clique para abrir o painel. Auditoria com nome e modo: menu Tools › Copilot Tracker.</html>") {
                    Commands.openDashboard(project)
                }
            }
            val body = if (ctx != null) "<b>Iniciar auditoria</b> em ${esc(ctx.repo)} / ${esc(ctx.branch)}<br>Todo o consumo do Copilot até você finalizar vai para esta branch. Atalho: Ctrl+Alt+Shift+A."
            else "Abra um projeto para iniciar uma auditoria na branch dele."
            return View("$warn● Auditar", "<html>$problem$body</html>") { Commands.startAudit(project) }
        }
        val elsewhere = ctx != null && (ctx.repo != a.r || ctx.branch != a.b)
        val closing = a.end != null
        val credits = a.credits + s.liveCache
        val text = "${if (closing) "⟳" else "■"} ${fmtClock((a.end ?: System.currentTimeMillis()) - a.start)} · ${"%.1f".format(credits)} cr · " +
            "${a.label ?: a.b}${if (elsewhere) " ⚠" else ""}"
        var body = "<b>Auditoria${a.label?.let { ": " + esc(it) } ?: ""}</b><br>${esc(a.r)} / ${esc(a.b)}<br>" +
            "Desde ${fmtTime(a.start)} · ${"%.2f".format(credits)} créditos até agora<br><br>"
        if (elsewhere) {
            body += if (auto) "Você está em ${esc(ctx!!.repo)} / ${esc(ctx.branch)}: os turnos daqui vão para a sessão automática desta branch, não para a auditoria.<br><br>"
            else "Você está em ${esc(ctx!!.repo)} / ${esc(ctx.branch)}, mas o consumo continua indo para a auditoria.<br><br>"
        }
        body += if (closing) "Finalizada; fechando o total depois do atraso configurado (lagMinutes)."
        else "Clique para finalizar. Descartar: menu Tools › Copilot Tracker."
        return View(warn + text, "<html>$problem$body</html>") {
            if (closing) Commands.openDashboard(project) else Commands.stopAudit(project)
        }
    }

    override fun getText(): String = view().text
    override fun getTooltipText(): String = view().tooltip
    override fun getAlignment(): Float = Component.LEFT_ALIGNMENT
    override fun getClickConsumer(): Consumer<MouseEvent> = Consumer { view().click() }

    override fun dispose() {
        statusBar = null
    }
}
