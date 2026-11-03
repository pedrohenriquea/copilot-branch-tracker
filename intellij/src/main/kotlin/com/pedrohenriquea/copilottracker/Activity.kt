package com.pedrohenriquea.copilottracker

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectLocator
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.openapi.wm.IdeFrame

/**
 * Conta tempo ativo na branch atual. A IDE conta como ativa se:
 * - está em foco e houve algum evento nos últimos N minutos; ou
 * - algum arquivo foi editado nos últimos N minutos, mesmo sem foco
 *   (ex.: o agente do Copilot trabalhando enquanto você está em outra janela).
 * É a base do encerramento automático de auditorias esquecidas.
 */
class ActivityTracker(private val store: Store, private val idleMs: () -> Long) : Disposable {
    @Volatile private var lastActivity = System.currentTimeMillis()
    @Volatile private var lastEdit = 0L
    @Volatile private var lastEditProject: Project? = null
    private val pending = LinkedHashMap<String, ActivityLine>()

    fun start() {
        val multicaster = EditorFactory.getInstance().eventMulticaster
        multicaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                val file = FileDocumentManager.getInstance().getFile(event.document) ?: return
                if (!file.isInLocalFileSystem) return
                touch()
                lastEdit = System.currentTimeMillis()
                lastEditProject = ProjectLocator.getInstance().guessProjectForFile(file)
            }
        }, this)
        multicaster.addCaretListener(object : CaretListener {
            override fun caretPositionChanged(event: CaretEvent) = touch()
        }, this)
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            ApplicationActivationListener.TOPIC,
            object : ApplicationActivationListener {
                override fun applicationActivated(ideFrame: IdeFrame) = touch()
            },
        )
    }

    private fun touch() {
        lastActivity = System.currentTimeMillis()
    }

    private fun focused(): Boolean = ApplicationManager.getApplication().isActive

    fun isActive(): Boolean {
        val now = System.currentTimeMillis()
        val idle = idleMs()
        return (focused() && now - lastActivity <= idle) || now - lastEdit <= idle
    }

    /** Projeto em uso: o da janela em foco ou, sem foco, o do último arquivo editado. */
    private fun activeProject(): Project? {
        val frame = IdeFocusManager.getGlobalInstance().lastFocusedFrame
        return (if (focused()) frame?.project else null) ?: lastEditProject?.takeIf { !it.isDisposed } ?: frame?.project
    }

    /** Chamado a cada 15 s. */
    @Synchronized
    fun tick() {
        if (!isActive()) return
        val project = activeProject() ?: return
        val ctx = GitInfo.current(project) ?: return
        val key = "${ctx.repo}\u0000${ctx.branch}"
        val cur = pending[key]
        pending[key] = ActivityLine(0, "", ctx.repo, ctx.branch, (cur?.s ?: 0.0) + TICK_MS / 1000.0)
    }

    /** Grava o tempo acumulado. Chamado a cada 15 s e antes de cada leitura da fonte. */
    @Synchronized
    fun flush() {
        if (pending.isEmpty()) return
        val t = System.currentTimeMillis()
        val d = localDate(t)
        try {
            val it = pending.entries.iterator()
            while (it.hasNext()) {
                val p = it.next().value
                store.appendActivity(ActivityLine(t, d, p.r, p.b, p.s))
                it.remove()
            }
        } catch (e: Exception) {
            // Mantém o pendente para tentar de novo no próximo flush.
            TrackerLog.error("Falha ao gravar atividade em ${store.dir}: ${e.message}")
        }
    }

    override fun dispose() {
        flush()
    }

    companion object {
        const val TICK_MS = 15_000L
    }
}
