package com.pedrohenriquea.copilottracker

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Uma auditoria manual (encerrada ou em andamento) ou uma sessão automática:
 * pedidos seguidos na mesma branch, sem pausa maior que autoGapMinutes.
 * Os nomes dos campos são os do painel (JSON).
 */
data class AuditRow(
    val id: String,
    /** "manual" ou "auto". */
    val kind: String,
    val label: String?,
    val repo: String,
    val branch: String,
    val date: String,
    val start: Long,
    /** Ausente na auditoria manual em andamento; na sessão automática, fim do último pedido. */
    var end: Long?,
    val reason: String? = null,
    var credits: Double,
    var amount: Double,
    var models: MutableMap<String, Totals>,
    /** Auditoria manual em andamento ou sessão automática ainda dentro da pausa. */
    var open: Boolean,
    /** Pedidos do chat da linha, para o detalhe no painel. */
    val reqIds: MutableList<String>,
    var promptTokens: Long = 0,
    var outputTokens: Long = 0,
)

data class ReportOptions(
    val mode: Mode,
    /** Pausa, em ms, que encerra uma sessão automática. */
    val gapMs: Long,
    /** Regex que tira o nome da tarefa do nome da branch. */
    val labelPattern: String? = null,
    val fromDate: String? = null,
    val now: Long? = null,
)

fun reportOptions(fromDate: String? = null): ReportOptions {
    val cfg = readConfig()
    return ReportOptions(cfg.mode, cfg.autoGapMinutes * 60_000L, cfg.autoLabelPattern, fromDate)
}

private fun clean(byModel: Map<String, Totals>?): MutableMap<String, Totals> =
    (byModel ?: emptyMap()).filterValues { Math.abs(it.credits) > 1e-9 }.toMutableMap()

private fun addModel(byModel: MutableMap<String, Totals>, m: String?, c: Double, a: Double) {
    val t = byModel.getOrPut(m ?: UNKNOWN_MODEL) { Totals() }
    t.credits += c
    t.amount += a
}

/** Pedidos gravados por id. */
private fun requestsById(store: Store, fromDate: String?): Map<String, RequestLine> {
    val out = LinkedHashMap<String, RequestLine>()
    for (q in store.readRequests(fromDate)) out.putIfAbsent(q.id, q)
    return out
}

private fun withTokens(row: AuditRow, reqs: Map<String, RequestLine>): AuditRow {
    for (id in row.reqIds) {
        val q = reqs[id]
        row.promptTokens += q?.pt ?: 0
        row.outputTokens += q?.ot ?: 0
    }
    return row
}

/** Nome da tarefa tirado da branch (ex.: feature/PROJ-123-login → PROJ-123). */
fun labelFromBranch(branch: String, pattern: String?): String? {
    if (pattern.isNullOrEmpty()) return null
    return try {
        Regex(pattern).find(branch)?.value
    } catch (_: Exception) {
        null
    }
}

/**
 * Auditorias manuais e sessões automáticas a partir de uma data local, mais
 * recentes primeiro. O detalhe por modelo vem das linhas de crédito; os
 * pedidos ainda não lidos na fonte entram na hora, com 0 crédito até a leitura.
 */
fun auditRows(store: Store, open: Audit?, opts: ReportOptions): List<AuditRow> {
    val fromDate = opts.fromDate
    val now = opts.now ?: System.currentTimeMillis()
    // Pedidos de até 2 dias antes, para sessões e auditorias que começaram antes do corte.
    val reqFrom = fromDate?.let { LocalDate.parse(it).minusDays(2).toString() }
    val reqs = requestsById(store, reqFrom)
    val credits = store.readCredits(reqFrom)

    val net = netByRequest(credits)
    val models = HashMap<String, MutableMap<String, Totals>>()
    val ids = HashMap<String, LinkedHashSet<String>>()
    for (c in credits) {
        val s = c.s ?: continue
        addModel(models.getOrPut(s) { LinkedHashMap() }, c.m, c.c, c.a)
        // Pedido que saiu da auditoria (descartada) ou estimativa trocada pelo turno exato: saldo zero, não entra na lista.
        if (c.q != null && c.c > 0 && (net[c.q] ?: 0.0) > 1e-9) ids.getOrPut(s) { LinkedHashSet() }.add(c.q)
    }
    val rows = ArrayList<AuditRow>()
    for (s in store.readSessions(fromDate)) {
        // Com linhas gravadas, o total vem delas: inclui as correções feitas depois do fim (turnos exatos do agente).
        val byModel = models[s.id]
        val credits0 = byModel?.values?.sumOf { it.credits }?.let(::round4) ?: s.c
        val amount0 = byModel?.values?.sumOf { it.amount }?.let(::round4) ?: s.a
        rows += withTokens(
            AuditRow(
                s.id, "manual", s.label, s.r, s.b, s.d, s.start, s.end, s.reason, credits0, amount0,
                clean(byModel), false, ids[s.id]?.toMutableList() ?: ArrayList(),
            ),
            reqs,
        )
    }
    if (open != null && (fromDate == null || localDate(open.start) >= fromDate)) {
        val live = liveAuditRequests(store, open, opts.mode)
        val byModel = models[open.id] ?: LinkedHashMap()
        for (q in live) addModel(byModel, q.m, q.c, q.c * CREDIT_USD)
        rows += withTokens(
            AuditRow(
                open.id, "manual", open.label, open.r, open.b, localDate(open.start), open.start, open.end, null,
                open.credits, open.amount, clean(byModel), true,
                ((ids[open.id] ?: emptySet()) + live.filter { it.id !in net }.map { it.id }).distinct().toMutableList(),
            ),
            reqs,
        )
    }
    rows += autoSessions(store, open, credits, net, reqs, opts, now).filter { fromDate == null || it.date >= fromDate }
    return rows.sortedByDescending { it.start }
}

/** Saldo de créditos de cada pedido somando todas as linhas (inclui anulações e correções). */
private fun netByRequest(credits: List<CreditLine>): Map<String, Double> {
    val out = HashMap<String, Double>()
    for (c in credits) c.q?.let { out[it] = (out[it] ?: 0.0) + c.c }
    return out
}

/** Um pedido na branch dele, já gravado como crédito ou ainda esperando a leitura da fonte. */
private data class Item(val t: Long, val end: Long, val r: String, val b: String, val c: Double, val a: Double, val m: String?, val q: String?)

/**
 * Sessões automáticas: pedidos (linhas "pedido" fora de auditoria) agrupados
 * por projeto/branch, cortados quando a pausa entre eles passa de gapMs.
 */
private fun autoSessions(
    store: Store, open: Audit?, credits: List<CreditLine>, net: Map<String, Double>, reqs: Map<String, RequestLine>,
    opts: ReportOptions, now: Long,
): List<AuditRow> {
    val items = ArrayList<Item>()
    fun endOf(q: RequestLine?, t: Long) = t + (q?.ms ?: 0)
    for (c in credits) {
        if (c.k != Kind.PEDIDO || c.s != null) continue
        items += Item(c.t, endOf(c.q?.let(reqs::get), c.t), c.r, c.b, c.c, c.a, c.m, c.q)
    }
    // No automático, pedidos ainda não lidos na fonte já aparecem na sessão (fora da auditoria aberta).
    // Pedido com qualquer linha de crédito (inclusive estimativa já anulada) não entra de novo.
    if (opts.mode == Mode.AUTO) {
        val inAudit = open?.let { a -> liveAuditRequests(store, a, Mode.AUTO).map { it.id }.toSet() } ?: emptySet()
        for (q in store.newRequests(store.readState().lastPoll ?: 0, now)) {
            if (q.id in net || q.id in inAudit) continue
            items += Item(q.t, endOf(q, q.t), q.r, q.b, q.c, q.c * CREDIT_USD, q.m, q.id)
        }
    }

    val rows = ArrayList<AuditRow>()
    for (list in items.groupBy { "${it.r}\u0000${it.b}" }.values) {
        var cur: AuditRow? = null
        for (it in list.sortedBy { it.t }) {
            if (cur == null || it.t - cur.end!! > opts.gapMs) {
                cur = AuditRow(
                    "auto:${it.t}:${it.r}/${it.b}", "auto", labelFromBranch(it.b, opts.labelPattern), it.r, it.b,
                    localDate(it.t), it.t, it.end, null, 0.0, 0.0, LinkedHashMap(), false, ArrayList(),
                )
                rows += cur
            }
            cur.end = maxOf(cur.end!!, it.end)
            cur.credits += it.c
            cur.amount += it.a
            addModel(cur.models, it.m, it.c, it.a)
            // Pedido ainda sem leitura tem 0 crédito e entra; o mesmo pedido pode ter várias linhas (créditos que chegaram depois).
            if (it.q != null && it.c >= 0 && (it.q !in net || net.getValue(it.q) > 1e-9) && it.q !in cur.reqIds) cur.reqIds += it.q
        }
    }
    for (r in rows) {
        r.open = now - r.end!! <= opts.gapMs
        r.models = clean(r.models)
        r.credits = round4(r.credits)
        withTokens(r, reqs)
    }
    // Sessão só com compensações que se anulam não interessa.
    return rows.filter { Math.abs(it.credits) > 1e-9 || it.reqIds.isNotEmpty() }
}

/** Sessão automática em andamento numa branch, se houver. */
fun openAutoSession(rows: List<AuditRow>, repo: String, branch: String): AuditRow? =
    rows.firstOrNull { it.kind == "auto" && it.open && it.repo == repo && it.branch == branch }

/** Créditos sem branch por data local: fora de auditoria, fora da IDE e ajustes. */
fun outsideByDate(store: Store, fromDate: String? = null): Map<String, Double> {
    val out = LinkedHashMap<String, Double>()
    for (c in store.readCredits(fromDate)) {
        if (c.s == null && c.k != Kind.PEDIDO) out[c.d] = (out[c.d] ?: 0.0) + c.c
    }
    return out
}

fun toCsv(rows: List<AuditRow>): String {
    fun esc(v: String) = if (Regex("[\",;\n]").containsMatchIn(v)) "\"${v.replace("\"", "\"\"")}\"" else v
    val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    fun iso(t: Long) = Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()).format(fmt)
    fun f(n: Double, d: Int) = String.format(Locale.ROOT, "%.${d}f", n)
    val lines = mutableListOf("data,tipo,auditoria,projeto,branch,inicio,fim,minutos,pedidos,tokens_entrada,tokens_saida,creditos,valor_usd,encerramento,creditos_por_modelo")
    for (r in rows) {
        val models = r.models.entries.sortedByDescending { it.value.credits }.joinToString("; ") { "${it.key}=${f(it.value.credits, 2)}" }
        val ending = if (r.kind == "auto") (if (r.open) "em andamento" else "pausa") else if (r.open) "em andamento" else r.reason ?: "manual"
        lines += listOf(
            r.date, if (r.kind == "auto") "automatica" else "manual", esc(r.label ?: ""), esc(r.repo), esc(r.branch), iso(r.start),
            r.end?.let(::iso) ?: "", f(((r.end ?: System.currentTimeMillis()) - r.start) / 60_000.0, 1), r.reqIds.size.toString(),
            r.promptTokens.toString(), r.outputTokens.toString(), f(r.credits, 2), f(r.amount, 4), ending, esc(models),
        ).joinToString(",")
    }
    return lines.joinToString("\n") + "\n"
}
