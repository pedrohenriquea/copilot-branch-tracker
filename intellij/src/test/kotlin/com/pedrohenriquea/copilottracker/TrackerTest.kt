package com.pedrohenriquea.copilottracker

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.nio.file.Paths

class TrackerTest : BasePlatformTestCase() {
    private lateinit var store: Store
    private var sourceTotal = 10.0
    private var nid = 0
    private val silentUi = object : PollerUi {
        override fun offerSession() {}
        override fun notifyError(message: String, tokenProblem: Boolean) {}
    }
    private val src = UsageSource("test", "x", "ciclo", current = {
        "P" to DailyTotal(sourceTotal, sourceTotal / 100, mapOf(UNKNOWN_MODEL to Totals(sourceTotal, sourceTotal / 100)))
    })

    override fun setUp() {
        super.setUp()
        store = Store(Files.createTempDirectory("cbt-"))
        TrackerSettings.get().update {
            it.mode = "auto"; it.scope = "session"; it.account = "x"; it.lagMinutes = 0; it.autoGapMinutes = 30
        }
    }

    override fun tearDown() {
        try {
            store.dir.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    /** Turno detectado pelo leitor de conversas (sem créditos), gravado `ago` ms atrás. */
    private fun turn(r: String, b: String, ago: Long, model: String = "Claude Sonnet 4") {
        val t = System.currentTimeMillis() - ago
        store.appendRequest(RequestLine("q${++nid}", t, System.currentTimeMillis(), localDate(t), r, b, model, mode = "agent", c = 0.0, s = "conv", w = "chat-sessions/x"))
    }

    private fun opts() = ReportOptions(readConfig().mode, 30 * 60_000L, "[A-Z][A-Z0-9]+-\\d+")

    fun testAutoModeSplitsGrowthBetweenParallelBranches() {
        val poller = Poller(store, silentUi) {}
        poller.collect(readConfig(), src) // linha de base
        Thread.sleep(5)

        // Tarefas em paralelo em dois projetos: 3 turnos em A, 1 em B.
        turn("org/projA", "feature/PROJ-1-login", 4000)
        turn("org/projB", "fix/PROJ-2", 3000)
        turn("org/projA", "feature/PROJ-1-login", 2000)
        turn("org/projA", "feature/PROJ-1-login", 1000)
        sourceTotal += 4.0
        poller.collect(readConfig(), src)

        var rows = auditRows(store, null, opts())
        val a = rows.single { it.repo == "org/projA" }
        val b = rows.single { it.repo == "org/projB" }
        assertEquals(3.0, a.credits, 1e-9)
        assertEquals(1.0, b.credits, 1e-9)
        assertEquals("PROJ-1", a.label)
        assertEquals(3, a.reqIds.size)
        assertTrue(a.open)

        // Crescimento sem turno novo logo depois: cobrança atrasada vai para os turnos anteriores.
        Thread.sleep(5)
        sourceTotal += 0.8
        poller.collect(readConfig(), src)
        rows = auditRows(store, null, opts())
        assertEquals(3.6, rows.single { it.repo == "org/projA" }.credits, 1e-9)
        assertEquals(3, rows.single { it.repo == "org/projA" }.reqIds.size)

        // Créditos por turno no detalhe do painel.
        val views = chatRequests(store).associateBy { it.id }
        assertEquals(1.2, views.getValue("q1").credits, 1e-9)
        assertEquals(1.2, views.getValue("q2").credits, 1e-9)
    }

    fun testAutoModeWithoutTurnsGoesOutsideIde() {
        val poller = Poller(store, silentUi) {}
        poller.collect(readConfig(), src)
        Thread.sleep(5)
        sourceTotal += 1.5
        poller.collect(readConfig(), src)
        val outside = store.readCredits().filter { it.r == OUTSIDE_IDE_REPO }.sumOf { it.c }
        assertEquals(1.5, outside, 1e-9)
        assertTrue(auditRows(store, null, opts()).isEmpty())
    }

    fun testNamedAuditInAutoModeOnlyGetsItsBranchAndDiscardReturnsTurns() {
        val poller = Poller(store, silentUi) {}
        poller.collect(readConfig(), src)
        val start = System.currentTimeMillis()
        store.writeState(store.readState().copy(audit = Audit("aud1", "org/projA", "feature/PROJ-1-login", "tarefa A", start, credits = 0.0, amount = 0.0)))
        Thread.sleep(20)
        turn("org/projA", "feature/PROJ-1-login", 5)
        turn("org/projB", "fix/PROJ-2", 5)
        sourceTotal += 2.0
        poller.collect(readConfig(), src)

        val audit = store.readState().audit!!
        assertEquals(1.0, audit.credits, 1e-9)
        val rows = auditRows(store, audit, opts())
        assertEquals(1.0, rows.single { it.kind == "auto" && it.repo == "org/projB" }.credits, 1e-9)
        assertEquals(1, rows.single { it.kind == "manual" }.reqIds.size)

        poller.discardAudit()
        val after = auditRows(store, null, opts())
        assertFalse(after.any { it.kind == "manual" })
        assertEquals(1.0, after.single { it.repo == "org/projA" }.credits, 1e-9)
        assertEquals(1.0, chatRequests(store).single { it.id == "q1" }.credits, 1e-9)
    }

    fun testManualModeSendsEverythingOutsideAudit() {
        TrackerSettings.get().update { it.mode = "manual" }
        val poller = Poller(store, silentUi) {}
        poller.collect(readConfig(), src)
        Thread.sleep(5)
        turn("org/projB", "fix/PROJ-2", 5)
        sourceTotal += 0.4
        poller.collect(readConfig(), src)
        val lines = store.readCredits()
        assertTrue(lines.isNotEmpty())
        assertTrue(lines.all { it.r == OUTSIDE_AUDIT_REPO })
        assertEquals(0.4, lines.sumOf { it.c }, 1e-9)
    }

    /** Lê um banco real do Copilot para JetBrains, se houver um copiado na pasta indicada (COPILOT_XD_SAMPLE). */
    fun testReadsRealCopilotDatabase() {
        val sample = System.getenv("COPILOT_XD_SAMPLE") ?: return
        val dir = Paths.get(sample)
        if (!Files.isDirectory(dir)) return
        val turns = readTurns(dir, "chat", store.dir.resolve("cache"))
        println("Turnos lidos: ${turns.size}; exemplo: ${turns.firstOrNull()?.let { "${it.t} ${it.project} ${it.model} ${it.title.take(40)}" }}")
        assertTrue(turns.isNotEmpty())
        assertTrue(turns.all { it.id.isNotEmpty() && it.t > 0 })
        assertTrue(turns.any { it.project != null })
    }

    /** Provisório (agente em uso) gravado pelo AgentWatcher para a pasta `dir`. */
    private fun provisional(dir: String, r: String, b: String, ago: Long): String {
        val t = System.currentTimeMillis() - ago
        val id = "$PROV_PREFIX$dir:$t"
        store.appendRequest(RequestLine(id, t, System.currentTimeMillis(), localDate(t), r, b, ESTIMATED_MODEL, mode = "agent", c = 0.0, s = dir, w = "$NITRITE_W$dir"))
        return id
    }

    fun testReconcileSwapsEstimateForExactAgentTurn() {
        val poller = Poller(store, silentUi) {}
        poller.collect(readConfig(), src)
        Thread.sleep(5)
        val prov = provisional("D1", "org/projA", "feature/PROJ-1", 30_000)
        turn("org/projB", "fix/PROJ-2", 20_000)
        sourceTotal += 10.0
        poller.collect(readConfig(), src)
        assertEquals(5.0, auditRows(store, null, opts()).single { it.repo == "org/projA" }.credits, 1e-9)

        // Projeto fechou: o banco do Copilot mostra o turno exato.
        val now = System.currentTimeMillis()
        val exact = AgentTurn("turno-1", "sess-1", "ajuste no login", "auto", "claude-sonnet-5.5", now - 31_000, now - 25_000, 6_000, 8.0, 59_132, 2_716)
        assertEquals(1, poller.reconcile("D1", listOf(exact), null))
        assertEquals(0, poller.reconcile("D1", listOf(exact), null)) // de novo: nada muda

        val rows = auditRows(store, null, opts())
        val a = rows.single { it.repo == "org/projA" }
        assertEquals(8.0, a.credits, 1e-9)
        assertEquals(listOf("turno-1"), a.reqIds)
        assertEquals(59_132L, a.promptTokens)
        assertEquals(5.0, rows.single { it.repo == "org/projB" }.credits, 1e-9)
        // A soma das linhas continua igual ao crescimento da fonte.
        assertEquals(10.0, store.readCredits().sumOf { it.c }, 1e-9)
        assertEquals(-3.0, store.readCredits().filter { it.r == OUTSIDE_IDE_REPO }.sumOf { it.c }, 1e-9)
        val views = chatRequests(store).associateBy { it.id }
        assertEquals(8.0, views.getValue("turno-1").credits, 1e-9)
        assertEquals(0.0, views.getValue(prov).credits, 1e-9)

        // O provisório já trocado não recebe a próxima leitura.
        Thread.sleep(5)
        sourceTotal += 1.0
        poller.collect(readConfig(), src)
        assertEquals(8.0, auditRows(store, null, opts()).single { it.repo == "org/projA" }.credits, 1e-9)
    }

    fun testReconcileKeepsNamedAuditExact() {
        val poller = Poller(store, silentUi) {}
        poller.collect(readConfig(), src)
        store.writeState(store.readState().copy(audit = Audit("aud1", "org/projA", "feature/PROJ-1", "tarefa", System.currentTimeMillis(), credits = 0.0, amount = 0.0)))
        Thread.sleep(20)
        provisional("D1", "org/projA", "feature/PROJ-1", 5)
        sourceTotal += 4.0
        poller.collect(readConfig(), src)
        assertEquals(4.0, store.readState().audit!!.credits, 1e-9)

        val now = System.currentTimeMillis()
        poller.reconcile("D1", listOf(AgentTurn("t1", "s", "x", null, "gpt-6-luna", now - 6, now - 1, 5, 3.5, 100, 10)), null)
        assertEquals(3.5, store.readState().audit!!.credits, 1e-9)
        assertEquals(listOf("t1"), auditRows(store, store.readState().audit, opts()).single { it.kind == "manual" }.reqIds)
    }

    fun testParsesAgentSessionDocument() {
        val json = """{"version":2,"responseDetails":[{"details":{"turnId":"T","modelTotals":[{"model":"claude-sonnet-5.5","inputTokens":59132,"cachedTokens":0,"outputTokens":2716}],
            "completedAt":"2026-11-03T21:54:43.634Z","elapsedMs":19655.4867,"isPartial":false},"lastActualModel":"claude-sonnet-5.5","creditsUsed":15.74892,"cancelled":false,"terminal":true}]}"""
        val turns = NitriteReader.parseSession(mapOf("id" to "S", "name" to mapOf("value" to "BEGIN;\nsegunda linha"), "modelName" to "ensemble", "turnCreditsJson" to json))
        val t = turns.single()
        assertEquals("T", t.id)
        assertEquals(15.74892, t.credits, 1e-9)
        assertEquals(59_132L, t.pt)
        assertEquals(2_716L, t.ot)
        assertEquals("claude-sonnet-5.5", t.model)
        assertEquals("ensemble", t.chosen)
        assertEquals("BEGIN;", t.title)
        assertEquals(java.time.Instant.parse("2026-11-03T21:54:43.634Z").toEpochMilli() - 19_655, t.t)
    }

    /** Lê um banco Nitrite real do Copilot 1.20+, se houver um copiado (COPILOT_NITRITE_SAMPLE = arquivo .db). */
    fun testReadsRealNitriteDatabase() {
        val sample = System.getenv("COPILOT_NITRITE_SAMPLE") ?: return
        val file = Paths.get(sample)
        if (!Files.isRegularFile(file)) return
        val turns = NitriteReader.read(file)
        println("Turnos do agente: " + turns.joinToString { "${it.model} ${it.credits} cr ${it.pt}→${it.ot}" })
        assertTrue(turns.isNotEmpty())
        assertTrue(turns.all { it.credits > 0 && it.t > 0 })
    }
}
