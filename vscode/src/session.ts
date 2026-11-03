import * as vscode from 'vscode';
import { log } from './log';
import { describeError } from './poller';
import { get } from './usage';

/**
 * Endpoint interno (não documentado) que a extensão do Copilot usa para mostrar
 * a cota. Aceita o token da sessão GitHub do VS Code, sem token próprio.
 */
const COPILOT_USER_PATH = '/copilot_internal/user';

/**
 * Escopos que a extensão do Copilot usa, na mesma ordem em que ela procura a
 * sessão. O VS Code guarda uma sessão por combinação de escopos: pedir outra
 * combinação abre um login novo no navegador mesmo com o Copilot já logado.
 */
const FULL_SCOPES = ['read:user', 'user:email', 'repo', 'workflow'];
const MINIMAL_SCOPES = [['user:email'], ['read:user']];

/** Provedor de login e API usados pelo Copilot nesta máquina. */
export interface CopilotAuth { provider: 'github' | 'github-enterprise'; apiBase: string; scopeSets: string[][]; }

/** Lê a configuração do Copilot para usar o mesmo provedor, API e escopos que ele. */
export function copilotAuth(): CopilotAuth {
  const copilot = vscode.workspace.getConfiguration('github.copilot');
  const minimal = copilot.get<string>('advanced.authPermissions') === 'minimal';
  const scopeSets = minimal ? MINIMAL_SCOPES : [FULL_SCOPES, ...MINIMAL_SCOPES];
  if (copilot.get<string>('advanced.authProvider') !== 'github-enterprise') {
    return { provider: 'github', apiBase: 'https://api.github.com', scopeSets };
  }
  // GitHub em domínio próprio (ex.: empresa.ghe.com): a API fica em api.<domínio>, como no Copilot.
  const uri = vscode.workspace.getConfiguration('github-enterprise').get<string>('uri') ?? '';
  try {
    const u = new URL(uri);
    return { provider: 'github-enterprise', apiBase: `${u.protocol}//api.${u.hostname}${u.port ? `:${u.port}` : ''}`, scopeSets };
  } catch {
    throw new SessionError('O Copilot usa login GitHub Enterprise, mas a configuração "github-enterprise.uri" está vazia ou inválida.');
  }
}

/** Procura, sem abrir nada, uma sessão que a extensão já pode usar. */
async function findSession(auth: CopilotAuth): Promise<vscode.AuthenticationSession | undefined> {
  for (const scopes of auth.scopeSets) {
    try {
      const s = await vscode.authentication.getSession(auth.provider, scopes, { silent: true });
      if (s) return s;
    } catch { /* provedor indisponível */ }
  }
  return undefined;
}

/** Sessão GitHub que a extensão já pode usar, sem abrir nada. Undefined se não houver. */
export async function silentSession(): Promise<vscode.AuthenticationSession | undefined> {
  try {
    return await findSession(copilotAuth());
  } catch {
    return undefined;
  }
}

/** Passa a usar a sessão do Copilot como fonte, gravando onde o valor já estiver definido. */
export async function saveSessionConfig(account: string): Promise<void> {
  const c = vscode.workspace.getConfiguration('copilotTracker');
  const save = (key: string, value: string) => c.update(key, value, c.inspect(key)?.workspaceValue !== undefined
    ? vscode.ConfigurationTarget.Workspace : vscode.ConfigurationTarget.Global);
  await save('scope', 'session');
  await save('apiUrl', '');
  await save('account', account);
}

/** Campos de cota e plano que vão para o log. O resto da resposta não é registrado. */
const KEEP = /quota|credit|usage|billing|overage|entitle|plan|sku|reset/i;

/** Problema com a sessão ou com a cota que o usuário resolve reconfigurando a conexão. */
export class SessionError extends Error {}

interface QuotaSnapshot {
  entitlement?: number | string;
  remaining?: number;
  quota_remaining?: number;
  percent_remaining?: number;
  overage_count?: number;
  overage_permitted?: boolean;
  unlimited?: boolean;
}

/**
 * Pede a sessão GitHub de forma interativa. Usado só a partir de comandos,
 * nunca na consulta automática. Com a sessão do Copilot já existente, o VS Code
 * só pede permissão ("Permitir"), sem abrir o navegador.
 */
export async function pickSession(chooseOther: boolean): Promise<{ session: vscode.AuthenticationSession; auth: CopilotAuth }> {
  const auth = copilotAuth();
  const found = chooseOther ? undefined : await findSession(auth);
  const session = found ?? await vscode.authentication.getSession(auth.provider, auth.scopeSets[0], chooseOther
    ? { createIfNone: true, clearSessionPreference: true }
    : { createIfNone: true });
  log.info(`Sessão ${auth.provider} de ${session.account.label} (escopos: ${session.scopes.join(', ')}; API ${auth.apiBase})`);
  return { session, auth };
}

/**
 * Token da sessão GitHub do VS Code, sem abrir nenhuma janela. Confere se a
 * sessão é da conta configurada, para não medir a conta errada em silêncio.
 */
export async function sessionTokenFor(account: string): Promise<{ token: string; apiBase: string }> {
  const auth = copilotAuth();
  const session = await findSession(auth);
  if (!session) {
    throw new SessionError('Sem acesso à sessão GitHub do VS Code. Rode "Configurar conexão" e escolha "Sessão do Copilot".');
  }
  if (session.account.label.toLowerCase() !== account.toLowerCase()) {
    throw new SessionError(
      `A sessão GitHub em uso é "${session.account.label}", mas a extensão acompanha "${account}". ` +
      'Rode "Configurar conexão" para escolher a conta.');
  }
  return { token: session.accessToken, apiBase: auth.apiBase };
}

export interface Quota {
  /** Créditos usados no ciclo: franquia − restante + excedente. */
  used: number;
  /** Data de reset do ciclo; identifica o período. */
  resetAt: string;
}

/** Lê a cota de créditos do ciclo atual pela sessão. */
export async function fetchQuota(token: string, apiBase: string): Promise<Quota> {
  const body = (await (await get(apiBase + COPILOT_USER_PATH, token)).json()) as {
    quota_snapshots?: Record<string, QuotaSnapshot>;
    quota_reset_date_utc?: string;
    quota_reset_date?: string;
  };
  const p = body.quota_snapshots?.premium_interactions;
  if (!p) {
    throw new SessionError('A resposta da sessão não tem a cota "premium_interactions". Rode "Diagnosticar cota da sessão" e veja o log.');
  }
  if (p.unlimited) {
    throw new SessionError('Esta conta tem cota ilimitada: a sessão não informa um contador de créditos para medir o consumo.');
  }
  const entitlement = Number(p.entitlement);
  const remaining = Number(p.quota_remaining ?? p.remaining);
  if (!Number.isFinite(entitlement) || !Number.isFinite(remaining)) {
    throw new SessionError('A cota da sessão veio sem valores numéricos. Rode "Diagnosticar cota da sessão" e veja o log.');
  }
  const overage = Number(p.overage_count ?? 0) || 0;
  // quota_remaining tem uma casa decimal; arredonda para tirar ruído de ponto flutuante.
  const used = Math.round((Math.max(0, entitlement - remaining) + overage) * 100) / 100;
  const resetAt = String(body.quota_reset_date_utc ?? body.quota_reset_date ?? 'ciclo');
  log.debug(`Cota da sessão: franquia ${entitlement}, restante ${remaining}, excedente ${overage} → ${used} usados (reset ${resetAt})`);
  return { used, resetAt };
}

/**
 * Lê a cota do Copilot pela sessão do VS Code e registra só os campos de
 * cota/plano no log, para avaliar se dá para usar essa fonte no rastreio.
 */
export async function diagnoseSession(): Promise<void> {
  const how = await vscode.window.showQuickPick(
    [
      { label: 'Usar a conta GitHub já conectada', choose: false },
      { label: 'Escolher outra conta GitHub', description: 'ex.: a conta da empresa', choose: true },
    ],
    { title: 'Copilot Tracker: diagnosticar cota da sessão', ignoreFocusOut: true },
  );
  if (!how) return;

  let session: vscode.AuthenticationSession;
  let auth: CopilotAuth;
  try {
    ({ session, auth } = await pickSession(how.choose));
  } catch (err) {
    log.error(`Diagnóstico: sem sessão GitHub (${err instanceof Error ? err.message : err})`);
    void vscode.window.showWarningMessage(`Copilot Tracker: não foi possível obter a sessão GitHub do VS Code. ${err instanceof Error ? err.message : ''}`);
    return;
  }

  log.info(`Diagnóstico da cota: conta ${session.account.label}`);
  let body: Record<string, unknown>;
  try {
    const res = await get(auth.apiBase + COPILOT_USER_PATH, session.accessToken);
    body = (await res.json()) as Record<string, unknown>;
  } catch (err) {
    const message = describeError(err);
    log.error(`Diagnóstico falhou: ${message}`);
    log.show(true);
    void vscode.window.showWarningMessage(`Copilot Tracker: diagnóstico falhou. ${message}`);
    return;
  }

  const kept: Record<string, unknown> = {};
  for (const [k, v] of Object.entries(body)) if (KEEP.test(k)) kept[k] = v;

  const snaps = (body.quota_snapshots ?? {}) as Record<string, QuotaSnapshot>;
  const usage = Object.entries(snaps).map(([name, s]) => {
    const ent = Number(s.entitlement);
    const rem = Number(s.quota_remaining ?? s.remaining);
    const used = s.unlimited || !Number.isFinite(ent) || !Number.isFinite(rem)
      ? undefined
      : Math.round((Math.max(0, ent - rem) + Number(s.overage_count ?? 0)) * 100) / 100;
    return { name, entitlement: s.entitlement, quota_remaining: s.quota_remaining, remaining: s.remaining,
      overage_count: s.overage_count, unlimited: s.unlimited, estimated_used: used };
  });

  const report = {
    at: new Date().toISOString(),
    account: session.account.label,
    provider: auth.provider,
    scopes: session.scopes,
    api: auth.apiBase,
    top_level_keys: Object.keys(body),
    fields: kept,
    estimated: usage,
  };
  const text = JSON.stringify(report, null, 2);
  log.info(`Resultado do diagnóstico (só cota e plano):\n${text}`);
  log.show(true);

  const main = usage.find(u => u.name === 'premium_interactions') ?? usage[0];
  const summary = main?.estimated_used !== undefined
    ? `${main.name}: ~${main.estimated_used.toFixed(1)} créditos usados de ${main.entitlement}.`
    : 'Resposta sem cota numérica; veja o log.';
  const c = vscode.workspace.getConfiguration('copilotTracker');
  const inUse = c.get<string>('scope') === 'session'
    && c.get<string>('account', '').toLowerCase() === session.account.label.toLowerCase();
  const adopt = main?.estimated_used !== undefined && !inUse ? ['Usar esta conta no rastreio'] : [];
  const pick = await vscode.window.showInformationMessage(
    `Copilot Tracker: diagnóstico de ${session.account.label}. ${summary}`, ...adopt, 'Copiar resultado');
  if (pick === 'Copiar resultado') await vscode.env.clipboard.writeText(text);
  if (pick === 'Usar esta conta no rastreio') {
    await saveSessionConfig(session.account.label);
    log.info(`Conexão alterada pelo diagnóstico: sessão do Copilot de ${session.account.label}`);
  }
}
