package com.pedrohenriquea.copilottracker

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project

/** Ação do menu Tools › Copilot Tracker que chama um comando. */
abstract class TrackerAction(private val command: (Project?) -> Unit) : AnAction(), DumbAware {
    override fun actionPerformed(e: AnActionEvent) = command(e.project)
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}

/** Visível só com (ou sem) auditoria em andamento, como os comandos da paleta no VS Code. */
abstract class AuditAction(private val whenAuditing: Boolean, command: (Project?) -> Unit) : TrackerAction(command) {
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = (TrackerService.get().auditCache != null) == whenAuditing
    }
}

class StartAuditAction : AuditAction(false, Commands::startAudit)
class StopAuditAction : AuditAction(true, { Commands.stopAudit(it) })
class DiscardAuditAction : AuditAction(true, Commands::discardAudit)
class ToggleAuditAction : TrackerAction(Commands::toggleAudit)
class SwitchModeAction : TrackerAction(Commands::switchMode)
class UseSessionAction : TrackerAction({ Commands.useSession(it) })
class ConfigureAction : TrackerAction(Commands::configure)
class TestConnectionAction : TrackerAction(Commands::testConnection)
class VerifyChatAction : TrackerAction(Commands::verifyChat)
class ShowLogsAction : TrackerAction(Commands::showLogs)
class DiagnoseSessionAction : TrackerAction(Commands::diagnoseSession)
class SetTokenAction : TrackerAction(Commands::setToken)
class ClearTokenAction : TrackerAction(Commands::clearToken)
class OpenDashboardAction : TrackerAction(Commands::openDashboard)
class PollNowAction : TrackerAction(Commands::pollNow)
class ExportCsvAction : TrackerAction(Commands::exportCsv)
class OpenDataFolderAction : TrackerAction({ Commands.openDataFolder() })
