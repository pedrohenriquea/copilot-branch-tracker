package com.pedrohenriquea.copilottracker

import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.toNullableProperty

/** Settings › Tools › Copilot Branch Tracker: as mesmas configurações da extensão do VS Code. */
class TrackerConfigurable : BoundConfigurable("Copilot Branch Tracker") {
    private val edit = TrackerSettings.Data().also { com.intellij.util.xmlb.XmlSerializerUtil.copyBean(TrackerSettings.get().state, it) }

    override fun createPanel(): DialogPanel = panel {
        group("Medição") {
            row("Modo:") {
                comboBox(listOf("auto", "manual"), com.intellij.ui.SimpleListCellRenderer.create("") {
                    if (it == "manual") "Manual: só auditorias iniciadas por você" else "Automático: cada turno do chat na branch do projeto"
                }).bindItem(edit::mode.toNullableProperty())
            }
            row("Pausa que encerra uma sessão automática (min):") { intTextField(5..1440).bindIntText(edit::autoGapMinutes) }
            row("Nome da tarefa tirado da branch (regex):") {
                textField().bindText(edit::autoLabelPattern).align(AlignX.FILL)
                    .comment("ex.: feature/PROJ-123-login → PROJ-123. Vazio = sem nome.")
            }
        }
        group("Fonte do consumo") {
            row("Escopo:") {
                comboBox(Scope.entries.map { it.id }, com.intellij.ui.SimpleListCellRenderer.create("") {
                    when (it) {
                        "user" -> "Conta pessoal (com token)"
                        "organization" -> "Organização (com token)"
                        "enterprise" -> "Enterprise (com token)"
                        else -> "Sessão do Copilot (sem token, pela cota mensal)"
                    }
                }).bindItem(edit::scope.toNullableProperty())
            }
            row("Conta:") {
                textField().bindText(edit::account).align(AlignX.FILL)
                    .comment("Login da sessão do Copilot, seu login (conta pessoal) ou slug da organização/enterprise.")
            }
            row("Usuário do GitHub a rastrear:") {
                textField().bindText(edit::githubUser).align(AlignX.FILL).comment("Vazio = dono do token.")
            }
            row("URL do endpoint (opcional):") {
                textField().bindText(edit::apiUrl).align(AlignX.FILL).comment("Use {account} como marcador. Vazio = endpoint padrão do escopo.")
            }
        }
        group("Leituras e auditorias") {
            row("Intervalo entre leituras (min):") { intTextField(2..1440).bindIntText(edit::pollMinutes) }
            row("Minutos sem eventos para a IDE deixar de contar como em uso:") { intTextField(1..1440).bindIntText(edit::idleMinutes) }
            row("Atraso da fonte (min):") { intTextField(0..1440).bindIntText(edit::lagMinutes) }
            row("Encerrar auditoria esquecida após (min sem atividade):") { intTextField(5..1440).bindIntText(edit::auditIdleMinutes) }
        }
        row {
            comment("O token do GitHub fica no cofre de senhas da IDE: menu Tools › Copilot Tracker › Configurar token do GitHub.")
        }
    }

    override fun apply() {
        super.apply()
        TrackerSettings.get().update { com.intellij.util.xmlb.XmlSerializerUtil.copyBean(edit, it) }
    }

    override fun reset() {
        com.intellij.util.xmlb.XmlSerializerUtil.copyBean(TrackerSettings.get().state, edit)
        super.reset()
    }
}

/** Ao abrir um projeto: liga o serviço e, na primeira vez, explica como funciona. */
class TrackerStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        TrackerService.get().ensureStarted()
        val settings = TrackerSettings.get()
        if (settings.state.welcomed) return
        settings.state.welcomed = true
        val auto = readConfig().mode == Mode.AUTO
        val p = ProjectManager.getInstance().openProjects.firstOrNull()
        Notifier.info(
            if (auto) "Modo automático: cada turno do Copilot Chat vai para o projeto/branch da conversa, sem precisar clicar em \"Auditar\". " +
                "Os créditos são os que a fonte mostra logo depois de cada turno."
            else "Para medir quanto o Copilot gasta numa tarefa, clique em \"● Auditar\" na barra de status, trabalhe normalmente e clique no cronômetro para finalizar.",
            "Abrir painel" to { Commands.openDashboard(p) },
            *(if (auto) arrayOf("Usar modo manual" to { Commands.switchMode(p) }) else emptyArray()),
        )
    }
}
