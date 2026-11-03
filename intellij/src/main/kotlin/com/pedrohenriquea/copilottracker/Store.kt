package com.pedrohenriquea.copilottracker

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/** Data local (fuso do usuário), usada nos relatórios. */
fun localDate(t: Long = System.currentTimeMillis()): String =
    Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()).toLocalDate().toString()

/** Data UTC, usada nas consultas de billing do GitHub. */
fun utcDate(t: Long = System.currentTimeMillis()): String =
    Instant.ofEpochMilli(t).atZone(ZoneOffset.UTC).toLocalDate().toString()

/** Data local de `days` dias antes de agora. */
fun daysAgo(days: Long): String = LocalDate.now().minusDays(days).toString()

/** Tempo ativo numa branch: t = momento do registro, s = segundos ativos. */
data class ActivityLine(val t: Long, val d: String, val r: String, val b: String, val s: Double)

/**
 * pedido = créditos de um pedido do Copilot Chat, na branch do projeto onde foi feito (modo automático).
 * externo = o que a fonte registrou além dos pedidos do chat (CLI, github.com, outra IDE).
 * manual = dentro de uma auditoria iniciada pelo usuário.
 * nao-rastreado = fora de auditoria (modo manual).
 * ajuste = correção negativa porque a fonte reprocessou e o total diminuiu.
 */
object Kind {
    const val PEDIDO = "pedido"
    const val EXTERNO = "externo"
    const val MANUAL = "manual"
    const val NAO_RASTREADO = "nao-rastreado"
    const val AJUSTE = "ajuste"
}

/** Modelo das linhas sem detalhamento por modelo. */
const val UNKNOWN_MODEL = "(sem detalhe)"

/**
 * Créditos atribuídos a uma branch: c = créditos, a = valor em US$, m = modelo,
 * s = id da auditoria manual, q = id do pedido do chat.
 */
data class CreditLine(
    val t: Long, val d: String, var r: String, var b: String, val c: Double, val a: Double,
    var k: String, val m: String? = null, var s: String? = null, val q: String? = null,
)

/**
 * Pedido do Copilot Chat (um turno da conversa), gravado quando aparece.
 * t = início, at = quando foi gravado, r/b = branch do projeto da conversa no
 * início, c = créditos conhecidos na hora (no JetBrains, sempre 0: os créditos
 * ficam nas linhas de crédito), s = id da conversa, w = pasta da conversa.
 * e = turno exato, lido do banco do Copilot 1.20+ (créditos e tokens reais);
 * ausente = turno detectado ao vivo, com créditos estimados pela fonte.
 * Ids "prov:..." são atividade do agente vista ao vivo, trocada pelos turnos
 * exatos quando o banco do projeto libera.
 */
data class RequestLine(
    val id: String, val t: Long, val at: Long, val d: String, val r: String, val b: String,
    val m: String, val chosen: String? = null, val mode: String, val c: Double,
    val pt: Long? = null, val ot: Long? = null, val ms: Long? = null, val s: String, val w: String,
    val e: Boolean? = null,
)

/** Auditoria manual em andamento. Vale para todos os projetos abertos; só uma por vez. */
data class Audit(
    val id: String, val r: String, val b: String, val label: String? = null, val start: Long,
    /** Preenchido ao finalizar; com atraso da API, o consumo ainda entra até end + lag. */
    val end: Long? = null, val reason: String? = null, val credits: Double, val amount: Double,
)

/** Resumo de uma auditoria encerrada, gravado em sessions-AAAA-MM.jsonl. */
data class SessionLine(
    val id: String, val d: String, val r: String, val b: String, val label: String? = null,
    val start: Long, val end: Long, val reason: String, val c: Double, val a: Double,
)

data class Totals(var credits: Double = 0.0, var amount: Double = 0.0)

/**
 * date = período da leitura: dia UTC (API de billing) ou data de reset do ciclo (sessão do Copilot).
 * source = endpoint + usuário que gerou a leitura; trocar a fonte invalida o delta.
 */
data class Snapshot(
    val date: String, val credits: Double, val amount: Double, val t: Long,
    val source: String? = null, val models: Map<String, Totals>? = null,
)

data class Lease(val owner: String, val until: Long)
data class LastError(val message: String, val at: Long)

data class State(
    val snapshot: Snapshot? = null,
    val lastPoll: Long? = null,
    val lease: Lease? = null,
    /** Último erro da consulta, para as IDEs que não seguram o lease também o exibirem. */
    val lastError: LastError? = null,
    val audit: Audit? = null,
    /** Créditos de pedidos do chat já atribuídos que a fonte ainda não mostrou (atraso da API). */
    val chatPending: Double? = null,
    /** Turnos exatos do banco do Copilot 1.20+ só contam a partir daqui (antes disso, é histórico). */
    val nitriteSince: Long? = null,
)

data class ChatError(val at: Long, val message: String)

/**
 * Armazena tudo em arquivos append-only por mês, numa pasta compartilhada por
 * todas as IDEs JetBrains. Linhas pequenas acrescentadas no fim evitam que
 * IDEs diferentes sobrescrevam dados umas das outras.
 */
class Store(val dir: Path) {
    init {
        Files.createDirectories(dir)
    }

    private fun file(kind: String, month: String): Path = dir.resolve("$kind-$month.jsonl")

    private fun append(kind: String, d: String, line: Any) {
        Files.writeString(
            file(kind, d.take(7)), gson.toJson(line) + "\n", StandardCharsets.UTF_8,
            StandardOpenOption.CREATE, StandardOpenOption.APPEND,
        )
    }

    fun appendActivity(l: ActivityLine) = append("activity", l.d, l)
    fun appendSession(l: SessionLine) = append("sessions", l.d, l)
    fun appendRequest(l: RequestLine) = append("requests", l.d, l)
    fun appendCredit(l: CreditLine) = append("credits", l.d, l)

    /** Último erro do leitor de conversas. Enquanto recente, a rodada fica sem detalhe por pedido. */
    fun writeChatError(message: String) {
        Files.writeString(dir.resolve("chat-error.json"), gson.toJson(ChatError(System.currentTimeMillis(), message)))
    }

    fun readChatError(): ChatError? = try {
        gson.fromJson(Files.readString(dir.resolve("chat-error.json")), ChatError::class.java)
    } catch (_: Exception) {
        null
    }

    /** Pedidos do chat gravados em (fromT, toT], sem repetir os já contados. */
    fun newRequests(fromT: Long, toT: Long): List<RequestLine> {
        val since = if (fromT > 0) localDate(fromT - 2 * DAY_MS) else null
        val seen = HashSet<String>()
        val out = ArrayList<RequestLine>()
        for (q in readRequests(since).sortedBy { it.at }) {
            if (q.at > toT || !seen.add(q.id)) continue
            if (q.at > fromT) out.add(q)
        }
        return out
    }

    /**
     * Última branch com tempo ativo em qualquer IDE, até o momento `toT`.
     * Procura no mês de `toT` e, se vazio, no anterior.
     */
    fun latestActivity(toT: Long): ActivityLine? {
        val d = Instant.ofEpochMilli(toT).atZone(ZoneId.systemDefault()).toLocalDate()
        for (m in listOf(d.toString().take(7), d.minusMonths(1).toString().take(7))) {
            val best = readFile(file("activity", m), ActivityLine::class.java).filter { it.t <= toT }.maxByOrNull { it.t }
            if (best != null) return best
        }
        return null
    }

    fun readCredits(fromDate: String? = null) = readAll("credits", fromDate, CreditLine::class.java) { it.d }
    fun readRequests(fromDate: String? = null) = readAll("requests", fromDate, RequestLine::class.java) { it.d }
    fun readSessions(fromDate: String? = null) = readAll("sessions", fromDate, SessionLine::class.java) { it.d }

    /** Lê todos os meses de um tipo, opcionalmente só a partir de uma data local. */
    private fun <T> readAll(kind: String, fromDate: String?, type: Class<T>, date: (T) -> String): List<T> {
        val prefix = "$kind-"
        val fromMonth = fromDate?.take(7)
        val out = ArrayList<T>()
        val files = Files.list(dir).use { s -> s.toList() }
        for (f in files) {
            val name = f.fileName.toString()
            if (!name.startsWith(prefix) || !name.endsWith(".jsonl")) continue
            val month = name.substring(prefix.length, prefix.length + 7)
            if (fromMonth != null && month < fromMonth) continue
            for (l in readFile(f, type)) if (fromDate == null || date(l) >= fromDate) out.add(l)
        }
        return out
    }

    private fun <T> readFile(file: Path, type: Class<T>): List<T> {
        if (!Files.exists(file)) return emptyList()
        val out = ArrayList<T>()
        for (line in Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.isBlank()) continue
            // Linha corrompida (gravação interrompida): ignora.
            try {
                gson.fromJson(line, type)?.let(out::add)
            } catch (_: Exception) {
            }
        }
        return out
    }

    fun readState(): State = try {
        gson.fromJson(Files.readString(dir.resolve("state.json")), State::class.java) ?: State()
    } catch (_: Exception) {
        State()
    }

    fun writeState(s: State) {
        val target = dir.resolve("state.json")
        val tmp = dir.resolve("state.json.${ProcessHandle.current().pid()}.tmp")
        Files.writeString(tmp, prettyGson.toJson(s))
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        const val DAY_MS = 86_400_000L
        val gson: Gson = Gson()
        private val prettyGson: Gson = GsonBuilder().setPrettyPrinting().create()
    }
}

fun round4(n: Double): Double = Math.round(n * 10_000) / 10_000.0
