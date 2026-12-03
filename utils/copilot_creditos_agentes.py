#!/usr/bin/env python3
"""
copilot_creditos_agentes.py - creditos do GitHub Copilot por SESSAO e por AGENTE.

Somente leitura (copia os bancos para um temporario antes de abrir). Python 3.8+, sem dependencias.

Fontes:
  ~/.copilot/session-state/<id>/events.jsonl   agentMetrics (creditos/modelos por agente), subagent.*
  ~/.copilot/session-state/<id>/workspace.yaml pasta, repositorio, branch, nome
  <VS Code>/agentSessionData/<id>/session.db   turn_usage (creditos por turno), titulo, modelo
  <VS Code>/User/globalStorage/agent-host.db   liga a sessao do VS Code ao id do Copilot SDK

Uso:
  python copilot_creditos_agentes.py                     # tabela sessao x agente + totais por agente
  python copilot_creditos_agentes.py --desde 2026-11-01  # so sessoes a partir dessa data
  python copilot_creditos_agentes.py --pasta meu-projeto # filtra pela pasta/repositorio
  python copilot_creditos_agentes.py --agente revisor    # filtra pelo nome do agente
  python copilot_creditos_agentes.py --csv saida.csv     # exporta (separador ;, abre no Excel)
  python copilot_creditos_agentes.py --json saida.json

Creditos = totalNanoAiu / 1e9 (mesma unidade da cobranca do Copilot).
"""
import argparse
import csv
import datetime as dt
import json
import os
import re
import shutil
import sqlite3
import sys
import tempfile
from pathlib import Path
from urllib.parse import unquote


# ------------------------------------------------------------------ util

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
    return [root / n for n in ("Code", "Code - Insiders", "VSCodium") if (root / n).is_dir()]


def open_copy(path: Path):
    """Abre uma copia do banco (com -wal/-shm) para nao travar o VS Code. Devolve (conn, tmpdir)."""
    tmp = tempfile.mkdtemp(prefix="cpcred-")
    dst = Path(tmp) / path.name
    for suf in ("", "-wal", "-shm"):
        src = Path(str(path) + suf)
        if src.exists():
            shutil.copy2(src, str(dst) + suf)
    return sqlite3.connect(str(dst)), tmp


def close_copy(conn, tmp):
    conn.close()
    shutil.rmtree(tmp, ignore_errors=True)


def jload(v):
    try:
        return json.loads(v)
    except (TypeError, ValueError):
        return v


def file_uri_to_path(u):
    if not isinstance(u, str):
        return ""
    p = unquote(re.sub(r"^file://", "", u))
    if re.match(r"^/[A-Za-z]:", p):
        p = p[1:]
    return p.replace("/", os.sep)


def to_local(ts):
    """ISO (UTC) -> 'AAAA-MM-DD HH:MM' no fuso local."""
    if not ts:
        return ""
    try:
        d = dt.datetime.fromisoformat(str(ts).replace("Z", "+00:00"))
        return d.astimezone().strftime("%Y-%m-%d %H:%M")
    except ValueError:
        return str(ts)[:16]


# ------------------------------------------------------------------ Copilot SDK (events.jsonl)

def read_workspace_yaml(p: Path):
    out = {}
    if p.exists():
        for line in p.read_text(encoding="utf-8", errors="replace").splitlines():
            m = re.match(r"^(\w+):\s*(.*)$", line)
            if m:
                out[m.group(1)] = m.group(2).strip()
    return out


def read_events(p: Path):
    """Devolve {inicio, fim, modo, agentes: {nome: {creditos, api_ms, requisicoes, modelos{}, invocacoes, descricao}}}."""
    res = {"inicio": "", "fim": "", "modos": set(), "agentes": {}, "mensagens": 0}
    by_id = {}           # agentMetrics e cumulativo: o ultimo evento de cada id vale
    sub = {}             # dados de subagent.* por nome

    with open(p, encoding="utf-8", errors="replace") as fh:
        for line in fh:
            try:
                e = json.loads(line)
            except ValueError:
                continue
            t, d, ts = e.get("type", ""), e.get("data") or {}, e.get("timestamp")
            if not isinstance(d, dict):
                continue
            if ts:
                res["inicio"] = res["inicio"] or ts
                res["fim"] = ts
            if t == "session.start" and d.get("startTime"):
                res["inicio"] = d["startTime"]
            if t == "user.message" and not d.get("parentAgentTaskId"):
                res["mensagens"] += 1
            if d.get("agentMode"):
                res["modos"].add(d["agentMode"])
            if t.startswith("subagent.") and d.get("agentName"):
                s = sub.setdefault(d["agentName"], {"invocacoes": 0, "descricao": "", "exibicao": ""})
                s["descricao"] = d.get("agentDescription") or s["descricao"]
                s["exibicao"] = d.get("agentDisplayName") or s["exibicao"]
                if t == "subagent.started":
                    s["invocacoes"] += 1
            if t in ("session.shutdown", "session.usage_checkpoint") and isinstance(d.get("agentMetrics"), dict):
                for aid, m in d["agentMetrics"].items():
                    if isinstance(m, dict):
                        by_id[aid] = m

    for aid, m in by_id.items():
        name = m.get("agentName") or aid          # subagentes vem como call_<id>
        a = res["agentes"].setdefault(name, {"creditos": 0.0, "api_ms": 0, "requisicoes": 0,
                                             "modelos": {}, "invocacoes": 0, "descricao": "", "exibicao": ""})
        a["creditos"] += (m.get("totalNanoAiu") or 0) / 1e9
        a["api_ms"] += m.get("totalApiDurationMs") or 0
        for mn, mm in (m.get("modelMetrics") or {}).items():
            if not isinstance(mm, dict):
                continue
            n = (mm.get("requests") or {}).get("count", 0) or 0
            a["requisicoes"] += n
            mod = a["modelos"].setdefault(mn, {"requisicoes": 0, "creditos": 0.0})
            mod["requisicoes"] += n
            mod["creditos"] += (mm.get("totalNanoAiu") or 0) / 1e9
    for name, s in sub.items():
        a = res["agentes"].setdefault(name, {"creditos": 0.0, "api_ms": 0, "requisicoes": 0,
                                             "modelos": {}, "invocacoes": 0, "descricao": "", "exibicao": ""})
        a["invocacoes"] = s["invocacoes"]
        a["descricao"], a["exibicao"] = s["descricao"], s["exibicao"]
    if "main" in res["agentes"]:
        res["agentes"]["main"]["exibicao"] = res["agentes"]["main"]["exibicao"] or "Agente principal"
    return res


def sdk_sessions():
    root = Path.home() / ".copilot" / "session-state"
    out = {}
    if not root.is_dir():
        return out
    for d in root.iterdir():
        ev = d / "events.jsonl"
        if not ev.exists():
            continue
        ws = read_workspace_yaml(d / "workspace.yaml")
        try:
            info = read_events(ev)
        except OSError:
            continue
        out[d.name] = {"ws": ws, **info}
    return out


# ------------------------------------------------------------------ VS Code (session.db + agent-host.db)

def vscode_sessions(bases):
    """{vscode_id: {titulo, modelo, pasta, branch, creditos_turnos, turnos, sdk_ids}}"""
    out = {}
    for base in bases:
        links = {}
        ah = base / "User/globalStorage/agent-host.db"
        if ah.exists():
            try:
                conn, tmp = open_copy(ah)
                try:
                    for owner, pd in conn.execute("select owner_session_uri, provider_data from chats_v2"):
                        sid = (owner or "").split(":/")[-1]
                        pdv = jload(pd)
                        if isinstance(pdv, dict) and pdv.get("sdkSessionId"):
                            links.setdefault(sid, set()).add(pdv["sdkSessionId"])
                finally:
                    close_copy(conn, tmp)
            except sqlite3.Error:
                pass
        root = base / "agentSessionData"
        if not root.is_dir():
            continue
        for d in root.iterdir():
            db = d / "session.db"
            if not db.exists():
                continue
            try:
                conn, tmp = open_copy(db)
            except (OSError, sqlite3.Error):
                continue
            try:
                tabs = {r[0] for r in conn.execute("select name from sqlite_master where type='table'")}
                if "turn_usage" not in tabs:
                    continue
                cred, n = 0.0, 0
                for (u,) in conn.execute("select usage from turn_usage"):
                    uv = jload(u)
                    if isinstance(uv, dict):
                        cred += (((uv.get("_meta") or {}).get("copilotUsage") or {}).get("totalNanoAiu") or 0) / 1e9
                    n += 1
                if not n:
                    continue
                meta = {}
                if "session_metadata" in tabs:
                    for k, v in conn.execute("select key, value from session_metadata"):
                        meta[k] = jload(v)
                model = meta.get("copilot.model")
                git = meta.get("agentHost.git") if isinstance(meta.get("agentHost.git"), dict) else {}
                out[d.name] = {
                    "titulo": meta.get("customTitle") or "",
                    "modelo": model.get("id") if isinstance(model, dict) else (model or ""),
                    "pasta": file_uri_to_path(meta.get("copilot.workingDirectory")),
                    "branch": git.get("branchName", ""),
                    "repositorio": f"{git.get('githubOwner')}/{git.get('githubRepo')}" if git.get("githubRepo") else "",
                    "creditos_turnos": cred,
                    "turnos": n,
                    "modificada": max(x.stat().st_mtime for x in d.glob("session.db*")),
                    "sdk_ids": links.get(d.name, set()) | {d.name},
                }
            except sqlite3.Error:
                pass
            finally:
                close_copy(conn, tmp)
    return out


# ------------------------------------------------------------------ juncao

def build_rows(bases):
    sdk = sdk_sessions()
    vsc = vscode_sessions(bases)
    rows, used_sdk = [], set()

    def add(sessao, vs, s, sdk_id):
        ws = (s or {}).get("ws", {})
        base = {
            "sessao": sessao,
            "sessao_sdk": sdk_id or "",
            "origem": "VS Code" if vs else (ws.get("client_name") or "Copilot CLI"),
            "inicio": to_local((s or {}).get("inicio")) or
                      (dt.datetime.fromtimestamp(vs["modificada"]).strftime("%Y-%m-%d %H:%M") if vs else ""),
            "titulo": re.sub(r"(?:\\[rnt]|\s)+", " ",
                             str((vs or {}).get("titulo") or ws.get("name", ""))).strip().strip('"').strip(),
            "pasta": (vs or {}).get("pasta") or ws.get("cwd", ""),
            "repositorio": (vs or {}).get("repositorio") or ws.get("repository", ""),
            "branch": (vs or {}).get("branch") or ws.get("branch", ""),
            "modo": ", ".join(sorted((s or {}).get("modos", []))),
        }
        agentes = (s or {}).get("agentes") or {}
        if not agentes and vs:   # sessao sem log de eventos: so sabemos o total por turno
            agentes = {"main": {"creditos": vs["creditos_turnos"], "requisicoes": vs["turnos"], "api_ms": 0,
                                "modelos": {vs["modelo"]: {}} if vs["modelo"] else {}, "invocacoes": 0,
                                "exibicao": "Agente principal (sem log de eventos)", "descricao": ""}}
        for name, a in agentes.items():
            rows.append({**base,
                         "agente": name,
                         "agente_exibicao": a.get("exibicao", ""),
                         "invocacoes": a.get("invocacoes", 0),
                         "requisicoes": a.get("requisicoes", 0),
                         "modelos": ", ".join(a.get("modelos", {}).keys()),
                         "api_seg": round(a.get("api_ms", 0) / 1000, 1),
                         "creditos": round(a.get("creditos", 0.0), 4),
                         "creditos_vscode_turnos": round(vs["creditos_turnos"], 4) if vs and name == "main" else "",
                         })

    for vid, vs in vsc.items():
        matches = [i for i in vs["sdk_ids"] if i in sdk]
        if matches:
            for i in matches:
                used_sdk.add(i)
                add(vid, vs, sdk[i], i)
        else:
            add(vid, vs, None, None)
    for i, s in sdk.items():
        if i not in used_sdk and s.get("agentes"):
            add(i, None, s, i)
    rows.sort(key=lambda r: (r["inicio"], r["sessao"], r["agente"] != "main"), reverse=True)
    return rows


# ------------------------------------------------------------------ saida

COLS = ["inicio", "origem", "sessao", "sessao_sdk", "titulo", "repositorio", "branch", "pasta", "modo",
        "agente", "agente_exibicao", "invocacoes", "requisicoes", "modelos", "api_seg", "creditos",
        "creditos_vscode_turnos"]


def print_table(rows):
    print(f"{'início':16}  {'sessão':8}  {'título / pasta':34}  {'agente':22}  {'req':>4}  {'créditos':>9}  modelos")
    print("-" * 120)
    last = None
    for r in rows:
        same = r["sessao"] == last
        last = r["sessao"]
        t = (r["titulo"] or Path(r["pasta"]).name or "")[:34]
        print(f"{'' if same else r['inicio']:16}  {'' if same else r['sessao'][:8]:8}  {'' if same else t:34}  "
              f"{r['agente'][:22]:22}  {r['requisicoes']:>4}  {r['creditos']:>9.4f}  {r['modelos']}")

    tot = {}
    for r in rows:
        t = tot.setdefault(r["agente"], {"sessoes": set(), "creditos": 0.0, "req": 0, "inv": 0})
        t["sessoes"].add(r["sessao"])
        t["creditos"] += r["creditos"]
        t["req"] += r["requisicoes"]
        t["inv"] += r["invocacoes"]
    print("\nTotais por agente")
    print(f"{'agente':30}  {'sessões':>7}  {'invoc.':>6}  {'req':>5}  {'créditos':>10}")
    print("-" * 66)
    for name, t in sorted(tot.items(), key=lambda x: -x[1]["creditos"]):
        print(f"{name[:30]:30}  {len(t['sessoes']):>7}  {t['inv']:>6}  {t['req']:>5}  {t['creditos']:>10.4f}")
    print("-" * 66)
    print(f"{'TOTAL':30}  {len({r['sessao'] for r in rows}):>7}  {'':>6}  {'':>5}  "
          f"{sum(r['creditos'] for r in rows):>10.4f}")


def main():
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except (AttributeError, ValueError):
        pass
    ap = argparse.ArgumentParser(description="Créditos do Copilot por sessão e por agente.")
    ap.add_argument("--desde", help="AAAA-MM-DD: só sessões iniciadas a partir dessa data")
    ap.add_argument("--ate", help="AAAA-MM-DD: só sessões iniciadas até essa data (inclusive)")
    ap.add_argument("--pasta", help="filtra por trecho da pasta ou do repositório")
    ap.add_argument("--agente", help="filtra por trecho do nome do agente")
    ap.add_argument("--csv", help="exporta para CSV (separador ;)")
    ap.add_argument("--json", help="exporta para JSON")
    ap.add_argument("--base", help="pasta de dados do VS Code (padrão: detecta)")
    a = ap.parse_args()

    rows = build_rows(code_bases(a.base))
    if a.desde:
        rows = [r for r in rows if r["inicio"][:10] >= a.desde]
    if a.ate:
        rows = [r for r in rows if r["inicio"][:10] <= a.ate]
    if a.pasta:
        q = a.pasta.lower()
        rows = [r for r in rows if q in r["pasta"].lower() or q in r["repositorio"].lower()]
    if a.agente:
        q = a.agente.lower()
        rows = [r for r in rows if q in r["agente"].lower() or q in r["agente_exibicao"].lower()]
    if not rows:
        sys.exit("Nenhuma sessão encontrada com esses filtros.")

    print_table(rows)
    if a.csv:
        with open(a.csv, "w", newline="", encoding="utf-8-sig") as fh:
            w = csv.DictWriter(fh, fieldnames=COLS, delimiter=";", extrasaction="ignore")
            w.writeheader()
            for r in rows:
                w.writerow({k: (str(v).replace(".", ",") if k in ("creditos", "api_seg", "creditos_vscode_turnos")
                                else v) for k, v in r.items()})
        print(f"\nCSV: {Path(a.csv).resolve()}")
    if a.json:
        Path(a.json).write_text(json.dumps(rows, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"JSON: {Path(a.json).resolve()}")


if __name__ == "__main__":
    main()
