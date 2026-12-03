#!/usr/bin/env python3
"""
copilot_sessao_dump.py - extrai TUDO o que o GitHub Copilot (VS Code) persiste em disco
para uma sessao de chat/agente. Somente leitura: copia os bancos para uma pasta temporaria
antes de abrir, entao nao trava nem altera nada do VS Code.

Requer apenas Python 3.8+ (biblioteca padrao).

Uso:
  python copilot_sessao_dump.py --list                 # lista as sessoes mais recentes
  python copilot_sessao_dump.py --agentes              # quais agentes/subagentes foram usados (todas as sessoes)
  python copilot_sessao_dump.py                        # extrai a sessao mais recente com turnos
  python copilot_sessao_dump.py --session <id>         # extrai uma sessao especifica
  python copilot_sessao_dump.py --last 5               # extrai as 5 sessoes mais recentes
  python copilot_sessao_dump.py --out C:/saida         # pasta de saida (padrao: ./copilot-dump-<data>)
  python copilot_sessao_dump.py --base "<pasta Code>"  # se o VS Code estiver em outro lugar

Saida (por sessao):
  RESUMO.md                 visao geral: metadados, agentes, modelo, creditos, arquivos, alertas
  tabelas/<banco>/<t>.json  todas as linhas de todas as tabelas (JSON decodificado quando possivel)
  arquivos/                 before/after de cada arquivo editado pelo agente
  terminal/                 saida de cada comando rodado no terminal pelo agente
  session-state/<id>/       log de eventos do Copilot SDK (~/.copilot/session-state): prompts,
                            contexto completo enviado ao modelo, ferramentas, hooks, uso
  git_checkpoints.txt       refs refs/agents/<sessao>/checkpoints criadas no repositorio
  ALERTAS_SEGREDOS.md       possiveis segredos (tokens, senhas, chaves) encontrados, mascarados

ATENCAO: a pasta de saida contem o conteudo bruto das conversas (incluindo eventuais
segredos). Trate-a como sensivel e apague quando terminar.

O formato e interno do VS Code e muda entre versoes. O script le as tabelas de forma
generica (sqlite_master), entao tabelas novas/renomeadas tambem sao extraidas.
"""
import argparse
import base64
import datetime as dt
import json
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
from urllib.parse import unquote
from pathlib import Path


# ---------------------------------------------------------------- localizacao

def code_bases(explicit=None):
    if explicit:
        return [Path(explicit)]
    home = Path.home()
    if sys.platform.startswith("win"):
        root = Path(os.environ.get("APPDATA", home / "AppData/Roaming"))
    elif sys.platform == "darwin":
        root = home / "Library/Application Support"
    else:
        root = Path(os.environ.get("XDG_CONFIG_HOME", home / ".config"))
    names = ["Code", "Code - Insiders", "VSCodium", "Cursor"]
    return [root / n for n in names if (root / n).is_dir()]


# ---------------------------------------------------------------- sqlite seguro

class Snap:
    """Copia db + -wal + -shm para um temporario e abre de la (consistente, sem lock)."""

    def __init__(self, path: Path):
        self.path = path
        self.tmp = tempfile.mkdtemp(prefix="cpdump-")
        dst = Path(self.tmp) / path.name
        for suf in ("", "-wal", "-shm"):
            src = Path(str(path) + suf)
            if src.exists():
                shutil.copy2(src, str(dst) + suf)
        self.conn = sqlite3.connect(str(dst))
        self.conn.text_factory = bytes  # decodificamos manualmente (texto pode ter bytes invalidos)

    def tables(self):
        q = "select name from sqlite_master where type='table' and name not like 'sqlite_%'"
        return [r[0].decode() for r in self.conn.execute(q)]

    def rows(self, table, where="", params=()):
        cur = self.conn.execute(f'select * from "{table}" {where}', params)
        cols = [d[0] for d in cur.description]
        for r in cur:
            yield dict(zip(cols, r))

    def close(self):
        self.conn.close()
        shutil.rmtree(self.tmp, ignore_errors=True)


def to_text(v):
    if isinstance(v, (bytes, bytearray)):
        try:
            return bytes(v).decode("utf-8")
        except UnicodeDecodeError:
            return None
    return v


def clean(v):
    """Converte um valor do sqlite em algo serializavel; JSON embutido vira objeto."""
    if isinstance(v, (bytes, bytearray)):
        t = to_text(v)
        if t is None:
            return {"_binario_base64": base64.b64encode(bytes(v)).decode(), "_bytes": len(v)}
        v = t
    if isinstance(v, str) and v[:1] in "{[":
        try:
            return json.loads(v)
        except ValueError:
            pass
    return v


def clean_row(r):
    return {k: clean(v) for k, v in r.items()}


# ---------------------------------------------------------------- deteccao de segredos

SECRET_PATTERNS = [
    ("GitHub token", r"\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{30,}"),
    ("GitHub PAT fine-grained", r"\bgithub_pat_[A-Za-z0-9_]{40,}"),
    ("AWS access key", r"\b(?:AKIA|ASIA)[0-9A-Z]{16}\b"),
    ("Chave privada", r"-----BEGIN [A-Z ]*PRIVATE KEY-----"),
    ("JWT", r"\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}"),
    ("Bearer", r"(?i)\bbearer\s+[A-Za-z0-9._~+/=-]{20,}"),
    ("OpenAI/Anthropic key", r"\bsk-(?:ant-|proj-)?[A-Za-z0-9_-]{20,}"),
    ("Google API key", r"\bAIza[0-9A-Za-z_-]{35}\b"),
    ("Slack token", r"\bxox[abprs]-[A-Za-z0-9-]{10,}"),
    ("Azure/conn string", r"(?i)(?:AccountKey|SharedAccessKey|Password|Pwd)\s*=\s*[^;\s\"']{6,}"),
    ("URL com credencial", r"\b[a-z][a-z0-9+.-]*://[^\s:/@\"']+:[^\s@/\"']{3,}@"),
    ("Atribuicao de segredo", r"(?i)\b(?:password|passwd|senha|secret|api[_-]?key|token|client[_-]?secret)\b\s*[:=]\s*[\"']?[^\s\"',;]{6,}"),
]
SECRET_RE = [(n, re.compile(p)) for n, p in SECRET_PATTERNS]


def mask(s):
    s = s.strip()
    return s if len(s) <= 8 else f"{s[:4]}…{s[-3:]} ({len(s)} chars)"


def scan_secrets(text, where, out):
    if not isinstance(text, str) or len(text) < 8:
        return
    for name, rx in SECRET_RE:
        for m in rx.finditer(text):
            out.append({"tipo": name, "onde": where, "valor": mask(m.group(0))})


def walk_strings(obj):
    if isinstance(obj, str):
        yield obj
    elif isinstance(obj, dict):
        for v in obj.values():
            yield from walk_strings(v)
    elif isinstance(obj, list):
        for v in obj:
            yield from walk_strings(v)


# ---------------------------------------------------------------- utilidades

def safe_name(s, maxlen=120):
    s = re.sub(r"[^\w.\-]+", "_", str(s))
    return s[-maxlen:] or "x"


def iso(ts):
    return dt.datetime.fromtimestamp(ts).strftime("%Y-%m-%d %H:%M:%S")


def session_mtime(d: Path):
    ts = [p.stat().st_mtime for p in d.glob("session.db*")]
    return max(ts) if ts else d.stat().st_mtime


def quick_info(db: Path):
    info = {"turnos": 0, "titulo": "", "modelo": "", "pasta": ""}
    try:
        s = Snap(db)
        try:
            tabs = s.tables()
            if "turns" in tabs:
                info["turnos"] = s.conn.execute("select count(*) from turns").fetchone()[0]
            if "session_metadata" in tabs:
                for r in s.rows("session_metadata"):
                    k = to_text(r.get("key")) or ""
                    v = to_text(r.get("value")) or ""
                    if k == "customTitle":
                        info["titulo"] = v.strip('"')
                    elif k == "copilot.model":
                        try:
                            m = json.loads(v)
                            info["modelo"] = m.get("id", v) if isinstance(m, dict) else str(m)
                        except ValueError:
                            info["modelo"] = v.strip('"')
                    elif k == "copilot.workingDirectory":
                        info["pasta"] = unquote(v.strip('"'))
        finally:
            s.close()
    except sqlite3.Error as e:
        info["erro"] = str(e)
    return info


def all_sessions(bases):
    out = []
    for b in bases:
        root = b / "agentSessionData"
        if root.is_dir():
            for d in root.iterdir():
                if (d / "session.db").exists():
                    out.append((session_mtime(d), d))
    out.sort(reverse=True)
    return out


# ---------------------------------------------------------------- extracao

def dump_db(snap: Snap, label, outdir: Path, secrets, where=None, params=()):
    """Grava todas as tabelas (ou as linhas filtradas por `where`) em JSON. Retorna {tabela: n}."""
    counts = {}
    tdir = outdir / "tabelas" / label
    for t in snap.tables():
        if t.startswith("search_index_"):  # estruturas internas do FTS5 (o conteudo esta em search_index)
            continue
        w = ""
        if where:
            w = where(snap, t)
            if w is None:
                continue
        try:
            rows = [clean_row(r) for r in snap.rows(t, w, params if w else ())]
        except sqlite3.Error as e:
            rows = [{"_erro": str(e)}]
        counts[t] = len(rows)
        if not rows:
            continue
        tdir.mkdir(parents=True, exist_ok=True)
        (tdir / f"{t}.json").write_text(
            json.dumps(rows, ensure_ascii=False, indent=2, default=str), encoding="utf-8")
        for i, r in enumerate(rows):
            for s in walk_strings(r):
                scan_secrets(s, f"{label}/{t} linha {i}", secrets)
    return counts


def export_files(snap: Snap, outdir: Path):
    """Exporta before/after de file_edits e a saida de terminal_outputs como arquivos legiveis."""
    tabs = snap.tables()
    edits, terms = [], []
    if "file_edits" in tabs:
        fdir = outdir / "arquivos"
        for i, r in enumerate(snap.rows("file_edits")):
            path = to_text(r.get("file_path")) or f"arquivo{i}"
            base = f"{i:03d}_{safe_name(Path(path).name)}"
            fdir.mkdir(parents=True, exist_ok=True)
            for col in ("before_content", "after_content"):
                v = r.get(col)
                if v is None:
                    continue
                (fdir / f"{base}.{col.split('_')[0]}").write_bytes(bytes(v) if isinstance(v, (bytes, bytearray)) else str(v).encode())
            edits.append({"arquivo": path, "tipo": to_text(r.get("edit_type")),
                          "turno": to_text(r.get("turn_id")), "ferramenta": to_text(r.get("tool_call_id"))})
    if "terminal_outputs" in tabs:
        tdir = outdir / "terminal"
        for i, r in enumerate(snap.rows("terminal_outputs")):
            tdir.mkdir(parents=True, exist_ok=True)
            v = r.get("output") or b""
            name = f"{i:03d}_{safe_name(to_text(r.get('tool_call_id')) or 'cmd', 60)}.txt"
            (tdir / name).write_bytes(bytes(v) if isinstance(v, (bytes, bytearray)) else str(v).encode())
            terms.append(name)
    return edits, terms


def summarize_session(snap: Snap):
    meta, usage, credits = {}, [], 0.0
    tabs = snap.tables()
    if "session_metadata" in tabs:
        for r in snap.rows("session_metadata"):
            k = to_text(r.get("key"))
            meta[k] = clean(r.get("value"))
    if "turn_usage" in tabs:
        for r in snap.rows("turn_usage"):
            u = clean(r.get("usage"))
            nano = 0
            if isinstance(u, dict):
                nano = ((u.get("_meta") or {}).get("copilotUsage") or {}).get("totalNanoAiu") or 0
            credits += nano / 1e9
            usage.append((to_text(r.get("turn_id")), nano / 1e9))
    tools = {}
    if "tool_result_resources" in tabs:
        for r in snap.rows("tool_result_resources"):
            n = to_text(r.get("name")) or "?"
            tools[n] = tools.get(n, 0) + 1
    return meta, usage, credits, tools


def dump_related(path: Path, label, ids, outdir, secrets):
    if not path.exists():
        return {}
    snap = Snap(path)
    try:
        counts = {}
        for t in snap.tables():
            if t.startswith("search_index_") or t == "search_index":
                continue
            cols = [r[1].decode() if isinstance(r[1], bytes) else r[1]
                    for r in snap.conn.execute(f'pragma table_info("{t}")')]
            conds = " or ".join(f'cast("{c}" as text) like ?' for c in cols for _ in ids)
            params = tuple(f"%{i}%" for c in cols for i in ids)
            try:
                rows = [clean_row(r) for r in snap.rows(t, f"where {conds}", params)]
            except sqlite3.Error as e:
                rows = [{"_erro": str(e)}]
            if rows:
                d = outdir / "tabelas" / label
                d.mkdir(parents=True, exist_ok=True)
                (d / f"{t}.json").write_text(json.dumps(rows, ensure_ascii=False, indent=2, default=str), encoding="utf-8")
                counts[t] = len(rows)
                for i, r in enumerate(rows):
                    for s in walk_strings(r):
                        scan_secrets(s, f"{label}/{t} linha {i}", secrets)
        return counts
    finally:
        snap.close()


def extract(session_dir: Path, base: Path, outroot: Path, copilot_store_all: bool):
    sid = session_dir.name
    outdir = outroot / safe_name(sid)
    outdir.mkdir(parents=True, exist_ok=True)
    secrets = []
    db = session_dir / "session.db"

    snap = Snap(db)
    try:
        counts = dump_db(snap, "session.db", outdir, secrets)
        edits, terms = export_files(snap, outdir)
        meta, usage, credits, tools = summarize_session(snap)
        turn_ids = [to_text(r[0]) for r in snap.conn.execute("select id from turns")] if "turns" in snap.tables() else []
    finally:
        snap.close()

    # bancos globais: so as linhas relacionadas a esta sessao
    ids = [sid]
    rel = {}
    rel["agent-host.db"] = dump_related(base / "User/globalStorage/agent-host.db", "agent-host.db", ids, outdir, secrets)

    # session-store do Copilot Chat: ids nao batem com agentSessionData; casamos por pasta de trabalho
    store = base / "User/globalStorage/github.copilot-chat/session-store.db"
    wd = meta.get("copilot.workingDirectory")
    wd_path = None
    if isinstance(wd, str):
        wd_path = unquote(re.sub(r"^file://", "", wd))
        if re.match(r"^/[A-Za-z]:", wd_path):  # /e:/... no Windows
            wd_path = wd_path[1:]
        wd_path = wd_path.replace("/", os.sep)
    if store.exists():
        if copilot_store_all:
            s = Snap(store)
            try:
                rel["copilot-chat/session-store.db (completo)"] = dump_db(s, "copilot-chat_session-store.db", outdir, secrets)
            finally:
                s.close()
        elif wd_path:
            rel["copilot-chat/session-store.db (mesma pasta)"] = dump_related(
                store, "copilot-chat_session-store.db", [wd_path.rstrip(os.sep)], outdir, secrets)

    # log de eventos do Copilot SDK (onde ficam os prompts e o contexto enviado ao modelo)
    events = export_event_logs(sdk_session_ids(outdir, sid), outdir, secrets)
    refs = git_checkpoints(wd_path, sid)
    if refs:
        (outdir / "git_checkpoints.txt").write_text("\n".join(refs) + "\n", encoding="utf-8")

    # ---------------- RESUMO.md
    L = []
    L.append(f"# Sessão `{sid}`\n")
    L.append(f"- Origem: `{db}`")
    L.append(f"- Última modificação: {iso(session_mtime(session_dir))}")
    L.append(f"- Turnos (pedidos): {len(turn_ids)}")
    L.append(f"- Créditos (soma de totalNanoAiu/1e9): {credits:.4f}\n")

    L.append("## Metadados da sessão (session_metadata)\n")
    destaque = ["customTitle", "copilot.model", "configValues", "agentHost.chatConfigValues",
                "copilot.workingDirectory", "copilot.project.displayName", "agentHost.git",
                "copilot.customizationDirectory", "customizationEnablement", "vscode.session.initiator"]
    for k in destaque:
        if k in meta:
            L.append(f"- **{k}**: `{json.dumps(meta[k], ensure_ascii=False)[:400]}`")
    outros = sorted(k for k in meta if k not in destaque)
    if outros:
        L.append(f"- outras chaves: {', '.join('`'+k+'`' for k in outros)}")
    L.append("")

    L.append("## O que foi gravado — linhas por tabela\n")
    L.append("| Banco | Tabela | Linhas |\n|---|---|---|")
    for t, n in sorted(counts.items()):
        L.append(f"| session.db | {t} | {n} |")
    for b, c in rel.items():
        for t, n in sorted(c.items()):
            L.append(f"| {b} | {t} | {n} |")
    L.append("")

    if tools:
        L.append("## Ferramentas cujo resultado foi persistido (tool_result_resources)\n")
        for n, c in sorted(tools.items(), key=lambda x: -x[1]):
            L.append(f"- `{n}`: {c}")
        L.append("")
    if edits:
        L.append(f"## Arquivos editados pelo agente ({len(edits)}) — conteúdo antes/depois em `arquivos/`\n")
        for e in edits:
            L.append(f"- `{e['arquivo']}` ({e['tipo']})")
        L.append("")
    if terms:
        L.append(f"## Saídas de terminal gravadas ({len(terms)}) — em `terminal/`\n")
    for ev in events:
        L.append(f"## Log de eventos do Copilot SDK — `session-state/{ev['id']}/`\n")
        L.append("Aqui ficam o prompt original, o prompt transformado (com instruções, contexto do workspace "
                 "e lembretes de sistema) e `model.messages_snapshot` = o contexto inteiro enviado ao modelo.\n")
        for m in ev["mensagens"]:
            L.append(f"- mensagem do usuário: `{m.replace('`', chr(39))}`")
        L.append(f"- snapshots completos do contexto enviado ao modelo: {ev['snapshots']}")
        if ev["ferramentas"]:
            L.append("- ferramentas chamadas: " + ", ".join(f"`{k}`×{v}" for k, v in ev["ferramentas"].items()))
        L.append("- tipos de evento: " + ", ".join(f"`{k}`×{v}" for k, v in sorted(ev["tipos"].items())))
        L.append("")
        ag = ev["agentes"]
        L.append("### Agentes usados nesta sessão\n")
        if ag["modos"]:
            L.append(f"- modo do agente: {', '.join('`'+m+'`' for m in ag['modos'])}")
        for name, m in ag["metricas"].items():
            mods = ", ".join(f"{k}×{v}" for k, v in m["modelos"].items())
            L.append(f"- **{name}**: {m['creditos']:.4f} créditos, {m['api_ms']/1000:.1f}s de API, modelos: {mods}")
        for name, a in ag["agentes"].items():
            L.append(f"- subagente **{name}** ({a['exibicao']}): {a['invocacoes']} invocação(ões), "
                     f"modelos {', '.join(a['modelos']) or '-'}, ferramentas {', '.join(a['ferramentas']) or '-'}"
                     + (f", {a['falhas']} falha(s)" if a["falhas"] else ""))
            if a["descricao"]:
                L.append(f"  - {a['descricao']}")
        if not ag["agentes"] and not ag["metricas"]:
            L.append("- nenhum registro de agente no log")
        L.append("")
    disp = agent_files(wd_path)
    if disp:
        L.append("## Agentes e instruções definidos no projeto (disponíveis, não necessariamente usados)\n")
        L.extend(f"- `{p}`" for p in disp)
        L.append("")
    if refs:
        L.append(f"## Checkpoints git no repositório ({len(refs)}) — `git_checkpoints.txt`\n")
        L.append(f"O agente grava um commit por turno em `refs/agents/{sid}/...` no próprio repositório "
                 "(não aparece em `git log`, mas vai para `git push --mirror`/backups do .git).\n")
    if usage:
        L.append("## Créditos por turno (turn_usage)\n")
        for tid, c in usage:
            L.append(f"- `{tid}`: {c:.4f}")
        L.append("")
    L.append(f"## Possíveis segredos encontrados: {len(secrets)}\n")
    L.append("Ver `ALERTAS_SEGREDOS.md`." if secrets else "Nenhum padrão conhecido encontrado (não é garantia).")
    (outdir / "RESUMO.md").write_text("\n".join(L) + "\n", encoding="utf-8")

    if secrets:
        S = ["# Possíveis segredos persistidos (valores mascarados)\n",
             "| Tipo | Onde | Valor |", "|---|---|---|"]
        seen = set()
        for s in secrets:
            key = (s["tipo"], s["onde"], s["valor"])
            if key not in seen:
                seen.add(key)
                S.append(f"| {s['tipo']} | {s['onde']} | `{s['valor']}` |")
        (outdir / "ALERTAS_SEGREDOS.md").write_text("\n".join(S) + "\n", encoding="utf-8")

    return outdir, len(turn_ids), credits, len(secrets)


def sdk_session_ids(outdir: Path, sid):
    """IDs do Copilot SDK/CLI ligados a esta sessao (chats_v2.provider_data.sdkSessionId)."""
    ids = {sid}
    f = outdir / "tabelas" / "agent-host.db" / "chats_v2.json"
    if f.exists():
        for r in json.loads(f.read_text(encoding="utf-8")):
            pd = r.get("provider_data")
            if isinstance(pd, dict) and pd.get("sdkSessionId"):
                ids.add(pd["sdkSessionId"])
    return ids


def export_event_logs(ids, outdir: Path, secrets):
    """~/.copilot/session-state/<id>/: events.jsonl (prompts, contexto enviado ao modelo, ferramentas,
    hooks, uso), workspace.yaml, checkpoints/, files/, research/. Copia tudo e resume os eventos."""
    root = Path.home() / ".copilot" / "session-state"
    found = []
    for i in sorted(ids):
        src = root / i
        if not src.is_dir():
            continue
        dst = outdir / "session-state" / i
        shutil.copytree(src, dst, dirs_exist_ok=True,
                        ignore=shutil.ignore_patterns("*.lock", "*.hold"))
        ev = src / "events.jsonl"
        types, users, tools, snaps = {}, [], {}, 0
        if ev.exists():
            with open(ev, encoding="utf-8", errors="replace") as fh:
                for n, line in enumerate(fh):
                    try:
                        e = json.loads(line)
                    except ValueError:
                        continue
                    t = e.get("type", "?")
                    types[t] = types.get(t, 0) + 1
                    d = e.get("data") or {}
                    if t == "user.message":
                        users.append(str(d.get("content", ""))[:300])
                    if t.startswith("tool.") and isinstance(d, dict):
                        nm = d.get("toolName") or d.get("name")
                        if nm:
                            tools[nm] = tools.get(nm, 0) + 1
                    if t == "model.messages_snapshot":
                        snaps += 1
                    for s in walk_strings(e):
                        scan_secrets(s, f"session-state/{i}/events.jsonl linha {n}", secrets)
        found.append({"id": i, "tipos": types, "mensagens": users, "ferramentas": tools, "snapshots": snaps,
                      "agentes": scan_agents(ev)})
    return found


# ---------------------------------------------------------------- agentes

def scan_agents(events_path: Path):
    """Agentes/subagentes usados numa sessao, a partir do events.jsonl do Copilot SDK.

    Fontes:
      subagent.selected   agente escolhido (nome, ferramentas permitidas)
      subagent.started    invocacao (nome, descricao, modelo, origem do modelo, toolCallId)
      subagent.completed  fim da invocacao
      subagent.failed     falha (se existir)
      session.shutdown / session.usage_checkpoint -> data.agentMetrics: consumo por agente
      permission.requested / assistant.turn_start -> agentMode (interactive, autopilot, ...)
    """
    agents, calls, modes, metrics, snap_by_id = {}, [], set(), {}, {}
    open_calls = {}
    if not events_path or not events_path.exists():
        return {"agentes": agents, "invocacoes": calls, "modos": [], "metricas": metrics}

    def ag(name):
        return agents.setdefault(name, {"nome": name, "exibicao": "", "descricao": "", "modelos": set(),
                                        "ferramentas": set(), "invocacoes": 0, "selecionado": 0,
                                        "falhas": 0, "primeiro_uso": None, "ultimo_uso": None})

    with open(events_path, encoding="utf-8", errors="replace") as fh:
        for line in fh:
            try:
                e = json.loads(line)
            except ValueError:
                continue
            t = e.get("type", "")
            d = e.get("data") or {}
            ts = e.get("timestamp")
            if not isinstance(d, dict):
                continue
            if d.get("agentMode"):
                modes.add(d["agentMode"])
            if t.startswith("subagent.") and d.get("agentName"):
                a = ag(d["agentName"])
                a["exibicao"] = d.get("agentDisplayName") or a["exibicao"]
                a["descricao"] = d.get("agentDescription") or a["descricao"]
                if d.get("model"):
                    a["modelos"].add(d["model"])
                a["ferramentas"].update(d.get("tools") or [])
                a["primeiro_uso"] = a["primeiro_uso"] or ts
                a["ultimo_uso"] = ts or a["ultimo_uso"]
                cid = d.get("toolCallId") or e.get("agentId")
                if t == "subagent.selected":
                    a["selecionado"] += 1
                elif t == "subagent.started":
                    a["invocacoes"] += 1
                    open_calls[cid] = {"agente": d["agentName"], "inicio": ts, "fim": None,
                                       "modelo": d.get("model"), "origem_modelo": d.get("modelSelectionSource"),
                                       "modo": d.get("executionMode"), "status": "iniciado", "toolCallId": cid}
                    calls.append(open_calls[cid])
                elif t in ("subagent.completed", "subagent.failed"):
                    c = open_calls.get(cid)
                    if c:
                        c["fim"], c["status"] = ts, t.split(".")[1]
                    if t == "subagent.failed":
                        a["falhas"] += 1
            if t in ("session.shutdown", "session.usage_checkpoint") and isinstance(d.get("agentMetrics"), dict):
                for name, m in d["agentMetrics"].items():  # cumulativo: o ultimo evento vale
                    if not isinstance(m, dict):
                        continue
                    # subagentes vem indexados pelo id da chamada (call_...); agrupamos pelo nome
                    snap_by_id[name] = {
                        "nome": m.get("agentName") or name,
                        "creditos": (m.get("totalNanoAiu") or 0) / 1e9,
                        "api_ms": m.get("totalApiDurationMs") or 0,
                        "modelos": {mn: (mm.get("requests") or {}).get("count", 0)
                                    for mn, mm in (m.get("modelMetrics") or {}).items() if isinstance(mm, dict)},
                    }
    for v in snap_by_id.values():
        m = metrics.setdefault(v["nome"], {"nome": v["nome"], "creditos": 0.0, "api_ms": 0, "modelos": {}})
        m["creditos"] += v["creditos"]
        m["api_ms"] += v["api_ms"]
        for mn, c in v["modelos"].items():
            m["modelos"][mn] = m["modelos"].get(mn, 0) + c
    for a in agents.values():
        a["modelos"], a["ferramentas"] = sorted(a["modelos"]), sorted(a["ferramentas"])
    return {"agentes": agents, "invocacoes": calls, "modos": sorted(modes), "metricas": metrics}


def agent_files(workdir):
    """Agentes personalizados definidos no projeto (disponiveis, nao necessariamente usados)."""
    if not workdir or not Path(workdir).is_dir():
        return []
    w = Path(workdir)
    pats = [".github/agents/*.agent.md", ".github/agents/*.md", ".github/chatmodes/*.chatmode.md",
            ".github/prompts/*.prompt.md", ".github/instructions/*.instructions.md",
            ".github/copilot-instructions.md", "AGENTS.md", ".vscode/mcp.json"]
    out = set()
    for p in pats:
        out.update(str(x.relative_to(w)) for x in w.glob(p))
    return sorted(out)


def agents_report(outroot: Path):
    """--agentes: varre TODAS as sessoes em ~/.copilot/session-state e consolida os agentes usados."""
    root = Path.home() / ".copilot" / "session-state"
    if not root.is_dir():
        sys.exit(f"{root} não existe (nenhum log de eventos do Copilot SDK nesta máquina).")
    total = {}
    rows = []
    for d in sorted(root.iterdir()):
        ev = d / "events.jsonl"
        if not ev.exists():
            continue
        cwd = ""
        ws = d / "workspace.yaml"
        if ws.exists():
            m = re.search(r"^cwd:\s*(.+)$", ws.read_text(encoding="utf-8", errors="replace"), re.M)
            cwd = m.group(1).strip() if m else ""
        r = scan_agents(ev)
        names = set(r["agentes"]) | {k for k in r["metricas"] if k != "main"}
        for name in names:
            a = r["agentes"].get(name, {})
            mt = r["metricas"].get(name, {})
            t = total.setdefault(name, {"exibicao": "", "descricao": "", "sessoes": 0, "invocacoes": 0,
                                        "creditos": 0.0, "modelos": set(), "pastas": set(), "ultimo": ""})
            t["exibicao"] = a.get("exibicao") or t["exibicao"]
            t["descricao"] = a.get("descricao") or t["descricao"]
            t["sessoes"] += 1
            t["invocacoes"] += a.get("invocacoes", 0)
            t["creditos"] += mt.get("creditos", 0.0)
            t["modelos"].update(a.get("modelos", []))
            t["modelos"].update(mt.get("modelos", {}).keys())
            if cwd:
                t["pastas"].add(cwd)
            t["ultimo"] = max(t["ultimo"], a.get("ultimo_uso") or "")
            for c in r["invocacoes"]:
                if c["agente"] == name:
                    rows.append([d.name, cwd, name, c["inicio"] or "", c["fim"] or "", c["status"],
                                 c["modelo"] or "", c["origem_modelo"] or ""])
        if "main" in r["metricas"]:
            t = total.setdefault("main", {"exibicao": "Agente principal", "descricao": "", "sessoes": 0,
                                          "invocacoes": 0, "creditos": 0.0, "modelos": set(),
                                          "pastas": set(), "ultimo": ""})
            t["sessoes"] += 1
            t["creditos"] += r["metricas"]["main"]["creditos"]
            t["modelos"].update(r["metricas"]["main"]["modelos"].keys())
            if cwd:
                t["pastas"].add(cwd)

    outroot.mkdir(parents=True, exist_ok=True)
    import csv
    with open(outroot / "agentes_invocacoes.csv", "w", newline="", encoding="utf-8-sig") as fh:
        w = csv.writer(fh, delimiter=";")
        w.writerow(["sessao", "pasta", "agente", "inicio", "fim", "status", "modelo", "origem_modelo"])
        w.writerows(rows)
    L = ["# Agentes usados (todas as sessões em ~/.copilot/session-state)\n",
         "| Agente | Nome exibido | Sessões | Invocações | Créditos | Modelos | Último uso |",
         "|---|---|---|---|---|---|---|"]
    for name, t in sorted(total.items(), key=lambda x: -x[1]["sessoes"]):
        L.append(f"| `{name}` | {t['exibicao']} | {t['sessoes']} | {t['invocacoes']} | {t['creditos']:.2f} | "
                 f"{', '.join(sorted(t['modelos']))} | {t['ultimo'][:19]} |")
    L.append("\n## Descrição e pastas onde cada agente rodou\n")
    for name, t in sorted(total.items()):
        L.append(f"### `{name}`\n")
        if t["descricao"]:
            L.append(f"{t['descricao']}\n")
        for p in sorted(t["pastas"]):
            L.append(f"- {p}")
        L.append("")
    L.append("Detalhe de cada invocação: `agentes_invocacoes.csv`.")
    (outroot / "AGENTES.md").write_text("\n".join(L) + "\n", encoding="utf-8")

    print(f"{'agente':28} {'sessões':>7} {'invoc.':>6} {'créditos':>9}  modelos")
    for name, t in sorted(total.items(), key=lambda x: -x[1]["sessoes"]):
        print(f"{name[:28]:28} {t['sessoes']:>7} {t['invocacoes']:>6} {t['creditos']:>9.2f}  {', '.join(sorted(t['modelos']))}")
    print(f"\nRelatório: {outroot / 'AGENTES.md'}\nInvocações: {outroot / 'agentes_invocacoes.csv'}")


def git_checkpoints(workdir, sid):
    """Refs git criadas pelo agente no repositorio (refs/agents/<sessao>/checkpoints/...)."""
    if not workdir or not Path(workdir).is_dir():
        return []
    try:
        out = subprocess.run(["git", "-C", workdir, "for-each-ref", "--format=%(objectname) %(refname)",
                              f"refs/agents/{sid}"], capture_output=True, text=True, timeout=20)
        return [l for l in out.stdout.splitlines() if l.strip()]
    except (OSError, subprocess.SubprocessError):
        return []


def dump_cli_store(outroot: Path):
    """~/.copilot (Copilot CLI / agentes em segundo plano): extrai o session-store completo."""
    p = Path.home() / ".copilot" / "session-store.db"
    if not p.exists():
        return None
    secrets = []
    out = outroot / "_copilot-cli"
    out.mkdir(parents=True, exist_ok=True)
    s = Snap(p)
    try:
        counts = dump_db(s, "copilot-cli_session-store.db", out, secrets)
    finally:
        s.close()
    lines = ["# ~/.copilot/session-store.db (Copilot CLI)\n"] + [f"- {t}: {n}" for t, n in sorted(counts.items())]
    lines.append(f"\nPossíveis segredos: {len(secrets)}")
    for x in secrets:
        lines.append(f"- {x['tipo']} em {x['onde']}: `{x['valor']}`")
    (out / "RESUMO.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return out


# ---------------------------------------------------------------- main

def main():
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except (AttributeError, ValueError):
        pass
    ap = argparse.ArgumentParser(description="Extrai o que o Copilot (VS Code) persiste por sessão.")
    ap.add_argument("--list", action="store_true", help="lista as sessões mais recentes e sai")
    ap.add_argument("--session", help="id da sessão (pasta em agentSessionData)")
    ap.add_argument("--last", type=int, default=1, help="extrai as N sessões mais recentes com turnos (padrão 1)")
    ap.add_argument("--out", help="pasta de saída")
    ap.add_argument("--base", help="pasta de dados do VS Code (ex.: %%APPDATA%%/Code)")
    ap.add_argument("--copilot-store-all", action="store_true",
                    help="extrai o session-store.db do Copilot Chat inteiro (não só a mesma pasta)")
    ap.add_argument("--agentes", action="store_true",
                    help="relatório de todos os agentes/subagentes usados em todas as sessões e sai")
    ap.add_argument("--all", action="store_true", help="em --list, mostra também sessões vazias")
    ap.add_argument("--cli", action="store_true", help="também extrai ~/.copilot/session-store.db (Copilot CLI)")
    a = ap.parse_args()

    if a.agentes:
        agents_report(Path(a.out or f"copilot-agentes-{dt.datetime.now():%Y%m%d-%H%M%S}").resolve())
        return

    bases = code_bases(a.base)
    if not bases:
        sys.exit("Pasta de dados do VS Code não encontrada. Use --base.")
    sessions = all_sessions(bases)
    if not sessions:
        sys.exit(f"Nenhuma sessão em agentSessionData sob: {', '.join(map(str, bases))}\n"
                 "(versões antigas do VS Code gravam em User/workspaceStorage/<id>/chatSessions/*.jsonl)")

    if a.list:
        print(f"{'modificada':19}  {'turnos':>6}  {'id':36}  modelo / título / pasta")
        shown = 0
        for mt, d in sessions:
            i = quick_info(d / "session.db")
            if not i["turnos"] and not a.all:
                continue
            shown += 1
            if shown > 40:
                break
            print(f"{iso(mt)}  {i['turnos']:>6}  {d.name:36}  {i['modelo']} | {i['titulo'][:40]} | {i['pasta']}")
        return

    if a.session:
        chosen = [d for _, d in sessions if d.name == a.session or a.session in d.name]
        if not chosen:
            sys.exit(f"Sessão {a.session} não encontrada (use --list).")
    else:
        chosen = []
        for _, d in sessions:
            if quick_info(d / "session.db")["turnos"] > 0:
                chosen.append(d)
            if len(chosen) >= a.last:
                break

    outroot = Path(a.out or f"copilot-dump-{dt.datetime.now():%Y%m%d-%H%M%S}").resolve()
    outroot.mkdir(parents=True, exist_ok=True)
    for d in chosen:
        base = d.parent.parent
        out, n, cr, ns = extract(d, base, outroot, a.copilot_store_all)
        print(f"[ok] {d.name}: {n} turnos, {cr:.2f} créditos, {ns} possíveis segredos -> {out}")
    if a.cli:
        p = dump_cli_store(outroot)
        print(f"[ok] Copilot CLI -> {p}" if p else "[--] ~/.copilot/session-store.db não existe")
    print(f"\nPronto. Comece por {outroot / safe_name(chosen[0].name) / 'RESUMO.md'}")
    print("ATENÇÃO: a saída contém o conteúdo bruto das conversas. Trate como sensível.")


if __name__ == "__main__":
    main()
