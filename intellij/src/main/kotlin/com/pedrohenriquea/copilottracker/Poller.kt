package com.pedrohenriquea.copilottracker

import com.google.gson.JsonParser
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import java.net.URI
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Correções negativas quando a fonte reprocessa e o total diminui. */
private const val ADJUST_REPO = "(ajuste da fonte)"

/** Modo manual: todo o consumo fora de uma auditoria. */
const val OUTSIDE_AUDIT_REPO = "(fora de auditoria)"

/** Modo automático: o que a fonte mostrou sem um turno do chat correspondente (CLI, github.com, outra IDE). */
const val OUTSIDE_IDE_REPO = "(fora do IntelliJ)"

/** Preço de tabela de 1 AI credit, usado quando a fonte não informa valor. */
const val CREDIT_USD = 0.01

/**
 * Créditos que aparecem na fonte sem turno novo vão para os turnos deste
 * intervalo antes da leitura anterior: a cobrança de uma resposta longa (agente)
 * pode só aparecer depois da leitura seguinte.
 */
private const val LATE_MS = 10 * 60_000L

private const val SETUP_MESSAGE = "Conecte uma conta: \"Copilot Tracker: Usar sessão do Copilot (sem token)\" ou \"Configurar token do GitHub\"."

fun auditName(a: Audit): String = if (!a.label.isNullOrEmpty()) "${a.label} (${a.b})" else a.b

/** Token do GitHub guardado no cofre de senhas da IDE, nunca nas configurações. */
object Tokens {
    private val attrs = CredentialAttributes(generateServiceName("Copilot Branch Tracker", "githubToken"))
    fun get(): String? = PasswordSafe.instance.getPassword(attrs)?.takeIf { it.isNotEmpty() }
    fun set(token: String?) = PasswordSafe.instance.set(attrs, token?.let { Credentials("github", it) })
}

/** Uma fonte de leitura de consumo acumulado num período (dia ou ciclo). */
class UsageSource(
    /** Identifica endpoint + usuário; mudar de fonte invalida o delta. */
    val id: String,
    val user: String,
    /** Como o período aparece para o usuário ("hoje", "no ciclo atual"). */
    val periodLabel: String,
    val current: () -> Pair<String, DailyTotal>,
    /** Relê um período anterior, se a fonte permitir. */
    val past: ((String) -> DailyTotal)? = null,
)

sealed class PollStatus {
    object Ok : PollStatus()
    data class NeedsSetup(val message: String) : PollStatus()
    data class Error(val message: String, val at: Long) : PollStatus()
}

/** Avisos que o poller pede para a interface mostrar. */
interface PollerUi {
    /** Sem conta configurada: oferece usar o login do Copilot. */
    fun offerSession()
    fun notifyError(message: String, tokenProblem: Boolean)
}

data class TestResult(val source: String, val user: String, val total: DailyTotal, val period: String)

/**
 * A cada N minutos (2 durante uma auditoria, e logo depois de turnos novos do
 * chat): lê o total de AI credits na fonte e calcula quanto cresceu desde a
 * última leitura.
 *
 * Modo automático: o crescimento é dividido entre os turnos do Copilot Chat
 * gravados desde a leitura anterior, cada um na branch do projeto da conversa
 * (no JetBrains o Copilot não grava créditos por turno). Uma auditoria manual
 * só recebe os turnos da branch dela. O que a fonte mostrar sem turno vai para
 * "(fora do IntelliJ)".
 *
 * Modo manual: com uma auditoria aberta, todo o crescimento vai para a branch
 * dela; sem auditoria, vai para "(fora de auditoria)".
 *
 * Com várias IDEs JetBrains abertas, só uma (a dona do "lease") consulta a API.
 */
class Poller(private val store: Store, private val ui: PollerUi, private val flushActivity: () -> Unit) {
    private val id = UUID.randomUUID().toString()
    private var cachedUser: String? = null
    private var lastErrorShown = ""
    private var sessionOffered = false
    private val running = AtomicBoolean(false)
    /** Leitura da fonte e conciliação dos turnos exatos não gravam ao mesmo tempo. */
    private val lock = ReentrantLock()
    private var lastEnded: Audit? = null

    @Volatile
    var current: PollStatus = PollStatus.Ok
        private set

    /** Status mudou. */
    var onStatus: () -> Unit = {}

    /** Auditoria iniciada ou finalizada (ended preenchido ao gravar o resumo). */
    var onAudit: (ended: Audit?) -> Unit = {}

    val isRunning: Boolean get() = running.get()

    fun resetUser() {
        cachedUser = null
    }

    /** Consulta a fonte e atribui o crescimento. Roda fora da thread de interface. */
    fun poll(force: Boolean = false) {
        if (!running.compareAndSet(false, true)) {
            TrackerLog.debug("Consulta já em andamento; pedido ignorado.")
            return
        }
        try {
            val cfg = readConfig()
            val token = if (cfg.scope == Scope.SESSION) "" else Tokens.get()
            if (cfg.account.isEmpty() || token == null) {
                if (!sessionOffered) {
                    sessionOffered = true
                    ui.offerSession()
                }
                return emit(PollStatus.NeedsSetup(SETUP_MESSAGE))
            }
            if (!acquireLease(cfg, force)) {
                TrackerLog.debug("Outra IDE está consultando a API; usando o resultado dela.")
                val last = store.readState().lastError
                return emit(if (last != null) PollStatus.Error(last.message, last.at) else PollStatus.Ok, persist = false)
            }
            flushActivity()
            val src = source(cfg, token)
            lock.withLock { collect(cfg, src) }
            emit(PollStatus.Ok)
        } catch (e: Exception) {
            releaseLease()
            handleError(e, force)
        } finally {
            running.set(false)
        }
    }

    /** Leitura avulsa, sem gravar nada: serve para validar escopo, conta, URL e token. */
    fun test(): TestResult {
        val cfg = readConfig()
        if (cfg.account.isEmpty()) throw IllegalStateException("Conta não configurada.")
        val token = if (cfg.scope == Scope.SESSION) "" else Tokens.get() ?: throw IllegalStateException("Token não configurado.")
        val src = source(cfg, token)
        val (period, total) = src.current()
        return TestResult(src.id, src.user, total, src.periodLabel).also { TrackerLog.debug("Teste: período $period") }
    }

    /**
     * De onde vem a leitura. A API de billing dá o total do dia (e permite reler
     * o dia anterior); a sessão do Copilot dá o acumulado do ciclo mensal.
     */
    private fun source(cfg: Config, token: String): UsageSource {
        if (cfg.scope == Scope.SESSION) {
            val accounts = sessionTokensFor(cfg.account)
            return UsageSource(
                id = "copilot-session:${URI(accounts.first().apiBase).host}:${cfg.account.lowercase()}",
                user = cfg.account,
                periodLabel = "no ciclo atual",
                current = {
                    val q = fetchQuota(accounts)
                    val t = Totals(q.used, q.used * CREDIT_USD)
                    q.resetAt to DailyTotal(t.credits, t.amount, mapOf(UNKNOWN_MODEL to t))
                },
            )
        }
        val user = resolveUser(cfg, token)
        val read = { date: String -> fetchDailyTotal(cfg, token, user, date) }
        return UsageSource(
            id = "${resolveEndpoint(cfg)}?user=$user",
            user = user,
            periodLabel = "hoje",
            current = { utcDate().let { it to read(it) } },
            past = read,
        )
    }

    internal fun collect(cfg: Config, src: UsageSource) {
        val now = System.currentTimeMillis()
        val source = src.id
        val state = store.readState()
        val snap = state.snapshot
        TrackerLog.info("Consultando $source")
        val (period, cur) = src.current()

        // Turnos do chat gravados desde a última leitura: no modo automático,
        // recebem o crescimento da fonte. Se a leitura das conversas falhou, a
        // rodada fica só com o total da fonte.
        val auto = cfg.mode == Mode.AUTO
        val chatError = store.readChatError()
        val chatBroken = chatError != null && chatError.at > (state.lastPoll ?: 0)
        val lastPoll = state.lastPoll ?: 0
        // Turnos exatos já têm os créditos do Copilot, e provisórios já trocados por eles não recebem mais nada.
        val reconciled by lazy { reconciledProvisionals(lastPoll) }
        fun target(q: RequestLine) = q.e != true && (!q.id.startsWith(PROV_PREFIX) || q.id !in reconciled)
        val reqs = if (chatBroken) emptyList() else store.newRequests(lastPoll, now).filter(::target)
        if (chatBroken) TrackerLog.warn("Leitura das conversas com erro (\"${chatError!!.message}\"); sem detalhe por pedido nesta rodada.")

        // Primeira leitura, ou escopo, conta, URL ou usuário mudaram: não há com o que
        // comparar. Só registra a linha de base, sem atribuir nada.
        if (snap == null || (snap.source != null && snap.source != source)) {
            if (snap != null) TrackerLog.warn("Fonte mudou (antes: ${snap.source}). Nova linha de base: ${"%.2f".format(cur.credits)} créditos; nada atribuído nesta rodada.")
            else TrackerLog.info("Primeira leitura: ${"%.2f".format(cur.credits)} créditos ${src.periodLabel}. Linha de base registrada.")
            writeSnapshot(store.readState().copy(chatPending = 0.0), period, cur, now, source)
            return
        }

        val delta = LinkedHashMap<String, Totals>()
        // Virada do período (dia UTC na API de billing, ciclo mensal na sessão).
        // Se a fonte permite reler o período anterior, fecha o que faltou dele;
        // senão, o contador novo parte de zero e o resto do período antigo se perde.
        if (snap.date != period) {
            val past = src.past
            if (past != null) addInto(delta, diff(past(snap.date), snap))
            else TrackerLog.info("Novo período (${snap.date} → $period); contador recomeça do zero.")
        }
        addInto(delta, diff(cur, if (snap.date == period) snap else null))
        // Quedas (fonte reprocessou) viram ajuste negativo, para a soma das linhas
        // continuar igual ao total da fonte.
        val gains = delta.filterValues { it.credits > 0 || (it.credits == 0.0 && it.amount > 0) }
        val drops = delta.filterValues { it.credits < 0 }
        val credits = gains.values.sumOf { it.credits }
        val lagMs = cfg.lagMinutes * 60_000L

        // Outra IDE gravou uma leitura enquanto esperávamos a API: descarta
        // esta rodada para não contar o mesmo consumo duas vezes.
        val fresh = store.readState()
        if (fresh.snapshot?.t != snap.t) {
            TrackerLog.info("Outra IDE gravou uma leitura durante a consulta; rodada descartada.")
            return
        }

        // Auditoria esquecida aberta: encerra no horário do último uso (editor ou chat).
        var audit = fresh.audit
        if (audit != null && audit.end == null) {
            val lastUse = maxOf(audit.start, store.latestActivity(now)?.t ?: 0, lastRequestAt(now, if (auto) audit else null))
            if (now - lastUse > cfg.auditIdleMinutes * 60_000L) {
                audit = audit.copy(end = lastUse, reason = "inatividade")
                TrackerLog.warn("Auditoria \"${auditName(audit)}\" encerrada por inatividade às ${java.time.Instant.ofEpochMilli(lastUse)}.")
            }
        }
        // A rodada entra na auditoria se o intervalo dela começou antes do fim
        // (mais o atraso da API, cujo consumo dos últimos minutos só aparece depois).
        val auditOpen = audit != null && (audit.end == null || lastPoll < audit.end + lagMs)
        val auditDone = audit?.end != null && now >= audit.end + lagMs
        fun add(l: CreditLine, inAudit: Boolean) {
            if (inAudit) {
                val a = audit!!
                l.r = a.r; l.b = a.b; l.k = Kind.MANUAL; l.s = a.id
                audit = a.copy(credits = round4(a.credits + l.c), amount = round4(a.amount + l.a))
            }
            store.appendCredit(l)
            TrackerLog.info("  ${l.r} / ${l.b} · ${l.m}: ${"%.2f".format(l.c)} créditos${if (inAudit) " (auditoria)" else ""}")
        }

        TrackerLog.info("Total do período $period: ${"%.2f".format(cur.credits)} créditos; novos desde a última leitura: ${"%.2f".format(credits)}")

        // Quem recebe o crescimento: os turnos desde a leitura anterior; sem
        // nenhum, no automático, os turnos logo antes dela (cobrança atrasada).
        var targets = reqs
        if (auto && targets.isEmpty() && !chatBroken && credits > 0 && lastPoll > 0) {
            targets = store.newRequests(lastPoll - LATE_MS, lastPoll).filter(::target)
            if (targets.isNotEmpty()) TrackerLog.info("Sem turno novo: créditos atribuídos aos ${targets.size} turno(s) dos ${LATE_MS / 60_000} min antes da última leitura.")
        }
        if (credits > 0 && targets.isNotEmpty()) {
            val share = 1.0 / targets.size
            // Fonte sem detalhe por modelo (sessão): usa o modelo escolhido no turno.
            val detailed = gains.keys.any { it != UNKNOWN_MODEL }
            for (q in targets) {
                for ((m, t) in gains) {
                    val model = if (detailed) m else q.m
                    val base = if (auto) line(q.t, q.r, q.b, t.credits * share, t.amount * share, Kind.PEDIDO, model)
                    else line(q.t, OUTSIDE_AUDIT_REPO, "-", t.credits * share, t.amount * share, Kind.NAO_RASTREADO, model)
                    val l = base.copy(q = q.id)
                    if (l.c == 0.0 && l.a == 0.0) continue
                    val inAudit = auditOpen && (audit!!.end == null || q.t <= audit!!.end!!) && (!auto || inBranch(q, audit!!))
                    add(l, inAudit)
                }
            }
            TrackerLog.info("Turnos do chat: ${"%.2f".format(credits)} créditos divididos entre ${targets.size} turno(s).")
        } else if (credits > 0) {
            // Sem turno: no automático não tem branch e nunca entra numa auditoria.
            for ((m, t) in gains) {
                val l = if (auto) line(now, OUTSIDE_IDE_REPO, "-", t.credits, t.amount, Kind.EXTERNO, m)
                else line(now, OUTSIDE_AUDIT_REPO, "-", t.credits, t.amount, Kind.NAO_RASTREADO, m)
                if (l.c != 0.0 || l.a != 0.0) add(l, auditOpen && !auto)
            }
        }
        for ((m, t) in drops) {
            store.appendCredit(line(now, ADJUST_REPO, "-", t.credits, t.amount, Kind.AJUSTE, m))
            TrackerLog.warn("Total de $m diminuiu ${"%.2f".format(-t.credits)} créditos (a fonte reprocessou); gravado como ajuste.")
        }

        // Auditoria encerrada e fora da janela de atraso: grava o resumo e libera.
        var ended: Audit? = null
        val a = audit
        if (a?.end != null && auditDone) {
            store.appendSession(
                SessionLine(a.id, localDate(a.start), a.r, a.b, a.label, a.start, a.end, a.reason ?: "manual", a.credits, a.amount),
            )
            TrackerLog.info("Auditoria \"${auditName(a)}\" finalizada: ${"%.2f".format(a.credits)} créditos em ${a.r} / ${a.b}.")
            lastEnded = a
            ended = a
            audit = null
        }

        writeSnapshot(fresh.copy(audit = audit, chatPending = 0.0), period, cur, now, source)
        if (ended != null) onAudit(ended)
    }

    /** Provisórios já trocados pelos turnos exatos (marcados com uma linha de ajuste zerada). */
    private fun reconciledProvisionals(since: Long): Set<String> =
        store.readCredits(localDate(maxOf(0, since - 40 * Store.DAY_MS)))
            .filter { it.k == Kind.AJUSTE && it.c == 0.0 && it.q?.startsWith(PROV_PREFIX) == true }
            .mapNotNull { it.q }.toSet()

    /**
     * Troca os turnos provisórios de uma pasta do agente pelos turnos exatos
     * lidos do banco do Copilot (só no modo automático; no manual, a auditoria
     * já recebe todo o crescimento da fonte).
     *
     * - Cada provisório ganha uma linha que anula os créditos estimados dele.
     * - Cada turno exato novo entra com os créditos do Copilot, na branch do
     *   provisório mais próximo no tempo (ou na última vista na pasta) e na
     *   mesma auditoria com nome, se houver.
     * - A diferença entre exatos e estimados sai de "(fora do IntelliJ)" (ou
     *   entra nele), para a soma das linhas continuar igual ao total da fonte.
     */
    fun reconcile(dir: String, turns: List<AgentTurn>, fallback: BranchContext?): Int = lock.withLock {
        if (readConfig().mode != Mode.AUTO) return@withLock 0
        val now = System.currentTimeMillis()
        var state = store.readState()
        val since = state.nitriteSince ?: (now - 15 * 60_000L).also {
            state = state.copy(nitriteSince = it)
            store.writeState(state)
        }
        val w = "$NITRITE_W$dir"
        val fromDate = localDate(maxOf(since, now - 40 * Store.DAY_MS) - Store.DAY_MS)
        val reqs = store.readRequests(fromDate)
        val known = reqs.filter { it.e == true }.map { it.id }.toSet()
        val fresh = turns.filter { it.id !in known && it.t >= since }.sortedBy { it.t }
        val credits = store.readCredits(fromDate)
        val done = credits.filter { it.k == Kind.AJUSTE && it.c == 0.0 && it.q?.startsWith(PROV_PREFIX) == true }.mapNotNull { it.q }.toSet()
        // Provisório até 2 min depois do último turno do banco (ou já antigo) foi coberto por ele.
        val cutoff = (turns.maxOfOrNull { it.end } ?: 0) + 2 * 60_000L
        val provs = reqs.filter { it.w == w && it.id.startsWith(PROV_PREFIX) && it.id !in done && (it.t <= cutoff || now - it.t > 10 * 60_000L) }
            .distinctBy { it.id }
        if (fresh.isEmpty() && provs.isEmpty()) return@withLock 0

        var audit = state.audit
        fun bump(s: String?, c: Double, a: Double) {
            val cur = audit
            if (s != null && cur != null && s == cur.id) audit = cur.copy(credits = round4(cur.credits + c), amount = round4(cur.amount + a))
        }
        val provIds = provs.map { it.id }.toSet()
        val provLines = credits.filter { it.q in provIds && it.k != Kind.AJUSTE }
        var estimated = 0.0
        for (l in provLines) {
            store.appendCredit(l.copy(c = -l.c, a = -l.a))
            bump(l.s, -l.c, -l.a)
            estimated += l.c
        }
        for (p in provs) store.appendCredit(CreditLine(now, localDate(now), p.r, p.b, 0.0, 0.0, Kind.AJUSTE, null, null, p.id))

        var exact = 0.0
        for (turn in fresh) {
            val match = provs.filter { it.t in (turn.t - 2 * 60_000L)..(turn.end + 2 * 60_000L) }.minByOrNull { Math.abs(it.t - turn.t) }
            val ctx = match?.let { BranchContext(it.r, it.b) } ?: fallback ?: BranchContext("(projeto desconhecido)", "-")
            val open = audit
            val s = match?.let { m -> provLines.firstOrNull { it.q == m.id && it.s != null }?.s }
                ?: open?.takeIf { it.r == ctx.repo && it.b == ctx.branch && turn.t >= it.start && (it.end == null || turn.t <= it.end) }?.id
            store.appendRequest(
                RequestLine(
                    turn.id, turn.t, now, localDate(turn.t), ctx.repo, ctx.branch, turn.model, turn.chosen, "agent", 0.0,
                    turn.pt, turn.ot, turn.ms, turn.session, w, e = true,
                ),
            )
            val l = line(turn.t, ctx.repo, ctx.branch, turn.credits, turn.credits * CREDIT_USD, if (s != null) Kind.MANUAL else Kind.PEDIDO, turn.model)
                .copy(s = s, q = turn.id)
            store.appendCredit(l)
            bump(s, l.c, l.a)
            exact += l.c
            TrackerLog.info("  turno exato ${ctx.repo} / ${ctx.branch} · ${turn.model}: ${"%.4f".format(turn.credits)} créditos, ${turn.pt ?: 0} → ${turn.ot ?: 0} tokens")
        }
        val delta = round4(exact - estimated)
        if (Math.abs(delta) > 1e-9) store.appendCredit(line(now, OUTSIDE_IDE_REPO, "-", -delta, -delta * CREDIT_USD, Kind.EXTERNO, UNKNOWN_MODEL))
        if (audit != state.audit) store.writeState(store.readState().copy(audit = audit))
        TrackerLog.info(
            "Agente ($dir): ${fresh.size} turno(s) exato(s) somando ${"%.2f".format(exact)} créditos trocaram " +
                "${provs.size} estimativa(s) de ${"%.2f".format(estimated)}.",
        )
        onAudit(null)
        fresh.size
    }

    /** Horário do último turno do chat gravado até `toT`, em qualquer branch ou só na da auditoria (0 se nenhum). */
    private fun lastRequestAt(toT: Long, only: Audit?): Long {
        var last = 0L
        for (q in store.readRequests(localDate(toT - 2 * Store.DAY_MS))) {
            if (q.t <= toT && q.t > last && (only == null || inBranch(q, only))) last = q.t
        }
        return last
    }

    /** No JetBrains os créditos dos turnos só existem depois da leitura: nada a somar ao vivo. */
    fun liveCredits(audit: Audit): Double = round4(liveAuditRequests(store, audit, readConfig().mode).sumOf { it.c })

    /**
     * Descarta a auditoria em andamento (iniciada por engano), com linhas de
     * compensação. No modo automático, cada turno volta para a sessão
     * automática da branch; o resto (e tudo no manual) volta para "(fora de auditoria)".
     */
    fun discardAudit(): Audit? {
        val state = store.readState()
        val audit = state.audit ?: return null
        val now = System.currentTimeMillis()
        val auto = readConfig().mode == Mode.AUTO
        val byModel = LinkedHashMap<String, Totals>()
        for (l in store.readCredits(localDate(audit.start))) {
            if (l.s != audit.id) continue
            if (auto && l.q != null) {
                // Turno com branch: sai da auditoria e volta, no horário original, para a sessão automática.
                store.appendCredit(line(now, l.r, l.b, -l.c, -l.a, Kind.AJUSTE, l.m ?: UNKNOWN_MODEL).copy(s = audit.id, q = l.q))
                store.appendCredit(l.copy(s = null, k = Kind.PEDIDO))
                continue
            }
            val t = byModel.getOrPut(l.m ?: UNKNOWN_MODEL) { Totals() }
            t.credits += l.c
            t.amount += l.a
        }
        for ((m, t) in byModel) {
            if (t.credits == 0.0 && t.amount == 0.0) continue
            store.appendCredit(line(now, audit.r, audit.b, -t.credits, -t.amount, Kind.AJUSTE, m).copy(s = audit.id))
            store.appendCredit(line(now, OUTSIDE_AUDIT_REPO, "-", t.credits, t.amount, Kind.NAO_RASTREADO, m))
        }
        store.writeState(store.readState().copy(audit = null))
        TrackerLog.info(
            "Auditoria \"${auditName(audit)}\" descartada; ${"%.2f".format(audit.credits)} créditos saíram dela" +
                if (auto) " (turnos voltam para a sessão automática da branch)." else " para \"$OUTSIDE_AUDIT_REPO\".",
        )
        onAudit(null)
        return audit
    }

    /** Auditoria em andamento (em qualquer IDE), se houver. */
    fun activeAudit(): Audit? = store.readState().audit

    /**
     * Inicia uma auditoria manual na branch atual. Antes, faz uma leitura para
     * fechar o consumo anterior pelas regras normais: a auditoria começa do zero.
     */
    fun startAudit(r: String, b: String, label: String?): Audit {
        if (store.readState().audit != null) throw IllegalStateException("Já existe uma auditoria em andamento. Finalize-a antes de iniciar outra.")
        pollSettled()
        if (current != PollStatus.Ok) TrackerLog.warn("Auditoria iniciada sem leitura recente: o consumo desde a última leitura entra nela.")
        val audit = Audit(UUID.randomUUID().toString(), r, b, label?.ifEmpty { null }, System.currentTimeMillis(), credits = 0.0, amount = 0.0)
        store.writeState(store.readState().copy(audit = audit))
        TrackerLog.info("Auditoria \"${auditName(audit)}\" iniciada em $r / $b.")
        onAudit(null)
        return audit
    }

    /**
     * Finaliza a auditoria: marca o fim e faz uma leitura na hora, para o
     * consumo até agora entrar nela. Com atraso configurado (lagMinutes), ela
     * ainda recebe o consumo que aparecer até end + atraso.
     */
    fun stopAudit(): Pair<Audit, Boolean>? {
        val state = store.readState()
        val audit = state.audit ?: return null
        if (audit.end == null) store.writeState(state.copy(audit = audit.copy(end = System.currentTimeMillis(), reason = "manual")))
        pollSettled()
        val open = store.readState().audit
        if (open?.id == audit.id) return open to false
        return (if (lastEnded?.id == audit.id) lastEnded!! else audit) to true
    }

    /** Espera a consulta em andamento terminar e consulta de novo, agora. */
    private fun pollSettled() {
        var i = 0
        while (running.get() && i++ < 70) Thread.sleep(500)
        poll(force = true)
    }

    private fun writeSnapshot(state: State, date: String, cur: DailyTotal, now: Long, source: String) {
        store.writeState(
            state.copy(snapshot = Snapshot(date, cur.credits, cur.amount, now, source, cur.byModel), lastPoll = now),
        )
    }

    private fun line(t: Long, r: String, b: String, c: Double, a: Double, k: String, m: String) =
        CreditLine(t, localDate(t), r, b, round4(c), round4(a), k, m)

    /**
     * Só uma IDE consulta por vez. O lease de outra só é respeitado se ela fez
     * uma leitura bem-sucedida recentemente: uma IDE com erro não bloqueia as demais.
     */
    private fun acquireLease(cfg: Config, force: Boolean): Boolean {
        val now = System.currentTimeMillis()
        val pollMs = cfg.pollMinutes * 60_000L
        val state = store.readState()
        val lease = state.lease
        val heldByOther = lease != null && lease.owner != id && lease.until > now
        val holderHealthy = state.lastPoll != null && now - state.lastPoll <= 2 * pollMs
        if (heldByOther && !force) {
            if (holderHealthy) return false
            TrackerLog.warn("A IDE que consultava a API está sem leituras válidas; esta assume.")
        }
        store.writeState(state.copy(lease = Lease(id, now + 2 * pollMs)))
        return store.readState().lease?.owner == id
    }

    /** Solta o lease após uma falha, para outra IDE poder tentar na próxima rodada. */
    private fun releaseLease() {
        try {
            val state = store.readState()
            if (state.lease?.owner == id) store.writeState(state.copy(lease = Lease(id, 0)))
        } catch (_: Exception) {
            // Sem acesso ao estado: o lease expira sozinho.
        }
    }

    private fun resolveUser(cfg: Config, token: String): String {
        // Conta pessoal: o consumo é sempre do dono da conta.
        if (cfg.scope == Scope.USER) return cfg.account
        if (cfg.githubUser.isNotEmpty()) return cfg.githubUser
        cachedUser?.let { return it }
        val owner = fetchTokenOwner(token)
        cachedUser = owner
        TrackerLog.info("Usuário rastreado: $owner (dono do token)")
        return owner
    }

    private fun handleError(err: Exception, force: Boolean) {
        val message = describeError(err)
        if (err is UsageError || err is NetworkError || err is SessionError) TrackerLog.error(message)
        else TrackerLog.error(message, err)
        emit(PollStatus.Error(message, System.currentTimeMillis()))
        // Pedido explícito (comando, botão) sempre mostra; consulta automática só quando o erro muda.
        if (force || message != lastErrorShown) {
            lastErrorShown = message
            ui.notifyError(message, err is UsageError && err.status == 401 && readConfig().scope != Scope.SESSION)
        }
    }

    private fun emit(s: PollStatus, persist: Boolean = true) {
        if (persist) {
            try {
                val state = store.readState()
                if (s is PollStatus.Error) store.writeState(state.copy(lastError = LastError(s.message, s.at)))
                else if (state.lastError != null) store.writeState(state.copy(lastError = null))
            } catch (e: Exception) {
                TrackerLog.error("Falha ao gravar estado em ${store.dir}: ${e.message}")
            }
        }
        if (s !is PollStatus.Error) lastErrorShown = ""
        current = s
        onStatus()
    }
}

/** Mensagem curta e acionável para o usuário. O detalhe técnico fica no log. */
fun describeError(err: Throwable): String {
    if (err is NetworkError) return "Sem resposta da API do GitHub (${err.detail}). Verifique rede, proxy ou a URL."
    if (err !is UsageError) return err.message ?: err.javaClass.simpleName
    val github = try {
        JsonParser.parseString(err.body).asJsonObject.str("message") ?: ""
    } catch (_: Exception) {
        ""
    }
    val said = if (github.isNotEmpty()) " GitHub: \"$github\"." else ""
    val s = err.status
    return when {
        s == 401 && "/copilot_internal/" in err.url ->
            "Login do Copilot expirado ou sem acesso ao Copilot (401). Entre de novo no GitHub Copilot pela IDE ou em \"Configurar conexão\".$said"
        s == 401 -> "Token inválido ou expirado (401).$said"
        s == 403 && Regex("rate limit", RegexOption.IGNORE_CASE).containsMatchIn(github) -> "Limite de requisições da API atingido (403).$said"
        s == 403 && "/users/" in err.url -> "Token sem permissão de leitura do plano desta conta pessoal (403). Use um token fine-grained com a permissão \"Plan\" (leitura).$said"
        s == 403 -> "Token sem permissão de leitura de billing nesta conta (403).$said"
        s == 404 && Regex("/(organizations|enterprises)/").containsMatchIn(err.url) ->
            "Endpoint ou conta não encontrados (404). Se o Copilot é pago na sua conta pessoal, escolha \"Conta pessoal\" em \"Configurar conexão\".$said"
        s == 404 -> "Endpoint ou conta não encontrados (404). Confira escopo, conta e URL.$said"
        s == 422 -> "A API rejeitou os parâmetros (422); o usuário pode não pertencer à conta.$said"
        s == 429 -> "Limite de requisições da API atingido (429).$said"
        s >= 500 -> "GitHub indisponível no momento ($s). Nova tentativa na próxima consulta."
        else -> "A API respondeu $s.$said"
    }
}

/** Turno feito na branch da auditoria, a partir do início dela. */
private fun inBranch(q: RequestLine, a: Audit): Boolean = q.r == a.r && q.b == a.b && q.t >= a.start

/**
 * Turnos que já contam para a auditoria mas ainda não passaram por uma
 * leitura da fonte. No automático, só os da branch dela.
 */
fun liveAuditRequests(store: Store, audit: Audit, mode: Mode): List<RequestLine> {
    val end = audit.end ?: Long.MAX_VALUE
    return store.newRequests(store.readState().lastPoll ?: 0, System.currentTimeMillis())
        .filter { it.t >= audit.start && it.t <= end && (mode != Mode.AUTO || inBranch(it, audit)) }
}

/**
 * Quanto cada modelo variou em relação à leitura base (sem base = desde zero).
 * Pode ser negativo, quando a fonte reprocessa e o total diminui.
 */
private fun diff(cur: DailyTotal, base: Snapshot?): Map<String, Totals> {
    // Leitura base é de antes do detalhamento por modelo: só dá para saber o total.
    if (base != null && base.models == null) {
        return mapOf(UNKNOWN_MODEL to Totals(cur.credits - base.credits, cur.amount - base.amount))
    }
    val out = LinkedHashMap<String, Totals>()
    for (m in cur.byModel.keys + (base?.models?.keys ?: emptySet())) {
        val t = cur.byModel[m]
        val b = base?.models?.get(m)
        out[m] = Totals((t?.credits ?: 0.0) - (b?.credits ?: 0.0), (t?.amount ?: 0.0) - (b?.amount ?: 0.0))
    }
    return out
}

private fun addInto(target: MutableMap<String, Totals>, part: Map<String, Totals>) {
    for ((m, t) in part) {
        val cur = target.getOrPut(m) { Totals() }
        cur.credits += t.credits
        cur.amount += t.amount
    }
}
