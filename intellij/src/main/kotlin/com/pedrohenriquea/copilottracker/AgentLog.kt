package com.pedrohenriquea.copilottracker

import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import com.intellij.openapi.project.Project
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Copilot para JetBrains 1.20+: as conversas do modo Agent ficam em
 * <github-copilot>/<ide>/chat-agent-sessions/<pasta do projeto>/copilot-agent-sessions-nitrite.db
 * (Nitrite sobre H2 MVStore). Cada sessão traz, em turnCreditsJson, os créditos,
 * tokens, modelo que respondeu e horário de cada turno. A pasta do projeto está
 * no .idea/workspace.xml dele (componente CopilotPersistence).
 *
 * Enquanto o projeto está aberto o Copilot trava o arquivo, inclusive para
 * leitura. Por isso: ao vivo, cada alteração do arquivo vira um turno
 * provisório ("prov:..."), com créditos estimados pela fonte; quando o arquivo
 * libera, os provisórios são trocados pelos turnos exatos (Poller.reconcile).
 */

const val PROV_PREFIX = "prov:"
const val NITRITE_FILE = "copilot-agent-sessions-nitrite.db"
const val NITRITE_W = "nitrite/"
/** Modelo dos turnos provisórios, até o banco liberar. */
const val ESTIMATED_MODEL = "agente (estimado)"
private const val SESSION_MAP = "com.github.copilot.agent.session.persistence.nitrite.entity.NtAgentSession"

/** Um turno do agente com os números gravados pelo Copilot. */
data class AgentTurn(
    val id: String, val session: String, val title: String, val chosen: String?, val model: String,
    val t: Long, val end: Long, val ms: Long?, val credits: Double, val pt: Long?, val ot: Long?,
)

object NitriteReader {
    /** H2 MVStore vem do plugin Copilot (dependência opcional): sem ele, não há o que ler. */
    val available: Boolean by lazy {
        try {
            Class.forName("org.h2.mvstore.MVStore", false, NitriteReader::class.java.classLoader)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Lê os turnos de um banco (uma cópia: o original pode estar travado). */
    fun read(file: Path): List<AgentTurn> {
        val mvClass = org.h2.mvstore.MVStore::class.java
        val thread = Thread.currentThread()
        val loader = thread.contextClassLoader
        // Os documentos são objetos do Nitrite serializados: a desserialização usa o carregador do Copilot.
        thread.contextClassLoader = mvClass.classLoader
        try {
            val store = org.h2.mvstore.MVStore.Builder().fileName(file.toString()).readOnly().open()
            try {
                if (!store.hasMap(SESSION_MAP)) return emptyList()
                val map = store.openMap<Any, Any>(SESSION_MAP)
                return map.values.flatMap { v -> (v as? Map<*, *>)?.let(::parseSession) ?: emptyList() }
            } finally {
                store.close()
            }
        } finally {
            thread.contextClassLoader = loader
        }
    }

    /** Turnos de uma sessão (documento NtAgentSession). Só metadados; o texto da conversa não é lido. */
    fun parseSession(doc: Map<*, *>): List<AgentTurn> {
        val session = doc["id"]?.toString() ?: return emptyList()
        val title = ((doc["name"] as? Map<*, *>)?.get("value") ?: doc["name"])?.toString()
            ?.lineSequence()?.firstOrNull()?.trim()?.take(120)?.ifEmpty { null } ?: "(conversa sem título)"
        val chosen = doc["modelName"]?.toString()?.trim()?.ifEmpty { null }
        val json = doc["turnCreditsJson"]?.toString() ?: return emptyList()
        val root = try {
            JsonParser.parseString(json).asJsonObject
        } catch (_: Exception) {
            return emptyList()
        }
        val out = ArrayList<AgentTurn>()
        for (el in root.getAsJsonArray("responseDetails") ?: return emptyList()) {
            val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val d = o.getAsJsonObject("details") ?: continue
            val id = d.str("turnId") ?: continue
            val credits = o.num("creditsUsed") ?: continue
            val end = d.str("completedAt")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: continue
            val ms = d.num("elapsedMs")?.toLong()
            val totals = d.getAsJsonArray("modelTotals")?.mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject } ?: emptyList()
            val model = o.str("lastActualModel") ?: totals.firstNotNullOfOrNull { it.str("model") } ?: chosen ?: "(desconhecido)"
            out += AgentTurn(
                id, session, title, chosen?.takeIf { it != model }, model, end - (ms ?: 0), end, ms, credits,
                totals.sumOf { (it.num("inputTokens") ?: 0.0).toLong() }.takeIf { totals.isNotEmpty() },
                totals.sumOf { (it.num("outputTokens") ?: 0.0).toLong() }.takeIf { totals.isNotEmpty() },
            )
        }
        return out
    }
}

/** Pasta de conversas do agente que o Copilot criou para o projeto (CopilotPersistence no workspace.xml). */
fun copilotDirOf(project: Project): String? {
    if (project.isDisposed) return null
    val files = listOfNotNull(
        project.workspaceFile?.let { runCatching { it.toNioPath() }.getOrNull() },
        project.basePath?.let { Path.of(it, ".idea", "workspace.xml") },
    ).distinct()
    for (f in files) {
        val text = runCatching { Files.readString(f) }.getOrNull() ?: continue
        val block = Regex("<component name=\"CopilotPersistence\">(.*?)</component>", RegexOption.DOT_MATCHES_ALL).find(text) ?: continue
        val key = "_" + (project.basePath ?: "")
        val entries = Regex("<entry key=\"([^\"]*)\" value=\"([^\"]+)\"").findAll(block.groupValues[1]).map { it.groupValues[1] to it.groupValues[2] }.toList()
        return (entries.firstOrNull { it.first.equals(key, ignoreCase = true) } ?: entries.firstOrNull())?.second
    }
    return null
}

/** Títulos das conversas do agente já lidos, por "nitrite/<pasta>/<sessão>". */
val agentTitles = ConcurrentHashMap<String, String>()

/**
 * Observa as pastas de conversas do agente. Arquivo alterado e travado =
 * projeto em uso: grava um turno provisório na branch do projeto (uma vez a
 * cada pausa de BURST_MS). Arquivo legível = projeto fechado: lê os turnos
 * exatos e manda conciliar.
 */
class AgentWatcher(
    private val store: Store,
    /** Projeto e branch da pasta: pelo projeto aberto dono dela, ou pelo último visto. */
    private val contextOf: (dir: String, guess: Boolean) -> BranchContext?,
    private val onActivity: () -> Unit,
    private val reconcile: (dir: String, turns: List<AgentTurn>, fallback: BranchContext?) -> Unit,
) {
    private val stamps = HashMap<String, Long>()
    private val lastChange = HashMap<String, Long>()
    private val scratch: Path = store.dir.resolve("cache")
    private var lastError = ""
    val root: Path get() = chatRoot().resolve("chat-agent-sessions")

    @Synchronized
    fun scan() {
        if (!NitriteReader.available || !Files.isDirectory(root)) return
        val now = System.currentTimeMillis()
        try {
            var activity = false
            for (d in Files.list(root).use { s -> s.toList() }) {
                val file = d.resolve(NITRITE_FILE)
                if (!Files.isRegularFile(file)) continue
                val dir = d.fileName.toString()
                val stamp = Files.getLastModifiedTime(file).toMillis() * 31 + Files.size(file)
                val firstLook = dir !in stamps
                if (stamps[dir] == stamp) continue
                stamps[dir] = stamp
                val copy = tryCopy(file)
                if (copy != null) {
                    try {
                        val turns = NitriteReader.read(copy)
                        for (t in turns) agentTitles["$NITRITE_W$dir/${t.session}"] = t.title
                        reconcile(dir, turns, contextOf(dir, false))
                    } finally {
                        Files.deleteIfExists(copy)
                    }
                } else if (!firstLook && provisional(dir, now)) {
                    activity = true
                }
            }
            if (activity) onActivity()
        } catch (e: Exception) {
            val message = "Falha ao ler as conversas do agente do Copilot: ${e.message ?: e.javaClass.simpleName}"
            if (message != lastError) TrackerLog.error(message)
            lastError = message
        }
    }

    /** Projeto em uso na pasta: um turno provisório por rajada de alterações. */
    private fun provisional(dir: String, now: Long): Boolean {
        val last = lastChange[dir]
        lastChange[dir] = now
        if (last != null && now - last <= BURST_MS) return false
        val ctx = contextOf(dir, true) ?: BranchContext("(projeto desconhecido)", "-")
        store.appendRequest(
            RequestLine(
                "$PROV_PREFIX$dir:$now", now, now, localDate(now), ctx.repo, ctx.branch, ESTIMATED_MODEL,
                mode = "agent", c = 0.0, s = dir, w = "$NITRITE_W$dir",
            ),
        )
        TrackerLog.info("Agente em uso: ${ctx.repo} / ${ctx.branch}; créditos estimados até o Copilot liberar o banco do projeto")
        return true
    }

    /** Cópia do banco; null se o Copilot está com ele travado (projeto aberto). */
    private fun tryCopy(file: Path): Path? {
        Files.createDirectories(scratch)
        val copy = scratch.resolve("nitrite-" + UUID.randomUUID() + ".db")
        return try {
            Files.copy(file, copy)
            copy
        } catch (_: Exception) {
            Files.deleteIfExists(copy)
            null
        }
    }

    companion object {
        /** Alterações seguidas com pausas menores que isto são o mesmo turno. */
        const val BURST_MS = 60_000L
    }
}

/** Último projeto/branch visto em cada pasta do agente, para conciliar depois que o projeto fecha. */
class AgentDirs(private val file: Path) {
    private val type = object : TypeToken<MutableMap<String, BranchContext>>() {}.type
    private var cache: MutableMap<String, BranchContext>? = null

    @Synchronized
    fun get(dir: String): BranchContext? = load()[dir]

    @Synchronized
    fun put(dir: String, ctx: BranchContext) {
        val m = load()
        if (m[dir] == ctx) return
        m[dir] = ctx
        runCatching { Files.writeString(file, Store.gson.toJson(m)) }
    }

    private fun load(): MutableMap<String, BranchContext> = cache ?: (
        runCatching { Store.gson.fromJson<MutableMap<String, BranchContext>>(Files.readString(file), type) }.getOrNull() ?: HashMap()
        ).also { cache = it }
}
