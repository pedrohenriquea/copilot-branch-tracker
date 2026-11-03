import * as vscode from 'vscode';
import { log } from './log';
import { ModelTotals } from './store';

export type Scope = 'organization' | 'enterprise' | 'user' | 'session';
/** auto = cada pedido do chat vai para a branch da janela; manual = só auditorias iniciadas pelo usuário. */
export type Mode = 'auto' | 'manual';

export interface Config {
  scope: Scope;
  account: string;
  githubUser: string;
  apiUrl: string;
  pollMinutes: number;
  idleMinutes: number;
  lagMinutes: number;
  /** Minutos sem atividade para encerrar sozinha uma auditoria esquecida. */
  auditIdleMinutes: number;
  mode: Mode;
  /** Pausa entre pedidos na mesma branch que encerra uma sessão automática. */
  autoGapMinutes: number;
  /** Regex que tira o nome da tarefa do nome da branch (vazio = sem nome automático). */
  autoLabelPattern: string;
}

export function readConfig(): Config {
  const c = vscode.workspace.getConfiguration('copilotTracker');
  return {
    scope: c.get<Scope>('scope', 'session'),
    account: c.get<string>('account', '').trim(),
    githubUser: c.get<string>('githubUser', '').trim(),
    apiUrl: c.get<string>('apiUrl', '').trim(),
    pollMinutes: Math.max(2, c.get<number>('pollMinutes', 10)),
    idleMinutes: Math.max(1, c.get<number>('idleMinutes', 5)),
    lagMinutes: Math.max(0, c.get<number>('lagMinutes', 0)),
    auditIdleMinutes: Math.max(5, c.get<number>('auditIdleMinutes', 30)),
    mode: c.get<Mode>('mode', 'auto') === 'manual' ? 'manual' : 'auto',
    autoGapMinutes: Math.max(5, c.get<number>('autoGapMinutes', 30)),
    autoLabelPattern: c.get<string>('autoLabelPattern', '[A-Z][A-Z0-9]+-\\d+').trim(),
  };
}

export interface DailyTotal { credits: number; amount: number; byModel: ModelTotals; }

/** A API respondeu, mas com status de erro. Guarda URL e corpo para diagnóstico. */
export class UsageError extends Error {
  constructor(readonly status: number, readonly url: string, readonly body: string) {
    super(`GitHub API respondeu ${status} em ${url}`);
  }
}

/** A requisição nem chegou a ter resposta (DNS, proxy, TLS, timeout). */
export class NetworkError extends Error {
  constructor(readonly url: string, readonly detail: string) {
    super(`Falha de rede ao acessar ${url}: ${detail}`);
  }
}

const TIMEOUT_MS = 30_000;

const HEADERS = (token: string) => ({
  Accept: 'application/vnd.github+json',
  Authorization: `Bearer ${token}`,
  'X-GitHub-Api-Version': '2022-11-28',
  'User-Agent': 'copilot-branch-tracker',
});

/** URL efetiva do endpoint de uso, já com a conta aplicada. */
export function resolveEndpoint(cfg: Config): string {
  const account = encodeURIComponent(cfg.account);
  if (cfg.apiUrl) return cfg.apiUrl.split('{account}').join(account);
  // O escopo "session" não usa este endpoint; cai no padrão só para não quebrar.
  const bases: Record<string, string> = { organization: 'organizations', enterprise: 'enterprises', user: 'users' };
  const base = bases[cfg.scope] ?? 'organizations';
  return `https://api.github.com/${base}/${account}/settings/billing/ai_credit/usage`;
}

export async function get(url: string, token: string): Promise<Response> {
  const started = Date.now();
  let res: Response;
  try {
    res = await fetch(url, { headers: HEADERS(token), signal: AbortSignal.timeout(TIMEOUT_MS) });
  } catch (err) {
    // O fetch do Node esconde o motivo real (ENOTFOUND, ECONNRESET...) em err.cause.
    const e = err as Error & { cause?: unknown };
    const detail = e.name === 'TimeoutError'
      ? `sem resposta em ${TIMEOUT_MS / 1000} s`
      : e.cause instanceof Error ? e.cause.message : e.message;
    log.error(`GET ${url} falhou: ${detail}`);
    throw new NetworkError(url, detail);
  }
  log.info(`GET ${url} → ${res.status} (${Date.now() - started} ms)`);
  if (!res.ok) {
    const body = await res.text();
    log.error(`Corpo da resposta ${res.status}: ${body.slice(0, 2000)}`);
    throw new UsageError(res.status, url, body);
  }
  return res;
}

/** Total de AI credits do usuário num dia UTC (yyyy-mm-dd). */
export async function fetchDailyTotal(cfg: Config, token: string, user: string, date: string): Promise<DailyTotal> {
  const [year, month, day] = date.split('-');
  const url = new URL(resolveEndpoint(cfg));
  url.searchParams.set('year', String(Number(year)));
  url.searchParams.set('month', String(Number(month)));
  url.searchParams.set('day', String(Number(day)));
  // No escopo pessoal o usuário já está no caminho da URL.
  if (cfg.scope !== 'user' || cfg.apiUrl) url.searchParams.set('user', user);

  const res = await get(url.toString(), token);
  const body = (await res.json()) as {
    usageItems?: Array<{ model?: string; sku?: string; grossQuantity?: number; grossAmount?: number; pricePerUnit?: number }>;
  };
  if (!Array.isArray(body.usageItems)) {
    // Resposta 200 em formato inesperado costuma indicar apiUrl apontando para outro endpoint.
    log.warn(`Resposta sem "usageItems"; campos recebidos: ${Object.keys(body ?? {}).join(', ') || '(nenhum)'}`);
  }
  let credits = 0;
  let amount = 0;
  const byModel: ModelTotals = {};
  for (const item of body.usageItems ?? []) {
    const q = Number(item.grossQuantity ?? 0);
    const a = Number(item.grossAmount ?? q * Number(item.pricePerUnit ?? 0.01));
    credits += q;
    amount += a;
    const m = item.model?.trim() || item.sku?.trim() || '(desconhecido)';
    const t = byModel[m] ?? (byModel[m] = { credits: 0, amount: 0 });
    t.credits += q;
    t.amount += a;
  }
  const detail = Object.entries(byModel).map(([m, t]) => `${m}=${t.credits.toFixed(2)}`).join(', ');
  log.debug(`${date} (${user}): ${body.usageItems?.length ?? 0} itens, ${credits.toFixed(2)} créditos${detail ? ` (${detail})` : ''}`);
  return { credits, amount, byModel };
}

/** Login do dono do token (fallback quando não há usuário configurado). */
export async function fetchTokenOwner(token: string): Promise<string> {
  const res = await get('https://api.github.com/user', token);
  return ((await res.json()) as { login: string }).login;
}
