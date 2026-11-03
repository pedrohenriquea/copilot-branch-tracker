import { randomUUID } from 'crypto';
import * as vscode from 'vscode';
import { ActivityTracker } from './activity';
import { log } from './log';
import { SessionError, fetchQuota, saveSessionConfig, sessionTokenFor, silentSession } from './session';
import { Audit, Confidence, CreditLine, ModelTotals, RequestLine, Snapshot, State, Store, UNKNOWN_MODEL, localDate, utcDate } from './store';
import {
  Config, DailyTotal, Mode, NetworkError, UsageError, fetchDailyTotal, fetchTokenOwner, readConfig, resolveEndpoint,
} from './usage';

export const TOKEN_KEY = 'copilotTracker.githubToken';
const SETUP_MESSAGE = 'Conecte uma conta: "Copilot Tracker: Usar sessão do Copilot (sem token)" ou "Configurar token do GitHub".';
/** Correções negativas quando a fonte reprocessa e o total diminui. */
const ADJUST_REPO = '(ajuste da fonte)';
/** Modo manual: todo o consumo fora de uma auditoria. */
export const OUTSIDE_AUDIT_REPO = '(fora de auditoria)';
/** Modo automático: o que a fonte mostrou além dos pedidos do chat (CLI, github.com, outra IDE). */
export const OUTSIDE_VSCODE_REPO = '(fora do VS Code)';

export function auditName(a: Audit): string {
  return a.label ? `${a.label} (${a.b})` : a.b;
}
/** Preço de tabela de 1 AI credit, usado quando a fonte não informa valor. */
const CREDIT_USD = 0.01;

/** Uma fonte de leitura de consumo acumulado num período (dia ou ciclo). */
interface UsageSource {
  /** Identifica endpoint + usuário; mudar de fonte invalida o delta. */
  id: string;
  user: string;
  /** Como o período aparece para o usuário ("hoje", "no ciclo atual"). */
  periodLabel: string;
  current(): Promise<{ period: string; total: DailyTotal }>;
  /** Relê um período anterior, se a fonte permitir. */
  past?(period: string): Promise<DailyTotal>;
}

export type PollStatus =
  | { kind: 'ok' }
  | { kind: 'needs-setup'; message: string }
  | { kind: 'error'; message: string; at: number };

/**
 * A cada N minutos (2 durante uma auditoria): lê o total de AI credits na fonte
 * e calcula quanto cresceu desde a última leitura.
 *
 * Modo automático: cada pedido do Copilot Chat vai para a branch anotada nele
 * (a da janela onde foi feito); uma auditoria manual só recebe os pedidos da
 * branch dela. O que a fonte mostrar além dos pedidos vai para "(fora do VS Code)".
 *
 * Modo manual: com uma auditoria aberta, todo o crescimento vai para a branch
 * dela; sem auditoria, vai para "(fora de auditoria)".
 *
 * Com várias janelas abertas, só uma (a dona do "lease") consulta a API,
 * para não contar o mesmo delta duas vezes.
 */
export class Poller implements vscode.Disposable {
  private readonly id = randomUUID();
  private timer?: NodeJS.Timeout;
  private cachedUser?: string;
  private lastErrorShown = '';
  private sessionOffered = false;
  private running = false;
  private status: PollStatus = { kind: 'ok' };
  private lastEnded?: Audit;
  private readonly statusChanged = new vscode.EventEmitter<PollStatus>();
  readonly onStatus = this.statusChanged.event;
  private readonly auditChanged = new vscode.EventEmitter<{ ended?: Audit }>();
  /** Auditoria iniciada ou finalizada (ended preenchido ao gravar o resumo). */
  readonly onAudit = this.auditChanged.event;

  constructor(
    private readonly store: Store,
    private readonly tracker: ActivityTracker,
    private readonly secrets: vscode.SecretStorage,
  ) {}

  get current(): PollStatus {
    return this.status;
  }

  start(): void {
    this.reschedule();
    setTimeout(() => void this.poll(), 5_000);
  }

  /** Com auditoria aberta, consulta a cada 2 min para o total dela acompanhar o uso. */
  reschedule(): void {
    if (this.timer) clearInterval(this.timer);
    const minutes = this.store.readState().audit ? Math.min(2, readConfig().pollMinutes) : readConfig().pollMinutes;
    this.timer = setInterval(() => void this.poll(), minutes * 60_000);
  }

  resetUser(): void {
    this.cachedUser = undefined;
  }

  async poll(force = false): Promise<void> {
    if (this.running) {
      log.debug('Consulta já em andamento; pedido ignorado.');
      return;
    }
    this.running = true;
    try {
      let cfg = readConfig();
      let token = cfg.scope === 'session' ? '' : await this.secrets.get(TOKEN_KEY);
      // Sem token (e sem URL própria) ou sem conta na sessão: usa a sessão do Copilot já conectada.
      const unconfigured = cfg.scope === 'session' ? !cfg.account : token === undefined && !cfg.apiUrl;
      if (unconfigured && await this.adoptSession()) {
        cfg = readConfig();
        token = '';
      }
      if (!cfg.account || token === undefined) {
        this.offerSession();
        return this.emit({ kind: 'needs-setup', message: SETUP_MESSAGE });
      }
      if (!this.acquireLease(cfg, force)) {
        log.debug('Outra janela do VS Code está consultando a API; usando o resultado dela.');
        const last = this.store.readState().lastError;
        return this.emit(last ? { kind: 'error', ...last } : { kind: 'ok' }, false);
      }

      this.tracker.flush();
      await this.collect(cfg, await this.source(cfg, token));
      this.emit({ kind: 'ok' });
    } catch (err) {
      this.releaseLease();
      this.handleError(err, force);
    } finally {
      this.running = false;
    }
  }

  /** Configura a sessão do Copilot como fonte, se o VS Code já libera o acesso sem perguntar. */
  private async adoptSession(): Promise<boolean> {
    const session = await silentSession();
    if (!session) return false;
    await saveSessionConfig(session.account.label);
    log.info(`Configurado automaticamente: sessão do Copilot de ${session.account.label} (sem token).`);
    void vscode.window.showInformationMessage(
      `Copilot Tracker: usando a sessão do Copilot de ${session.account.label} (sem token). Para outra conta ou token: "Configurar conexão".`);
    return true;
  }

  /** Sem acesso silencioso à sessão: oferece, uma vez por janela, liberar o acesso com um clique. */
  private offerSession(): void {
    if (this.sessionOffered) return;
    this.sessionOffered = true;
    void vscode.window.showInformationMessage(
      'Copilot Tracker: usar a conta GitHub já conectada ao VS Code (sessão do Copilot, sem token)?',
      'Usar sessão do Copilot', 'Configurar token',
    ).then(pick => {
      if (pick === 'Usar sessão do Copilot') void vscode.commands.executeCommand('copilotTracker.useSession');
      else if (pick === 'Configurar token') void vscode.commands.executeCommand('copilotTracker.setToken');
    });
  }

  /** Leitura avulsa, sem gravar nada: serve para validar escopo, conta, URL e token. */
  async test(): Promise<{ source: string; user: string; total: DailyTotal; period: string }> {
    const cfg = readConfig();
    if (!cfg.account) throw new Error('Conta não configurada.');
    const token = cfg.scope === 'session' ? '' : await this.secrets.get(TOKEN_KEY);
    if (token === undefined) throw new Error('Token não configurado.');
    const src = await this.source(cfg, token);
    const cur = await src.current();
    return { source: src.id, user: src.user, total: cur.total, period: src.periodLabel };
  }

  /**
   * De onde vem a leitura. A API de billing dá o total do dia (e permite reler
   * o dia anterior); a sessão do Copilot dá o acumulado do ciclo mensal.
   */
  private async source(cfg: Config, token: string): Promise<UsageSource> {
    if (cfg.scope === 'session') {
      const { token: sessionToken, apiBase } = await sessionTokenFor(cfg.account);
      return {
        id: `copilot-session:${new URL(apiBase).hostname}:${cfg.account.toLowerCase()}`,
        user: cfg.account,
        periodLabel: 'no ciclo atual',
        current: async () => {
          const q = await fetchQuota(sessionToken, apiBase);
          const t = { credits: q.used, amount: q.used * CREDIT_USD };
          return { period: q.resetAt, total: { ...t, byModel: { [UNKNOWN_MODEL]: t } } };
        },
      };
    }
    const user = await this.resolveUser(cfg, token);
    const read = (date: string) => fetchDailyTotal(cfg, token, user, date);
    return {
      id: `${resolveEndpoint(cfg)}?user=${user}`,
      user,
      periodLabel: 'hoje',
      current: async () => {
        const period = utcDate();
        return { period, total: await read(period) };
      },
      past: read,
    };
  }

  private async collect(cfg: Config, src: UsageSource): Promise<void> {
    const now = Date.now();
    const source = src.id;
    const state = this.store.readState();
    const snap = state.snapshot;
    log.info(`Consultando ${source}`);
    const { period, total: cur } = await src.current();

    // Pedidos do chat gravados desde a última leitura: no modo automático definem
    // a branch; no manual, o detalhe por modelo. Se a leitura das conversas
    // falhou, a rodada fica só com o total da fonte.
    const auto = cfg.mode === 'auto';
    const chatError = this.store.readChatError();
    const chatBroken = !!chatError && chatError.at > (state.lastPoll ?? 0);
    const reqs = chatBroken ? [] : this.store.newRequests(state.lastPoll ?? 0, now);
    if (chatBroken) log.warn(`Leitura das conversas com erro ("${chatError!.message}"); sem detalhe por pedido nesta rodada.`);

    // Primeira leitura, ou escopo, conta, URL ou usuário mudaram: não há com o que
    // comparar. Só registra a linha de base, sem atribuir nada.
    if (!snap || (snap.source && snap.source !== source)) {
      if (snap) log.warn(`Fonte mudou (antes: ${snap.source}). Nova linha de base: ${cur.credits.toFixed(2)} créditos; nada atribuído nesta rodada.`);
      else log.info(`Primeira leitura: ${cur.credits.toFixed(2)} créditos ${src.periodLabel}. Linha de base registrada.`);
      this.writeSnapshot({ ...this.store.readState(), chatPending: 0 }, period, cur, now, source);
      return;
    }

    // Pedidos já atribuídos que a fonte ainda não mostrou (atraso da API).
    let pending = state.chatPending ?? 0;

    const delta: ModelTotals = {};

    // Virada do período (dia UTC na API de billing, ciclo mensal na sessão).
    // Se a fonte permite reler o período anterior, fecha o que faltou dele;
    // senão, o contador novo parte de zero e o resto do período antigo se perde.
    if (snap && snap.date !== period) {
      if (src.past) addInto(delta, diff(await src.past(snap.date), snap));
      else {
        log.info(`Novo período (${snap.date} → ${period}); contador recomeça do zero.`);
        pending = 0;
      }
    }

    addInto(delta, diff(cur, snap?.date === period ? snap : undefined));
    // Quedas (fonte reprocessou) viram ajuste negativo, para a soma das linhas
    // continuar igual ao total da fonte.
    const gains: ModelTotals = {};
    const drops: ModelTotals = {};
    for (const [m, t] of Object.entries(delta)) {
      if (t.credits < 0) drops[m] = t;
      else if (t.credits > 0 || t.amount > 0) gains[m] = t;
    }
    const credits = Object.values(gains).reduce((s, t) => s + t.credits, 0);
    const lagMs = cfg.lagMinutes * 60_000;

    // Outra janela gravou uma leitura enquanto esperávamos a API: descarta
    // esta rodada para não contar o mesmo consumo duas vezes.
    const fresh = this.store.readState();
    if (fresh.snapshot?.t !== snap?.t) {
      log.info('Outra janela gravou uma leitura durante a consulta; rodada descartada.');
      return;
    }

    // Auditoria esquecida aberta: encerra no horário do último uso (editor ou chat).
    let audit = fresh.audit;
    if (audit && !audit.end) {
      const lastUse = Math.max(audit.start, this.store.latestActivity(now)?.t ?? 0, this.lastRequestAt(now, auto ? audit : undefined));
      if (now - lastUse > cfg.auditIdleMinutes * 60_000) {
        audit = { ...audit, end: lastUse, reason: 'inatividade' };
        log.warn(`Auditoria "${auditName(audit)}" encerrada por inatividade às ${new Date(lastUse).toLocaleTimeString()}.`);
      }
    }
    // A rodada entra na auditoria se o intervalo dela começou antes do fim
    // (mais o atraso da API, cujo consumo dos últimos minutos só aparece depois).
    const auditOpen = !!audit && (!audit.end || (state.lastPoll ?? 0) < audit.end + lagMs);
    const auditDone = !!audit?.end && now >= audit.end + lagMs;
    // No manual, só a auditoria recebe créditos e o resto vai para um único balde.
    const add = (l: CreditLine, inAudit: boolean) => {
      if (inAudit) {
        l.r = audit!.r; l.b = audit!.b; l.k = 'manual'; l.s = audit!.id;
        audit = { ...audit!, credits: round(audit!.credits + l.c), amount: round(audit!.amount + l.a) };
      }
      this.store.appendCredit(l);
      log.info(`  ${l.r} / ${l.b} · ${l.m}: ${l.c.toFixed(2)} créditos${inAudit ? ' (auditoria)' : ''}`);
    };

    log.info(`Total do período ${period}: ${cur.credits.toFixed(2)} créditos; novos desde a última leitura: ${credits.toFixed(2)}`);

    // Pedidos do chat, com o modelo de cada um. Pedido feito depois do fim da
    // auditoria (na janela de atraso) não entra nela; no modo automático, nem
    // pedido de outra branch ou de antes do início.
    const reqCredits = reqs.reduce((s, q) => s + q.c, 0);
    for (const q of reqs) {
      const inAudit = auditOpen && (!audit!.end || q.t <= audit!.end) && (!auto || inBranch(q, audit!));
      add(this.requestLine(q, auto), inAudit);
    }
    // O que a fonte mostrou além dos pedidos (já descontados os que ela ainda devia).
    const expected = pending + reqCredits;
    const covered = chatBroken ? 0 : Math.min(credits, expected);
    const residual = round(credits - covered);
    if (!chatBroken) pending = round(expected - covered);
    if (reqs.length || pending > 0) {
      log.info(`Pedidos do chat: ${reqCredits.toFixed(2)} créditos em ${reqs.length} pedido(s); a fonte ainda não mostrou ${pending.toFixed(2)}.`);
    }
    // Cada modelo da fonte entra na mesma proporção do resíduo. No automático
    // ele não tem branch: nunca entra numa auditoria.
    if (residual > 0) {
      const scale = residual / credits;
      for (const [m, t] of Object.entries(gains)) {
        const l = auto
          ? this.line(now, OUTSIDE_VSCODE_REPO, '-', t.credits * scale, t.amount * scale, 'externo', m)
          : this.line(now, OUTSIDE_AUDIT_REPO, '-', t.credits * scale, t.amount * scale, 'nao-rastreado', m);
        if (l.c !== 0 || l.a !== 0) add(l, auditOpen && !auto);
      }
    }
    for (const [m, t] of Object.entries(drops)) {
      const l = this.line(now, ADJUST_REPO, '-', t.credits, t.amount, 'ajuste', m);
      this.store.appendCredit(l);
      log.warn(`Total de ${m} diminuiu ${(-t.credits).toFixed(2)} créditos (a fonte reprocessou); gravado como ajuste.`);
    }

    // Auditoria encerrada e fora da janela de atraso: grava o resumo e libera.
    if (audit?.end && auditDone) {
      this.store.appendSession({
        id: audit.id, d: localDate(new Date(audit.start)), r: audit.r, b: audit.b, label: audit.label,
        start: audit.start, end: audit.end, reason: audit.reason ?? 'manual', c: audit.credits, a: audit.amount,
      });
      log.info(`Auditoria "${auditName(audit)}" finalizada: ${audit.credits.toFixed(2)} créditos em ${audit.r} / ${audit.b}.`);
      this.lastEnded = audit;
      this.auditChanged.fire({ ended: audit });
      audit = undefined;
    }

    this.writeSnapshot({ ...fresh, audit, chatPending: pending }, period, cur, now, source);
  }

  /** Linha de um pedido: no automático, na branch dele; no manual, fora de auditoria (até entrar numa). */
  private requestLine(q: RequestLine, auto: boolean): CreditLine {
    const l = auto
      ? this.line(q.t, q.r, q.b, q.c, q.c * CREDIT_USD, 'pedido', q.m)
      : this.line(q.t, OUTSIDE_AUDIT_REPO, '-', q.c, q.c * CREDIT_USD, 'nao-rastreado', q.m);
    return { ...l, q: q.id };
  }

  /**
   * Créditos de pedidos do chat feitos na auditoria e gravados depois da última
   * leitura da fonte: entram no total dela só na próxima leitura, mas já são
   * mostrados para o número acompanhar o uso.
   */
  liveCredits(audit: Audit): number {
    return round(liveAuditRequests(this.store, audit, readConfig().mode).reduce((s, q) => s + q.c, 0));
  }

  /** Horário do último pedido do chat gravado até `toT`, em qualquer janela ou só na branch da auditoria (0 se nenhum). */
  private lastRequestAt(toT: number, only?: Audit): number {
    let last = 0;
    for (const q of this.store.readAll<RequestLine>('requests', localDate(new Date(toT - 2 * 86_400_000)))) {
      if (q.t <= toT && q.t > last && (!only || inBranch(q, only))) last = q.t;
    }
    return last;
  }

  /**
   * Descarta a auditoria em andamento (iniciada por engano), com linhas de
   * compensação. No modo automático, cada pedido volta para a sessão
   * automática da branch; o resto (e tudo no manual) volta para "(fora de auditoria)".
   */
  discardAudit(): Audit | undefined {
    const state = this.store.readState();
    const audit = state.audit;
    if (!audit) return undefined;
    const now = Date.now();
    const auto = readConfig().mode === 'auto';
    const byModel: ModelTotals = {};
    for (const l of this.store.readAll<CreditLine>('credits', localDate(new Date(audit.start)))) {
      if (l.s !== audit.id) continue;
      if (auto && l.q) {
        // Pedido com branch: sai da auditoria e volta, no horário original, para a sessão automática.
        const { s: _, ...rest } = l;
        this.store.appendCredit({ ...this.line(now, l.r, l.b, -l.c, -l.a, 'ajuste', l.m ?? UNKNOWN_MODEL), s: audit.id });
        this.store.appendCredit({ ...rest, k: 'pedido' });
        continue;
      }
      const m = l.m ?? UNKNOWN_MODEL;
      const t = byModel[m] ?? (byModel[m] = { credits: 0, amount: 0 });
      t.credits += l.c;
      t.amount += l.a;
    }
    for (const [m, t] of Object.entries(byModel)) {
      if (!t.credits && !t.amount) continue;
      this.store.appendCredit({ ...this.line(now, audit.r, audit.b, -t.credits, -t.amount, 'ajuste', m), s: audit.id });
      this.store.appendCredit(this.line(now, OUTSIDE_AUDIT_REPO, '-', t.credits, t.amount, 'nao-rastreado', m));
    }
    const { audit: _, ...rest } = this.store.readState();
    this.store.writeState(rest);
    log.info(`Auditoria "${auditName(audit)}" descartada; ${audit.credits.toFixed(2)} créditos saíram dela${auto ? ' (pedidos voltam para a sessão automática da branch)' : ` para "${OUTSIDE_AUDIT_REPO}"`}.`);
    this.auditChanged.fire({});
    return audit;
  }

  /** Auditoria em andamento (em qualquer janela), se houver. */
  activeAudit(): Audit | undefined {
    return this.store.readState().audit;
  }

  /**
   * Inicia uma auditoria manual na branch atual. Antes, faz uma leitura para
   * fechar o consumo anterior pelas regras normais: a auditoria começa do zero.
   */
  async startAudit(r: string, b: string, label: string | undefined): Promise<Audit> {
    if (this.store.readState().audit) throw new Error('Já existe uma auditoria em andamento. Finalize-a antes de iniciar outra.');
    await this.pollSettled();
    if (this.status.kind !== 'ok') log.warn('Auditoria iniciada sem leitura recente: o consumo desde a última leitura entra nela.');
    const audit: Audit = { id: randomUUID(), r, b, label: label || undefined, start: Date.now(), credits: 0, amount: 0 };
    this.store.writeState({ ...this.store.readState(), audit });
    log.info(`Auditoria "${auditName(audit)}" iniciada em ${r} / ${b}.`);
    this.auditChanged.fire({});
    return audit;
  }

  /**
   * Finaliza a auditoria: marca o fim e faz uma leitura na hora, para o
   * consumo até agora entrar nela. Com atraso configurado (lagMinutes), ela
   * ainda recebe o consumo que aparecer até end + atraso.
   */
  async stopAudit(): Promise<{ audit: Audit; closed: boolean } | undefined> {
    const state = this.store.readState();
    if (!state.audit) return undefined;
    const id = state.audit.id;
    if (!state.audit.end) {
      this.store.writeState({ ...state, audit: { ...state.audit, end: Date.now(), reason: 'manual' } });
    }
    await this.pollSettled();
    const open = this.store.readState().audit;
    if (open?.id === id) return { audit: open, closed: false };
    return { audit: this.lastEnded?.id === id ? this.lastEnded : state.audit, closed: true };
  }

  /** Espera a consulta em andamento terminar e consulta de novo, agora. */
  private async pollSettled(): Promise<void> {
    for (let i = 0; this.running && i < 70; i++) await new Promise(r => setTimeout(r, 500));
    await this.poll(true);
  }

  private writeSnapshot(state: State, date: string, cur: DailyTotal, now: number, source: string): void {
    this.store.writeState({
      ...state,
      snapshot: { date, credits: cur.credits, amount: cur.amount, t: now, source, models: cur.byModel },
      lastPoll: now,
    });
  }

  private line(t: number, r: string, b: string, c: number, a: number, k: Confidence, m: string): CreditLine {
    return { t, d: localDate(new Date(t)), r, b, c: round(c), a: round(a), k, m };
  }

  /**
   * Só uma janela consulta por vez. O lease de outra janela só é respeitado se
   * ela fez uma leitura bem-sucedida recentemente: uma janela com erro, ou de
   * uma versão antiga que renova o lease sem gravar leituras, não bloqueia as demais.
   */
  private acquireLease(cfg: Config, force: boolean): boolean {
    const now = Date.now();
    const pollMs = cfg.pollMinutes * 60_000;
    const state = this.store.readState();
    const lease = state.lease;
    const heldByOther = lease && lease.owner !== this.id && lease.until > now;
    const holderHealthy = !!state.lastPoll && now - state.lastPoll <= 2 * pollMs;
    if (heldByOther && !force) {
      if (holderHealthy) return false;
      log.warn(`A janela que consultava a API está sem leituras válidas desde ${state.lastPoll ? new Date(state.lastPoll).toLocaleTimeString() : 'o início'}; esta janela assume.`);
    }
    this.store.writeState({ ...state, lease: { owner: this.id, until: now + 2 * pollMs } });
    return this.store.readState().lease?.owner === this.id;
  }

  /** Solta o lease após uma falha, para outra janela poder tentar na próxima rodada. */
  private releaseLease(): void {
    try {
      const state = this.store.readState();
      if (state.lease?.owner === this.id) this.store.writeState({ ...state, lease: { owner: this.id, until: 0 } });
    } catch { /* sem acesso ao estado: o lease expira sozinho */ }
  }

  private async resolveUser(cfg: Config, token: string): Promise<string> {
    // Conta pessoal: o consumo é sempre do dono da conta.
    if (cfg.scope === 'user') return cfg.account;
    if (cfg.githubUser) return cfg.githubUser;
    if (this.cachedUser) return this.cachedUser;
    try {
      const session = await vscode.authentication.getSession('github', ['read:user'], { silent: true });
      if (session?.account.label) {
        log.info(`Usuário rastreado: ${session.account.label} (sessão GitHub do VS Code)`);
        return (this.cachedUser = session.account.label);
      }
    } catch { /* sem sessão GitHub no VS Code */ }
    this.cachedUser = await fetchTokenOwner(token);
    log.info(`Usuário rastreado: ${this.cachedUser} (dono do token)`);
    return this.cachedUser;
  }

  private handleError(err: unknown, force: boolean): void {
    const message = describeError(err);
    if (err instanceof UsageError || err instanceof NetworkError || err instanceof SessionError) log.error(message);
    else log.error(err instanceof Error ? err : new Error(String(err)));
    this.emit({ kind: 'error', message, at: Date.now() });
    // Pedido explícito (comando, botão) sempre mostra; consulta automática só quando o erro muda.
    if (force || message !== this.lastErrorShown) {
      this.lastErrorShown = message;
      // Na fonte de sessão não há token próprio: o conserto é sempre reconfigurar a conexão.
      void notifyError(message, err instanceof UsageError && err.status === 401 && readConfig().scope !== 'session');
    }
  }

  private emit(s: PollStatus, persist = true): void {
    if (persist) {
      try {
        const state = this.store.readState();
        if (s.kind === 'error') {
          this.store.writeState({ ...state, lastError: { message: s.message, at: s.at } });
        } else if (state.lastError) {
          const { lastError: _, ...rest } = state;
          this.store.writeState(rest);
        }
      } catch (err) {
        log.error(`Falha ao gravar estado em ${this.store.dir}: ${err instanceof Error ? err.message : err}`);
      }
    }
    if (s.kind !== 'error') this.lastErrorShown = '';
    this.status = s;
    this.statusChanged.fire(s);
  }

  dispose(): void {
    if (this.timer) clearInterval(this.timer);
    this.statusChanged.dispose();
    this.auditChanged.dispose();
  }
}

/** Mensagem curta e acionável para o usuário. O detalhe técnico fica no log. */
export function describeError(err: unknown): string {
  if (err instanceof NetworkError) return `Sem resposta da API do GitHub (${err.detail}). Verifique rede, proxy ou a URL.`;
  if (!(err instanceof UsageError)) return err instanceof Error ? err.message : String(err);

  let github = '';
  try { github = String((JSON.parse(err.body) as { message?: string }).message ?? ''); } catch { /* corpo não é JSON */ }
  const said = github ? ` GitHub: "${github}".` : '';
  const s = err.status;
  if (s === 401 && err.url.includes('/copilot_internal/')) {
    return `Sessão GitHub do VS Code expirada ou sem acesso ao Copilot (401). Entre de novo pelo menu de contas ou em "Configurar conexão".${said}`;
  }
  if (s === 401) return `Token inválido ou expirado (401).${said}`;
  if (s === 403 && /rate limit/i.test(github)) return `Limite de requisições da API atingido (403).${said}`;
  if (s === 403 && /\/users\//.test(err.url)) return `Token sem permissão de leitura do plano desta conta pessoal (403). Use um token fine-grained com a permissão "Plan" (leitura).${said}`;
  if (s === 403) return `Token sem permissão de leitura de billing nesta conta (403).${said}`;
  if (s === 404 && /\/(organizations|enterprises)\//.test(err.url)) {
    return `Endpoint ou conta não encontrados (404). Se o Copilot é pago na sua conta pessoal, escolha "Conta pessoal" em "Configurar conexão".${said}`;
  }
  if (s === 404) return `Endpoint ou conta não encontrados (404). Confira escopo, conta e URL.${said}`;
  if (s === 422) return `A API rejeitou os parâmetros (422); o usuário pode não pertencer à conta.${said}`;
  if (s === 429) return `Limite de requisições da API atingido (429).${said}`;
  if (s >= 500) return `GitHub indisponível no momento (${s}). Nova tentativa na próxima consulta.`;
  return `A API respondeu ${s}.${said}`;
}

export async function notifyError(message: string, tokenProblem = false): Promise<void> {
  const fix = tokenProblem ? 'Trocar token' : 'Configurar conexão';
  const pick = await vscode.window.showWarningMessage(`Copilot Tracker: ${message}`, 'Ver logs', fix);
  if (pick === 'Ver logs') log.show();
  else if (pick === 'Trocar token') void vscode.commands.executeCommand('copilotTracker.setToken');
  else if (pick === 'Configurar conexão') void vscode.commands.executeCommand('copilotTracker.configure');
}

/** Pedido feito na branch da auditoria, a partir do início dela. */
function inBranch(q: RequestLine, a: Audit): boolean {
  return q.r === a.r && q.b === a.b && q.t >= a.start;
}

/**
 * Pedidos que já contam para a auditoria mas ainda não passaram por uma
 * leitura da fonte. No automático, só os da branch dela.
 */
export function liveAuditRequests(store: Store, audit: Audit, mode: Mode): RequestLine[] {
  const end = audit.end ?? Infinity;
  return store.newRequests(store.readState().lastPoll ?? 0, Date.now())
    .filter(q => q.t >= audit.start && q.t <= end && (mode !== 'auto' || inBranch(q, audit)));
}

/**
 * Quanto cada modelo variou em relação à leitura base (sem base = desde zero).
 * Pode ser negativo, quando a fonte reprocessa e o total diminui.
 */
function diff(cur: DailyTotal, base: Snapshot | undefined): ModelTotals {
  // Leitura base é de antes do detalhamento por modelo: só dá para saber o total.
  if (base && !base.models) {
    return { [UNKNOWN_MODEL]: { credits: cur.credits - base.credits, amount: cur.amount - base.amount } };
  }
  const out: ModelTotals = {};
  const models = new Set([...Object.keys(cur.byModel), ...Object.keys(base?.models ?? {})]);
  for (const m of models) {
    const t = cur.byModel[m];
    const b = base?.models?.[m];
    out[m] = { credits: (t?.credits ?? 0) - (b?.credits ?? 0), amount: (t?.amount ?? 0) - (b?.amount ?? 0) };
  }
  return out;
}

function addInto(target: ModelTotals, part: ModelTotals): void {
  for (const [m, t] of Object.entries(part)) {
    const cur = target[m] ?? (target[m] = { credits: 0, amount: 0 });
    cur.credits += t.credits;
    cur.amount += t.amount;
  }
}

function round(n: number): number {
  return Math.round(n * 10_000) / 10_000;
}
