package com.pedrohenriquea.copilottracker

import com.intellij.openapi.application.ApplicationInfo
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.PersistentEntityStores
import jetbrains.exodus.env.EnvironmentConfig
import jetbrains.exodus.env.Environments
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Turnos do Copilot Chat para JetBrains, lidos do banco que o plugin Copilot
 * grava por IDE: <github-copilot>/<ide>/chat-sessions/<id>/00000000000.xd (Xodus).
 * Formato interno e não documentado. Diferente do VS Code, ele não grava
 * créditos nem tokens por pedido: só horário, conversa, projeto e modelo
 * escolhido. O texto das conversas nunca é lido para o log nem guardado.
 */

/** Um turno (pergunta + resposta) como aparece no banco. */
data class ChatTurn(
    val id: String, val t: Long, val session: String, val title: String,
    val project: String?, val model: String, val mode: String,
)

/** Pedido gravado, com o título da conversa, para o detalhe das auditorias no painel. */
data class ChatRequestView(
    val id: String, val t: Long, val ms: Long?, val model: String, val chosen: String?, val mode: String,
    val credits: Double, val promptTokens: Long?, val outputTokens: Long?, val title: String,
)

/** Pastas do banco e o modo do Copilot que cada uma guarda. */
private val KINDS = linkedMapOf("chat-sessions" to "chat", "chat-agent-sessions" to "agent", "chat-edit-sessions" to "edit")

/** Escopo de XdSelectedModel usado em cada modo. */
private val MODEL_SCOPE = mapOf("chat" to "chat-panel", "agent" to "agent-panel", "edit" to "edit-panel")

/** Pasta das conversas desta IDE: o código do produto em minúsculas (iu, ic, py, ws, ...). */
fun chatRoot(): Path = copilotConfigDir().resolve(ApplicationInfo.getInstance().build.productCode.lowercase())

/** Títulos das conversas já lidos, por "pasta/conversa". */
private val titles = ConcurrentHashMap<String, String>()

/**
 * Lê um banco do Copilot. O plugin mantém o banco aberto e travado, então a
 * leitura é feita numa cópia dos arquivos, apagada em seguida.
 */
fun readTurns(dbDir: Path, mode: String, scratch: Path): List<ChatTurn> {
    val copy = scratch.resolve("xd-" + UUID.randomUUID())
    Files.createDirectories(copy)
    try {
        Files.list(dbDir).use { s -> s.toList() }.filter { it.fileName.toString().endsWith(".xd") }
            .forEach { Files.copy(it, copy.resolve(it.fileName)) }
        val loader = Thread.currentThread().contextClassLoader
        Thread.currentThread().contextClassLoader = ChatWatcher::class.java.classLoader
        try {
            val env = Environments.newInstance(
                copy.toFile(),
                EnvironmentConfig().setEnvCloseForcedly(true).setGcEnabled(false).setLogCacheShared(false),
            )
            val store = PersistentEntityStores.newInstance(env, "copilot-chat")
            try {
                return store.computeInReadonlyTransaction { txn ->
                    val types = txn.entityTypes.toSet()
                    val models = HashMap<String, String>()
                    if ("XdSelectedModel" in types) {
                        for (e in txn.getAll("XdSelectedModel")) {
                            val scope = e.prop("scope") ?: continue
                            models[scope] = e.prop("modelName") ?: continue
                        }
                    }
                    val sessions = HashMap<String, Pair<String, String?>>()
                    if ("XdChatSession" in types) {
                        for (e in txn.getAll("XdChatSession")) {
                            val id = e.prop("id") ?: continue
                            sessions[id] = (e.prop("name") ?: "(conversa sem título)") to e.prop("projectName")
                        }
                    }
                    val out = ArrayList<ChatTurn>()
                    if ("XdTurn" in types) {
                        for (e in txn.getAll("XdTurn")) {
                            val id = e.prop("id") ?: continue
                            val t = (e.getProperty("createdAt") as? Number)?.toLong() ?: continue
                            val session = e.prop("sessionId") ?: ""
                            val (title, project) = sessions[session] ?: ("(conversa sem título)" to null)
                            val model = models[MODEL_SCOPE[mode]] ?: models.values.firstOrNull() ?: "(desconhecido)"
                            out += ChatTurn(id, t, session, title, project, model, mode)
                        }
                    }
                    out
                }
            } finally {
                store.close()
                if (env.isOpen) env.close()
            }
        } finally {
            Thread.currentThread().contextClassLoader = loader
        }
    } finally {
        copy.toFile().deleteRecursively()
    }
}

private fun Entity.prop(name: String): String? = (getProperty(name) as? String)?.trim()?.ifEmpty { null }

private const val SCAN_MS = 5_000L

/** Ao abrir a IDE, turnos mais antigos que isto são histórico e não são gravados. */
private const val STARTUP_WINDOW_MS = 15 * 60_000L

/**
 * Observa o banco de conversas do Copilot desta IDE. Quando um turno novo
 * aparece, grava na hora o projeto e a branch da conversa em
 * requests-AAAA-MM.jsonl, sem créditos: o poller divide entre os turnos o
 * quanto a fonte cresceu na leitura seguinte. Erros vão para chat-error.json,
 * e o poller fica só com o total da fonte enquanto eles forem recentes.
 */
class ChatWatcher(
    private val store: Store,
    /** Projeto e branch de uma conversa, pelo nome do projeto gravado pelo Copilot. */
    private val where: (projectName: String?) -> BranchContext,
    /** Chamado quando há turnos novos gravados (o poller lê a fonte em seguida). */
    private val onTurns: () -> Unit,
) {
    private val started = System.currentTimeMillis()
    private val recorded = HashSet<String>()
    private val stamps = HashMap<Path, Long>()
    private var lastError = ""
    private val scratch: Path = store.dir.resolve("cache")
    val root: Path = chatRoot()

    fun start() {
        try {
            for (l in store.readRequests(daysAgo(40))) recorded += l.id
        } catch (e: Exception) {
            fail("Falha ao ler os pedidos já gravados: ${e.message}")
        }
        // Cópias que sobraram de uma leitura interrompida.
        scratch.toFile().deleteRecursively()
        TrackerLog.info("Lendo turnos do Copilot Chat em $root")
    }

    val intervalMs: Long get() = SCAN_MS

    @Synchronized
    fun scan() {
        val now = System.currentTimeMillis()
        try {
            var added = 0
            for ((kind, mode) in KINDS) {
                val dir = root.resolve(kind)
                if (!Files.isDirectory(dir)) continue
                for (db in Files.list(dir).use { s -> s.toList() }) {
                    if (!Files.isDirectory(db)) continue
                    val files = Files.list(db).use { s -> s.toList() }.filter { it.fileName.toString().endsWith(".xd") }
                    if (files.isEmpty()) continue
                    val mtime = files.maxOf { Files.getLastModifiedTime(it).toMillis() }
                    val stamp = mtime * 31 + files.sumOf { Files.size(it) }
                    val firstLook = db !in stamps
                    if (stamps[db] == stamp) continue
                    stamps[db] = stamp
                    // Banco sem alteração desde bem antes de abrir a IDE: só histórico.
                    if (firstLook && mtime < started - STARTUP_WINDOW_MS) continue
                    val w = "$kind/${db.fileName}"
                    for (turn in readTurns(db, mode, scratch)) {
                        titles["$w/${turn.session}"] = turn.title
                        if (track(turn, w, now)) added++
                    }
                }
            }
            if (added > 0) onTurns()
        } catch (e: Exception) {
            fail("Falha ao ler as conversas do Copilot Chat: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun track(turn: ChatTurn, w: String, now: Long): Boolean {
        if (!recorded.add(turn.id)) return false
        if (turn.t < started - STARTUP_WINDOW_MS) return false
        val ctx = where(turn.project)
        val line = RequestLine(
            id = turn.id, t = turn.t, at = now, d = localDate(turn.t), r = ctx.repo, b = ctx.branch,
            m = turn.model, mode = turn.mode, c = 0.0, s = turn.session, w = w,
        )
        store.appendRequest(line)
        TrackerLog.info("Pedido do chat: ${line.r} / ${line.b} · ${line.m} (${line.mode}); créditos na próxima leitura da fonte")
        return true
    }

    private fun fail(message: String) {
        try {
            store.writeChatError(message)
        } catch (_: Exception) {
        }
        if (message != lastError) TrackerLog.error(message)
        lastError = message
    }
}

/** Título de uma conversa: do cache da leitura ou, se não houver, relendo o banco. */
private fun titleOf(store: Store, w: String, session: String): String {
    // Banco do agente (Copilot 1.20+): título lido na conciliação; o banco pode estar travado agora.
    if (w.startsWith(NITRITE_W)) return agentTitles["$w/$session"] ?: "(conversa do agente)"
    titles["$w/$session"]?.let { return it }
    val db = chatRoot().resolve(w)
    if (!Files.isDirectory(db)) return "(conversa apagada)"
    return try {
        val mode = KINDS[w.substringBefore('/')] ?: "chat"
        for (t in readTurns(db, mode, store.dir.resolve("cache"))) titles["$w/${t.session}"] = t.title
        titles.getOrPut("$w/$session") { "(conversa apagada)" }
    } catch (_: Exception) {
        "(conversa sem título)"
    }
}

/**
 * Pedidos gravados a partir de uma data local, em ordem de horário. Os créditos
 * de cada um são os que o poller atribuiu a ele (linhas de crédito com q).
 */
fun chatRequests(store: Store, fromDate: String? = null): List<ChatRequestView> {
    val credits = HashMap<String, Double>()
    for (c in store.readCredits(fromDate)) {
        // Inclui os ajustes: ao descartar uma auditoria, o pedido ganha uma linha negativa e uma cópia fora dela.
        val q = c.q ?: continue
        credits[q] = (credits[q] ?: 0.0) + c.c
    }
    val seen = HashSet<String>()
    val out = ArrayList<ChatRequestView>()
    for (l in store.readRequests(fromDate)) {
        if (!seen.add(l.id)) continue
        val title = if (l.id.startsWith(PROV_PREFIX)) "(agente em uso: créditos estimados até o projeto fechar)" else titleOf(store, l.w, l.s)
        out += ChatRequestView(l.id, l.t, l.ms, l.m, l.chosen, l.mode, round4((credits[l.id] ?: 0.0) + l.c), l.pt, l.ot, title)
    }
    return out.sortedBy { it.t }
}
