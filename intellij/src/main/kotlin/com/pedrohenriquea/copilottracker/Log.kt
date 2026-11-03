package com.pedrohenriquea.copilottracker

import com.intellij.openapi.diagnostic.Logger
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Log do plugin: vai para o idea.log e para tracker.log na pasta de dados,
 * que o comando "Mostrar logs" abre no editor (como o painel Output do VS Code).
 */
object TrackerLog {
    private val idea = Logger.getInstance("CopilotBranchTracker")
    private val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
    private const val MAX_BYTES = 2_000_000L

    @Volatile
    var file: Path? = null

    fun info(message: String) = write("info", message).also { idea.info(message) }
    fun warn(message: String) = write("warning", message).also { idea.warn(message) }
    fun debug(message: String) = write("debug", message).also { idea.debug(message) }
    fun error(message: String, err: Throwable? = null) {
        write("error", if (err != null) "$message: ${err.stackTraceToString().take(4000)}" else message)
        // warn em vez de error: error no idea.log abre o aviso de "erro de plugin" para o usuário.
        idea.warn(message, err)
    }

    @Synchronized
    private fun write(level: String, message: String) {
        val f = file ?: return
        try {
            if (Files.exists(f) && Files.size(f) > MAX_BYTES) {
                Files.move(f, f.resolveSibling("tracker.old.log"), StandardCopyOption.REPLACE_EXISTING)
            }
            Files.writeString(
                f, "${LocalDateTime.now().format(fmt)} [$level] $message\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND,
            )
        } catch (_: Exception) {
            // Sem acesso à pasta de dados: fica só no idea.log.
        }
    }
}
