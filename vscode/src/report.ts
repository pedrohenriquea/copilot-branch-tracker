import { liveAuditRequests } from './poller';
import { Audit, CreditLine, ModelTotals, RequestLine, SessionLine, Store, UNKNOWN_MODEL, localDate } from './store';
import { Mode } from './usage';

/**
 * Uma auditoria manual (encerrada ou em andamento) ou uma sessão automática:
 * pedidos seguidos na mesma branch, sem pausa maior que autoGapMinutes.
 */
export interface AuditRow {
  id: string;
  kind: 'manual' | 'auto';
  label?: string;
  repo: string;
  branch: string;
  date: string;
  start: number;
  /** Ausente na auditoria manual em andamento; na sessão automática, fim do último pedido. */
  end?: number;
  reason?: SessionLine['reason'];
  credits: number;
  amount: number;
  models: ModelTotals;
  /** Auditoria manual em andamento ou sessão automática ainda dentro da pausa. */
  open: boolean;
  /** Pedidos do chat da linha, para o detalhe no painel. */
  reqIds: string[];
  promptTokens: number;
  outputTokens: number;
}

export interface ReportOptions {
  mode: Mode;
  /** Pausa, em ms, que encerra uma sessão automática. */
  gapMs: number;
  /** Regex que tira o nome da tarefa do nome da branch. */
  labelPattern?: string;
  fromDate?: string;
  now?: number;
}

const clean = (byModel: ModelTotals | undefined): ModelTotals =>
  Object.fromEntries(Object.entries(byModel ?? {}).filter(([, t]) => Math.abs(t.credits) > 1e-9));

function addModel(byModel: ModelTotals, m: string | undefined, c: number, a: number): void {
  const t = byModel[m ?? UNKNOWN_MODEL] ?? (byModel[m ?? UNKNOWN_MODEL] = { credits: 0, amount: 0 });
  t.credits += c;
  t.amount += a;
}

/** Pedidos gravados por id (o mesmo pedido pode ter sido gravado por duas janelas sem pasta). */
function requestsById(store: Store, fromDate?: string): Map<string, RequestLine> {
  const out = new Map<string, RequestLine>();
  for (const q of store.readAll<RequestLine>('requests', fromDate)) if (!out.has(q.id)) out.set(q.id, q);
  return out;
}

function withTokens(row: AuditRow, reqs: Map<string, RequestLine>): AuditRow {
  for (const id of row.reqIds) {
    const q = reqs.get(id);
    row.promptTokens += q?.pt ?? 0;
    row.outputTokens += q?.ot ?? 0;
  }
  return row;
}

/** Nome da tarefa tirado da branch (ex.: feature/PROJ-123-login → PROJ-123). */
export function labelFromBranch(branch: string, pattern?: string): string | undefined {
  if (!pattern) return undefined;
  try {
    return branch.match(new RegExp(pattern))?.[0];
  } catch {
    return undefined;
  }
}

/**
 * Auditorias manuais e sessões automáticas a partir de uma data local, mais
 * recentes primeiro. O detalhe por modelo vem das linhas de crédito; os
 * pedidos ainda não lidos na fonte entram na hora, para o número acompanhar o uso.
 */
export function auditRows(store: Store, open: Audit | undefined, opts: ReportOptions): AuditRow[] {
  const { fromDate } = opts;
  const now = opts.now ?? Date.now();
  // Pedidos de até 2 dias antes, para sessões e auditorias que começaram antes do corte.
  const reqFrom = fromDate ? localDate(new Date(new Date(fromDate + 'T12:00:00').getTime() - 2 * 86_400_000)) : undefined;
  const reqs = requestsById(store, reqFrom);
  const credits = store.readAll<CreditLine>('credits', reqFrom);

  const models = new Map<string, ModelTotals>();
  const ids = new Map<string, string[]>();
  for (const c of credits) {
    if (!c.s) continue;
    const byModel = models.get(c.s) ?? {};
    addModel(byModel, c.m, c.c, c.a);
    models.set(c.s, byModel);
    // Pedido que saiu da auditoria (descartada) tem linha negativa sem q: não entra na lista.
    if (c.q && c.c > 0) ids.set(c.s, [...(ids.get(c.s) ?? []), c.q]);
  }
  const blank = { promptTokens: 0, outputTokens: 0 };
  const rows: AuditRow[] = store.readAll<SessionLine>('sessions', fromDate).map(s => withTokens({
    id: s.id, kind: 'manual', label: s.label, repo: s.r, branch: s.b, date: s.d, start: s.start, end: s.end, reason: s.reason,
    credits: s.c, amount: s.a, models: clean(models.get(s.id)), open: false, reqIds: ids.get(s.id) ?? [], ...blank,
  }, reqs));
  if (open && (!fromDate || localDate(new Date(open.start)) >= fromDate)) {
    const live = liveAuditRequests(store, open, opts.mode);
    const byModel = models.get(open.id) ?? {};
    for (const q of live) addModel(byModel, q.m, q.c, q.c * 0.01);
    rows.push(withTokens({
      id: open.id, kind: 'manual', label: open.label, repo: open.r, branch: open.b, date: localDate(new Date(open.start)),
      start: open.start, end: open.end, credits: open.credits, amount: open.amount, models: clean(byModel), open: true,
      reqIds: [...(ids.get(open.id) ?? []), ...live.map(q => q.id)], ...blank,
    }, reqs));
  }
  rows.push(...autoSessions(store, open, credits, reqs, opts, now).filter(r => !fromDate || r.date >= fromDate));
  return rows.sort((a, b) => b.start - a.start);
}

/** Um pedido na branch dele, já gravado como crédito ou ainda esperando a leitura da fonte. */
interface Item { t: number; end: number; r: string; b: string; c: number; a: number; m?: string; q?: string; }

/**
 * Sessões automáticas: pedidos (linhas "pedido" fora de auditoria) agrupados
 * por projeto/branch, cortados quando a pausa entre eles passa de gapMs.
 */
function autoSessions(
  store: Store, open: Audit | undefined, credits: CreditLine[], reqs: Map<string, RequestLine>, opts: ReportOptions, now: number,
): AuditRow[] {
  const items: Item[] = [];
  const seen = new Set<string>();
  const endOf = (q: RequestLine | undefined, t: number) => t + (q?.ms ?? 0);
  for (const c of credits) {
    if (c.k !== 'pedido' || c.s) continue;
    if (c.q) seen.add(c.q);
    items.push({ t: c.t, end: endOf(c.q ? reqs.get(c.q) : undefined, c.t), r: c.r, b: c.b, c: c.c, a: c.a, m: c.m, q: c.q });
  }
  // No automático, pedidos ainda não lidos na fonte já aparecem na sessão (fora da auditoria aberta).
  if (opts.mode === 'auto') {
    const inAudit = new Set(open ? liveAuditRequests(store, open, 'auto').map(q => q.id) : []);
    for (const q of store.newRequests(store.readState().lastPoll ?? 0, now)) {
      if (seen.has(q.id) || inAudit.has(q.id)) continue;
      items.push({ t: q.t, end: endOf(q, q.t), r: q.r, b: q.b, c: q.c, a: q.c * 0.01, m: q.m, q: q.id });
    }
  }

  const byBranch = new Map<string, Item[]>();
  for (const it of items) {
    const key = `${it.r}\u0000${it.b}`;
    byBranch.set(key, [...(byBranch.get(key) ?? []), it]);
  }
  const rows: AuditRow[] = [];
  for (const list of byBranch.values()) {
    list.sort((x, y) => x.t - y.t);
    let cur: AuditRow | undefined;
    for (const it of list) {
      if (!cur || it.t - cur.end! > opts.gapMs) {
        cur = {
          id: `auto:${it.t}:${it.r}/${it.b}`, kind: 'auto', label: labelFromBranch(it.b, opts.labelPattern),
          repo: it.r, branch: it.b, date: localDate(new Date(it.t)), start: it.t, end: it.end,
          credits: 0, amount: 0, models: {}, open: false, reqIds: [], promptTokens: 0, outputTokens: 0,
        };
        rows.push(cur);
      }
      cur.end = Math.max(cur.end!, it.end);
      cur.credits += it.c;
      cur.amount += it.a;
      addModel(cur.models, it.m, it.c, it.a);
      if (it.q && it.c > 0) cur.reqIds.push(it.q);
    }
  }
  for (const r of rows) {
    r.open = now - r.end! <= opts.gapMs;
    r.models = clean(r.models);
    r.credits = Math.round(r.credits * 10_000) / 10_000;
    withTokens(r, reqs);
  }
  // Sessão só com compensações que se anulam não interessa.
  return rows.filter(r => Math.abs(r.credits) > 1e-9 || r.reqIds.length);
}

/** Sessão automática em andamento numa branch, se houver. */
export function openAutoSession(rows: AuditRow[], repo: string, branch: string): AuditRow | undefined {
  return rows.find(r => r.kind === 'auto' && r.open && r.repo === repo && r.branch === branch);
}

/** Créditos sem branch por data local: fora de auditoria, fora do VS Code e ajustes. */
export function outsideByDate(store: Store, fromDate?: string): Record<string, number> {
  const out: Record<string, number> = {};
  for (const c of store.readAll<CreditLine>('credits', fromDate)) {
    if (!c.s && c.k !== 'pedido') out[c.d] = (out[c.d] ?? 0) + c.c;
  }
  return out;
}

export function toCsv(rows: AuditRow[]): string {
  const esc = (v: string) => (/[",;\n]/.test(v) ? `"${v.replace(/"/g, '""')}"` : v);
  const iso = (t: number) => new Date(t - new Date(t).getTimezoneOffset() * 60_000).toISOString().slice(0, 19).replace('T', ' ');
  const lines = ['data,tipo,auditoria,projeto,branch,inicio,fim,minutos,pedidos,tokens_entrada,tokens_saida,creditos,valor_usd,encerramento,creditos_por_modelo'];
  for (const r of rows) {
    const models = Object.entries(r.models)
      .sort((a, b) => b[1].credits - a[1].credits)
      .map(([m, t]) => `${m}=${t.credits.toFixed(2)}`).join('; ');
    const ending = r.kind === 'auto' ? (r.open ? 'em andamento' : 'pausa') : r.open ? 'em andamento' : r.reason ?? 'manual';
    lines.push([
      r.date, r.kind === 'auto' ? 'automatica' : 'manual', esc(r.label ?? ''), esc(r.repo), esc(r.branch), iso(r.start), r.end ? iso(r.end) : '',
      ((((r.end ?? Date.now()) - r.start) / 60_000)).toFixed(1), r.reqIds.length, r.promptTokens, r.outputTokens,
      r.credits.toFixed(2), r.amount.toFixed(4), ending, esc(models),
    ].join(','));
  }
  return lines.join('\n') + '\n';
}
