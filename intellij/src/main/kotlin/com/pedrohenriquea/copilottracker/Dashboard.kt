package com.pedrohenriquea.copilottracker

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLoadHandlerAdapter
import java.awt.Color
import javax.swing.SwingConstants

class DashboardFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        TrackerService.get().ensureStarted()
        val component = if (JBCefApp.isSupported()) {
            val panel = DashboardPanel(project)
            Disposer.register(toolWindow.disposable, panel)
            panel.browser.component
        } else {
            JBLabel("O painel precisa do navegador embutido (JCEF), indisponível nesta IDE. Use \"Exportar CSV\" no menu Tools › Copilot Tracker.", SwingConstants.CENTER)
        }
        toolWindow.contentManager.addContent(ContentFactory.getInstance().createContent(component, "", false))
    }
}

/**
 * Painel "Auditorias do Copilot": o mesmo HTML da extensão do VS Code, numa
 * aba JCEF. As cores vêm do tema da IDE, nas variáveis --vscode-* que o HTML usa.
 */
class DashboardPanel(private val project: Project) : com.intellij.openapi.Disposable {
    val browser = JBCefBrowser()
    private val query = JBCefJSQuery.create(browser as JBCefBrowserBase)
    private val gson = Gson()
    @Volatile private var ready = false

    init {
        query.addHandler { text ->
            try {
                val m = JsonParser.parseString(text).asJsonObject
                when (m.str("type")) {
                    "ready" -> {
                        ready = true
                        refresh()
                    }
                    "command" -> m.str("id")?.let { id ->
                        ApplicationManager.getApplication().invokeLater { Commands.run(id, project) }
                    }
                }
            } catch (e: Exception) {
                TrackerLog.error("Mensagem inválida do painel", e)
            }
            null
        }
        browser.jbCefClient.addLoadHandler(object : CefLoadHandlerAdapter() {
            override fun onLoadEnd(cefBrowser: CefBrowser, frame: CefFrame, httpStatusCode: Int) {
                if (!frame.isMain) return
                // Liga a ponte JS → Kotlin e entrega o que o painel mandou antes dela existir.
                cefBrowser.executeJavaScript(
                    "window.__bridge = function(s) { ${query.inject("s")} }; window.__flush();",
                    cefBrowser.url, 0,
                )
            }
        }, browser.cefBrowser)
        load()
        val bus = ApplicationManager.getApplication().messageBus.connect(this)
        bus.subscribe(TrackerListener.TOPIC, TrackerListener { refresh() })
        bus.subscribe(LafManagerListener.TOPIC, LafManagerListener { load() })
    }

    private fun load() {
        ready = false
        val html = javaClass.getResource("/dashboard/index.html")!!.readText()
        browser.loadHTML(html.replace("/*THEME*/", themeCss()))
    }

    /** Dados do painel, no formato que o HTML do VS Code espera. */
    fun refresh() {
        if (!ready) return
        val s = TrackerService.get()
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val state = s.store.readState()
                val opts = reportOptions()
                val status = when (val p = s.poller.current) {
                    is PollStatus.Ok -> mapOf("kind" to "ok")
                    is PollStatus.NeedsSetup -> mapOf("kind" to "needs-setup", "message" to p.message)
                    is PollStatus.Error -> mapOf("kind" to "error", "message" to p.message, "at" to p.at)
                }
                val data = linkedMapOf(
                    "type" to "data",
                    "audits" to auditRows(s.store, state.audit, opts),
                    "outside" to outsideByDate(s.store),
                    "requests" to chatRequests(s.store),
                    "live" to (state.audit?.let { s.poller.liveCredits(it) } ?: 0.0),
                    "today" to localDate(),
                    "current" to GitInfo.current(project),
                    "lastPoll" to state.lastPoll,
                    "status" to status,
                    "source" to s.describeSource(),
                    "lagMinutes" to readConfig().lagMinutes,
                    "mode" to if (opts.mode == Mode.AUTO) "auto" else "manual",
                    "gapMinutes" to opts.gapMs / 60_000,
                    "now" to System.currentTimeMillis(),
                )
                // U+2028/2029 são válidos em JSON mas quebram uma linha de JavaScript.
                val json = gson.toJson(data).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
                browser.cefBrowser.executeJavaScript("window.__receive($json);", browser.cefBrowser.url, 0)
            } catch (e: Exception) {
                TrackerLog.error("Falha ao montar o painel", e)
            }
        }
    }

    override fun dispose() {
        Disposer.dispose(query)
        Disposer.dispose(browser)
    }
}

private fun css(c: Color?): String = if (c == null) "transparent" else "rgba(${c.red},${c.green},${c.blue},${"%.3f".format(java.util.Locale.ROOT, c.alpha / 255.0)})"

/** Cores e fonte do tema da IDE nas variáveis --vscode-* do HTML. */
private fun themeCss(): String {
    val font = UIUtil.getLabelFont()
    val fg = UIUtil.getLabelForeground()
    val bg = UIUtil.getPanelBackground()
    val muted = UIUtil.getContextHelpForeground()
    val border = JBColor.border()
    val link = JBUI.CurrentTheme.Link.Foreground.ENABLED
    val accent = JBUI.CurrentTheme.Button.defaultButtonColorStart()
    val vars = mapOf(
        "--vscode-font-family" to "'${font.family}', system-ui, sans-serif",
        "--vscode-font-size" to "${font.size}px",
        "--vscode-foreground" to css(fg),
        "--vscode-descriptionForeground" to css(muted),
        "--vscode-editor-background" to css(bg),
        "--vscode-panel-border" to css(border),
        "--vscode-textLink-foreground" to css(link),
        "--vscode-button-background" to css(accent),
        "--vscode-button-foreground" to css(JBUI.CurrentTheme.Button.defaultButtonForeground() ?: Color.WHITE),
        "--vscode-button-hoverBackground" to css(accent),
        "--vscode-button-secondaryBackground" to css(JBUI.CurrentTheme.Button.buttonColorStart()),
        "--vscode-button-secondaryForeground" to css(fg),
        "--vscode-button-secondaryHoverBackground" to css(JBUI.CurrentTheme.Button.buttonColorStart()),
        "--vscode-focusBorder" to css(JBUI.CurrentTheme.Focus.focusColor()),
        "--vscode-list-hoverBackground" to css(JBUI.CurrentTheme.List.Hover.background(true)),
        "--vscode-editor-inactiveSelectionBackground" to css(JBUI.CurrentTheme.List.Selection.background(false)),
        "--vscode-editorWarning-foreground" to css(JBColor(Color(0xB0, 0x6A, 0x00), Color(0xE0, 0xA0, 0x40))),
        "--vscode-inputValidation-warningBorder" to css(JBColor(Color(0xE0, 0xA0, 0x40), Color(0x8A, 0x6A, 0x2A))),
        "--vscode-inputValidation-warningBackground" to css(JBColor(Color(0xFF, 0xF4, 0xD6), Color(0x3B, 0x33, 0x22))),
        "--vscode-inputValidation-errorBorder" to css(JBColor(Color(0xE0, 0x60, 0x60), Color(0x9A, 0x40, 0x40))),
        "--vscode-inputValidation-errorBackground" to css(JBColor(Color(0xFF, 0xE4, 0xE4), Color(0x4A, 0x2A, 0x2A))),
        "--vscode-charts-orange" to css(JBColor(Color(0xD9, 0x7A, 0x1E), Color(0xE8, 0x9A, 0x40))),
        "--vscode-charts-red" to css(JBColor(Color(0xD0, 0x40, 0x40), Color(0xE0, 0x60, 0x60))),
    )
    return ":root { " + vars.entries.joinToString(" ") { "${it.key}: ${it.value};" } + " } body { background: var(--vscode-editor-background); }"
}
