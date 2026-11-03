package com.pedrohenriquea.copilottracker

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.util.io.HttpRequests
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

data class DailyTotal(val credits: Double, val amount: Double, val byModel: Map<String, Totals>)

/** A API respondeu, mas com status de erro. Guarda URL e corpo para diagnóstico. */
class UsageError(val status: Int, val url: String, val body: String) : Exception("GitHub API respondeu $status em $url")

/** A requisição nem chegou a ter resposta (DNS, proxy, TLS, timeout). */
class NetworkError(val url: String, val detail: String) : Exception("Falha de rede ao acessar $url: $detail")

private const val TIMEOUT_MS = 30_000

/** URL efetiva do endpoint de uso, já com a conta aplicada. */
fun resolveEndpoint(cfg: Config): String {
    val account = URLEncoder.encode(cfg.account, StandardCharsets.UTF_8)
    if (cfg.apiUrl.isNotEmpty()) return cfg.apiUrl.replace("{account}", account)
    // O escopo "session" não usa este endpoint; cai no padrão só para não quebrar.
    val base = when (cfg.scope) {
        Scope.ENTERPRISE -> "enterprises"
        Scope.USER -> "users"
        else -> "organizations"
    }
    return "https://api.github.com/$base/$account/settings/billing/ai_credit/usage"
}

/** GET autenticado na API do GitHub, pelo proxy configurado na IDE. Devolve o JSON da resposta. */
fun githubGet(url: String, token: String): JsonObject {
    val started = System.currentTimeMillis()
    var status = 0
    val body: String
    try {
        body = HttpRequests.request(url)
            .accept("application/vnd.github+json")
            .tuner { c ->
                c.setRequestProperty("Authorization", "Bearer $token")
                c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            }
            .userAgent("copilot-branch-tracker")
            // A resposta é lida direto da conexão: sem gzip, os bytes já são o JSON.
            .gzip(false)
            .connectTimeout(TIMEOUT_MS)
            .readTimeout(TIMEOUT_MS)
            .throwStatusCodeException(false)
            .connect { req ->
                val conn = req.connection as HttpURLConnection
                status = conn.responseCode
                val stream = if (status >= 400) conn.errorStream else conn.inputStream
                stream?.readBytes()?.toString(StandardCharsets.UTF_8) ?: ""
            }
    } catch (e: Exception) {
        val detail = if (e is SocketTimeoutException) "sem resposta em ${TIMEOUT_MS / 1000} s" else (e.message ?: e.javaClass.simpleName)
        TrackerLog.error("GET $url falhou: $detail")
        throw NetworkError(url, detail)
    }
    TrackerLog.info("GET $url → $status (${System.currentTimeMillis() - started} ms)")
    if (status !in 200..299) {
        TrackerLog.error("Corpo da resposta $status: ${body.take(2000)}")
        throw UsageError(status, url, body)
    }
    return try {
        JsonParser.parseString(body).asJsonObject
    } catch (e: Exception) {
        // Só tamanho e tipo no log: o corpo pode ter dados da conta.
        TrackerLog.warn("Resposta de $url não é um objeto JSON (${body.length} caracteres, começa com ${body.take(1).map { it.code }}): ${e.javaClass.simpleName}")
        JsonObject()
    }
}

/** Total de AI credits do usuário num dia UTC (yyyy-mm-dd). */
fun fetchDailyTotal(cfg: Config, token: String, user: String, date: String): DailyTotal {
    val (year, month, day) = date.split("-")
    val params = mutableListOf("year=${year.toInt()}", "month=${month.toInt()}", "day=${day.toInt()}")
    // No escopo pessoal o usuário já está no caminho da URL.
    if (cfg.scope != Scope.USER || cfg.apiUrl.isNotEmpty()) params += "user=${URLEncoder.encode(user, StandardCharsets.UTF_8)}"
    val endpoint = resolveEndpoint(cfg)
    val url = endpoint + (if ('?' in endpoint) "&" else "?") + params.joinToString("&")

    val body = githubGet(url, token)
    val items = body.get("usageItems")
    if (items == null || !items.isJsonArray) {
        // Resposta 200 em formato inesperado costuma indicar apiUrl apontando para outro endpoint.
        TrackerLog.warn("Resposta sem \"usageItems\"; campos recebidos: ${body.keySet().joinToString(", ").ifEmpty { "(nenhum)" }}")
    }
    var credits = 0.0
    var amount = 0.0
    val byModel = LinkedHashMap<String, Totals>()
    for (el in items?.takeIf { it.isJsonArray }?.asJsonArray ?: emptyList()) {
        val item = el.asJsonObject
        val q = item.num("grossQuantity") ?: 0.0
        val a = item.num("grossAmount") ?: (q * (item.num("pricePerUnit") ?: 0.01))
        credits += q
        amount += a
        val m = item.str("model") ?: item.str("sku") ?: "(desconhecido)"
        val t = byModel.getOrPut(m) { Totals() }
        t.credits += q
        t.amount += a
    }
    val detail = byModel.entries.joinToString(", ") { "${it.key}=${"%.2f".format(it.value.credits)}" }
    TrackerLog.debug("$date ($user): ${items?.takeIf { it.isJsonArray }?.asJsonArray?.size() ?: 0} itens, ${"%.2f".format(credits)} créditos${if (detail.isNotEmpty()) " ($detail)" else ""}")
    return DailyTotal(credits, amount, byModel)
}

/** Login do dono do token (fallback quando não há usuário configurado). */
fun fetchTokenOwner(token: String): String = githubGet("https://api.github.com/user", token).str("login")
    ?: throw IllegalStateException("A API não informou o login do dono do token.")

fun JsonObject.num(key: String): Double? {
    val v = get(key) ?: return null
    return if (v.isJsonPrimitive && v.asJsonPrimitive.isNumber) v.asDouble
    else if (v.isJsonPrimitive && v.asJsonPrimitive.isString) v.asString.toDoubleOrNull()
    else null
}

fun JsonObject.str(key: String): String? {
    val v = get(key) ?: return null
    return if (v.isJsonPrimitive) v.asString.trim().ifEmpty { null } else null
}
