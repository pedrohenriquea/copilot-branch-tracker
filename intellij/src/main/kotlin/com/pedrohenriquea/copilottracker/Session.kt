package com.pedrohenriquea.copilottracker

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.util.SystemInfo
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Endpoint interno (não documentado) que o Copilot usa para mostrar a cota.
 * Aceita o token do login do plugin Copilot, sem token próprio.
 */
private const val COPILOT_USER_PATH = "/copilot_internal/user"

/** Problema com a sessão ou com a cota que o usuário resolve reconfigurando a conexão. */
class SessionError(message: String) : Exception(message)

/** Login do plugin Copilot para JetBrains, lido de apps.json. */
data class CopilotAccount(val host: String, val user: String, val token: String, val appId: String = "") {
    /** API do GitHub do login: api.github.com ou api.<domínio> (GitHub Enterprise com domínio próprio). */
    val apiBase: String get() = if (host == "github.com") "https://api.github.com" else "https://api.$host"
}

/**
 * Pasta de configuração do Copilot para JetBrains: logins (apps.json) e
 * conversas (<ide>/chat-sessions). Windows: %LOCALAPPDATA%\github-copilot;
 * macOS e Linux: ~/.config/github-copilot (ou $XDG_CONFIG_HOME).
 */
fun copilotConfigDir(): Path {
    if (SystemInfo.isWindows) {
        val local = System.getenv("LOCALAPPDATA") ?: Paths.get(System.getProperty("user.home"), "AppData", "Local").toString()
        return Paths.get(local, "github-copilot")
    }
    val xdg = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() }
    return (if (xdg != null) Paths.get(xdg) else Paths.get(System.getProperty("user.home"), ".config")).resolve("github-copilot")
}

/**
 * Logins do Copilot nesta máquina. O plugin grava um por aplicativo OAuth
 * ("github.com:Iv1.xxx"); o mesmo usuário pode aparecer mais de uma vez.
 * O token só é usado para ler a cota, nunca é gravado nem vai para o log.
 */
fun copilotAccounts(): List<CopilotAccount> {
    val out = LinkedHashMap<String, CopilotAccount>()
    for (name in listOf("apps.json", "hosts.json")) {
        val file = copilotConfigDir().resolve(name)
        if (!Files.exists(file)) continue
        val root = try {
            JsonParser.parseString(Files.readString(file)).asJsonObject
        } catch (_: Exception) {
            continue
        }
        for ((key, value) in root.entrySet()) {
            if (!value.isJsonObject) continue
            val o = value.asJsonObject
            val user = o.str("user") ?: continue
            val token = o.str("oauth_token") ?: continue
            val host = key.substringBefore(':')
            // Um login por aplicativo OAuth: o mesmo usuário pode ter tokens de apps diferentes.
            out.putIfAbsent(token, CopilotAccount(host, user, token, key.substringAfter(':', "")))
        }
    }
    return out.values.toList()
}

/**
 * Logins do Copilot da conta configurada (um por aplicativo OAuth). Confere a
 * conta, para não medir a errada em silêncio.
 */
fun sessionTokensFor(account: String): List<CopilotAccount> {
    val all = copilotAccounts()
    if (all.isEmpty()) {
        throw SessionError("Nenhum login do Copilot encontrado em ${copilotConfigDir()}. Entre no GitHub Copilot pela IDE ou configure um token.")
    }
    return all.filter { it.user.equals(account, ignoreCase = true) }.ifEmpty {
        throw SessionError(
            "O login do Copilot nesta máquina é de ${all.joinToString(", ") { "\"${it.user}\"" }}, mas o plugin acompanha \"$account\". " +
                "Rode \"Configurar conexão\" para escolher a conta.",
        )
    }
}

/** Passa a usar a sessão do Copilot como fonte. */
fun saveSessionConfig(account: String) {
    TrackerSettings.get().update {
        it.scope = Scope.SESSION.id
        it.apiUrl = ""
        it.account = account
    }
}

data class Quota(
    /** Créditos usados no ciclo: franquia − restante + excedente. */
    val used: Double,
    /** Data de reset do ciclo; identifica o período. */
    val resetAt: String,
)

/** Login que trouxe a cota na última leitura: é tentado primeiro. */
@Volatile private var workingToken: String? = null

/**
 * Lê a cota de créditos do ciclo atual pela sessão. Tenta cada login da conta
 * (um por aplicativo OAuth do Copilot) até um trazer a cota premium_interactions.
 */
fun fetchQuota(accounts: List<CopilotAccount>): Quota {
    val missing = ArrayList<String>()
    for (acc in accounts.sortedByDescending { it.token == workingToken }) {
        val body = githubGet(acc.apiBase + COPILOT_USER_PATH, acc.token)
        val snaps = body.getAsJsonObject("quota_snapshots")
        val p = snaps?.getAsJsonObject("premium_interactions")
        if (p == null) {
            // Só nomes de campos no log, sem valores.
            missing += "app ${acc.appId.ifEmpty { "?" }}: campos [${body.keySet().joinToString(", ")}]" +
                (snaps?.let { "; quota_snapshots [${it.keySet().joinToString(", ")}]" } ?: "")
            continue
        }
        if (workingToken != acc.token) TrackerLog.info("Cota lida pelo login do Copilot do app ${acc.appId.ifEmpty { "?" }}.")
        workingToken = acc.token
        return quotaOf(body, p)
    }
    TrackerLog.warn("Resposta da sessão sem a cota premium_interactions. " + missing.joinToString(" | "))
    throw SessionError("A resposta da sessão não tem a cota \"premium_interactions\" (${accounts.size} login(s) do Copilot testado(s)). Rode \"Diagnosticar cota da sessão\" e veja o log.")
}

private fun quotaOf(body: JsonObject, p: JsonObject): Quota {
    if (p.get("unlimited")?.asBoolean == true) {
        throw SessionError("Esta conta tem cota ilimitada: a sessão não informa um contador de créditos para medir o consumo.")
    }
    val entitlement = p.num("entitlement")
    val remaining = p.num("quota_remaining") ?: p.num("remaining")
    if (entitlement == null || remaining == null) {
        throw SessionError("A cota da sessão veio sem valores numéricos. Rode \"Diagnosticar cota da sessão\" e veja o log.")
    }
    val overage = p.num("overage_count") ?: 0.0
    // quota_remaining tem uma casa decimal; arredonda para tirar ruído de ponto flutuante.
    val used = Math.round((maxOf(0.0, entitlement - remaining) + overage) * 100) / 100.0
    val resetAt = body.str("quota_reset_date_utc") ?: body.str("quota_reset_date") ?: "ciclo"
    TrackerLog.debug("Cota da sessão: franquia $entitlement, restante $remaining, excedente $overage → $used usados (reset $resetAt)")
    return Quota(used, resetAt)
}

/** Campos de cota e plano que vão para o log. O resto da resposta não é registrado. */
private val KEEP = Regex("quota|credit|usage|billing|overage|entitle|plan|sku|reset", RegexOption.IGNORE_CASE)

data class Diagnosis(val text: String, val summary: String, val usable: Boolean)

/** Lê a cota pela sessão e devolve só os campos de cota e plano, para avaliar essa fonte. */
fun diagnose(acc: CopilotAccount): Diagnosis {
    val body = githubGet(acc.apiBase + COPILOT_USER_PATH, acc.token)
    val kept = JsonObject()
    for ((k, v) in body.entrySet()) if (KEEP.containsMatchIn(k)) kept.add(k, v)
    val estimated = mutableListOf<Map<String, Any?>>()
    var main: Pair<String, Double?>? = null
    var mainEntitlement: String? = null
    body.getAsJsonObject("quota_snapshots")?.entrySet()?.forEach { (name, el) ->
        val s = el.asJsonObject
        val ent = s.num("entitlement")
        val rem = s.num("quota_remaining") ?: s.num("remaining")
        val unlimited = s.get("unlimited")?.asBoolean == true
        val used = if (unlimited || ent == null || rem == null) null
        else Math.round((maxOf(0.0, ent - rem) + (s.num("overage_count") ?: 0.0)) * 100) / 100.0
        estimated += mapOf("name" to name, "entitlement" to s.get("entitlement")?.toString(), "estimated_used" to used, "unlimited" to unlimited)
        if (name == "premium_interactions" || main == null) {
            main = name to used
            mainEntitlement = s.get("entitlement")?.toString()
        }
    }
    val report = linkedMapOf(
        "at" to java.time.Instant.now().toString(),
        "account" to acc.user,
        "app" to acc.appId,
        "api" to acc.apiBase,
        "top_level_keys" to body.keySet().toList(),
        "fields" to kept,
        "estimated" to estimated,
    )
    val text = GsonBuilder().setPrettyPrinting().create().toJson(report)
    TrackerLog.info("Resultado do diagnóstico (só cota e plano):\n$text")
    val m = main
    val summary = if (m?.second != null) "${m.first}: ~${"%.1f".format(m.second)} créditos usados de $mainEntitlement."
    else "Resposta sem cota numérica; veja o log."
    return Diagnosis(text, summary, m?.second != null)
}
