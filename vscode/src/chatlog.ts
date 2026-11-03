import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';
import { log } from './log';
import { RequestLine, Store, localDate } from './store';

/**
 * Pedidos do Copilot Chat, lidos dos arquivos que o VS Code grava por workspace
 * (workspaceStorage/<id>/chatSessions/*.jsonl). Formato interno e não
 * documentado: só metadados (horário, modelo, modo, créditos, tokens) e o
 * título da conversa são lidos; o texto das conversas nunca é guardado nem vai
 * para o log.
 */

/** Um pedido como aparece no arquivo da conversa. */
interface ChatRequest {
  id: string;
  t: number;
  /** Fim da resposta (modelState.completedAt). */
  end?: number;
  /** 1 = respondido; outros valores (cancelado, erro) não precisam ter créditos. */
  state?: number;
  model: string;
  chosen?: string;
  mode: string;
  credits?: number;
  promptTokens?: number;
  outputTokens?: number;
}

/** Pedido gravado, com o título da conversa, para o detalhe das auditorias no painel. */
export interface ChatRequestView {
  id: string; t: number; ms?: number; model: string; chosen?: string; mode: string;
  credits: number; promptTokens?: number; outputTokens?: number; title: string;
}

interface Parsed { mtime: number; size: number; title: string; requests: ChatRequest[]; }
const cache = new Map<string, Parsed>();

/** Aplica o log de alterações do formato .jsonl (kind 0 = estado, 1 = atribui, 2 = acrescenta). */
function replay(text: string): Record<string, unknown> | undefined {
  let state: Record<string, unknown> | undefined;
  for (const line of text.split('\n')) {
    if (!line.trim()) continue;
    let op: { kind: number; k?: (string | number)[]; v?: unknown; i?: number };
    // Última linha pode estar pela metade enquanto o Copilot grava: é lida na próxima passada.
    try { op = JSON.parse(line); } catch { continue; }
    if (op.kind === 0) { state = op.v as Record<string, unknown>; continue; }
    if (!state || !op.k?.length) continue;
    let target: any = state;
    for (const key of op.k.slice(0, -1)) {
      if (target == null) break;
      target = target[key];
    }
    if (target == null || typeof target !== 'object') continue;
    const last = op.k[op.k.length - 1];
    if (op.kind === 1) target[last] = op.v;
    else if (op.kind === 2) {
      if (!Array.isArray(target[last])) target[last] = [];
      const arr = target[last] as unknown[];
      if (typeof op.i === 'number') arr.length = Math.min(arr.length, op.i);
      if (Array.isArray(op.v)) arr.push(...op.v);
    }
  }
  return state;
}

const num = (v: unknown) => (typeof v === 'number' && Number.isFinite(v) ? v : undefined);
const str = (v: unknown) => (typeof v === 'string' && v.trim() ? v.trim() : undefined);

function toRequests(session: Record<string, any>): ChatRequest[] {
  const out: ChatRequest[] = [];
  for (const r of Array.isArray(session.requests) ? session.requests : []) {
    const t = num(r?.timestamp);
    if (!t || !r.requestId) continue;
    const meta = r.result?.metadata ?? {};
    // IDs vêm com prefixo de fornecedor ("copilot/auto", "github.copilot-chat/claude-sonnet-4").
    const chosen = str(r.modelId)?.replace(/^.*\//, '');
    const model = str(meta.resolvedModel)?.replace(/^.*\//, '') ?? chosen ?? '(desconhecido)';
    out.push({
      id: String(r.requestId),
      t,
      end: num(r.modelState?.completedAt),
      state: num(r.modelState?.value),
      model,
      chosen: chosen && chosen !== model ? chosen : undefined,
      mode: str(r.modeInfo?.telemetryModeId) ?? str(r.modeInfo?.kind) ?? str(r.agent?.id)?.replace(/^github\.copilot\./, '') ?? '—',
      credits: num(r.copilotCredits),
      promptTokens: num(r.promptTokens) ?? num(meta.promptTokens),
      outputTokens: num(r.completionTokens) ?? num(meta.outputTokens),
    });
  }
  return out;
}

/** Lê uma conversa, com cache por data/tamanho. Lança erro se o arquivo não puder ser lido. */
function parseFile(file: string, st: fs.Stats): Parsed {
  const hit = cache.get(file);
  if (hit && hit.mtime === st.mtimeMs && hit.size === st.size) return hit;
  const text = fs.readFileSync(file, 'utf8');
  const session = (file.endsWith('.jsonl') ? replay(text) : JSON.parse(text)) as Record<string, any> | undefined;
  const parsed: Parsed = {
    mtime: st.mtimeMs, size: st.size,
    title: str(session?.customTitle) ?? '(conversa sem título)',
    requests: session ? toRequests(session) : [],
  };
  cache.set(file, parsed);
  return parsed;
}

const SCAN_MS = 5_000;
/** Pedidos já respondidos sem créditos depois deste prazo indicam que o formato mudou. */
const CREDITS_GRACE_MS = 120_000;
/** Ao abrir a janela, pedidos mais antigos que isto são histórico e não são gravados. */
const STARTUP_WINDOW_MS = 15 * 60_000;

/**
 * Observa a pasta de conversas desta janela. Grava a branch ativa no instante
 * em que um pedido aparece e, quando o Copilot grava os créditos dele, registra
 * a linha em requests-AAAA-MM.jsonl. Erros vão para chat-error.json, e o
 * poller fica só com o total da fonte enquanto eles forem recentes.
 */
export class ChatWatcher implements vscode.Disposable {
  private timer?: NodeJS.Timeout;
  private readonly started = Date.now();
  private readonly recorded = new Set<string>();
  /** Pedidos vistos sem créditos ainda: branch do início e quando a resposta terminou. */
  private readonly pending = new Map<string, { r: string; b: string; doneAt?: number }>();
  private readonly mtimes = new Map<string, number>();
  private lastError = '';

  constructor(
    private readonly store: Store,
    /** Pasta chatSessions desta janela. */
    private readonly dir: string,
    /** Pasta de workspaceStorage ('' = janela sem pasta). */
    private readonly storageId: string,
    private readonly where: () => { r: string; b: string },
  ) {}

  start(): void {
    try {
      const since = localDate(new Date(Date.now() - 40 * 86_400_000));
      for (const l of this.store.readAll<RequestLine>('requests', since)) this.recorded.add(l.id);
    } catch (err) {
      this.fail(`Falha ao ler os pedidos já gravados: ${err instanceof Error ? err.message : err}`);
    }
    log.info(`Lendo pedidos do Copilot Chat em ${this.dir}`);
    this.scan();
    this.timer = setInterval(() => this.scan(), SCAN_MS);
  }

  private scan(): void {
    const now = Date.now();
    try {
      let files: string[];
      try {
        files = fs.readdirSync(this.dir).filter(f => f.endsWith('.jsonl'));
      } catch (err) {
        // Sem pasta: nenhuma conversa ainda nesta janela.
        if ((err as NodeJS.ErrnoException).code === 'ENOENT') return;
        throw err;
      }
      for (const f of files) {
        const full = path.join(this.dir, f);
        const st = fs.statSync(full);
        if (this.mtimes.get(full) === st.mtimeMs) continue;
        const firstLook = !this.mtimes.has(full);
        this.mtimes.set(full, st.mtimeMs);
        // Conversa sem alteração desde bem antes de abrir a janela: só histórico.
        if (firstLook && st.mtimeMs < this.started - STARTUP_WINDOW_MS) continue;
        const session = f.slice(0, -'.jsonl'.length);
        for (const req of parseFile(full, st).requests) this.track(req, session, now);
      }
      for (const [id, p] of this.pending) {
        if (p.doneAt && now - p.doneAt > CREDITS_GRACE_MS) {
          this.pending.delete(id);
          this.recorded.add(id);
          this.fail('Um pedido do Copilot Chat terminou sem o campo "copilotCredits": o formato das conversas pode ter mudado. O consumo segue pelo total da fonte, sem branch por pedido.');
        }
      }
    } catch (err) {
      this.fail(`Falha ao ler as conversas do Copilot Chat: ${err instanceof Error ? err.message : err}`);
    }
  }

  private track(req: ChatRequest, session: string, now: number): void {
    if (this.recorded.has(req.id)) return;
    let p = this.pending.get(req.id);
    if (!p) {
      if (req.t < this.started - STARTUP_WINDOW_MS) {
        this.recorded.add(req.id);
        return;
      }
      p = this.where();
      this.pending.set(req.id, p);
    }
    if (req.credits === undefined) {
      if (req.end && req.state === 1 && !p.doneAt) p.doneAt = req.end;
      return;
    }
    const line: RequestLine = {
      id: req.id, t: req.t, at: now, d: localDate(new Date(req.t)), r: p.r, b: p.b,
      m: req.model, chosen: req.chosen, mode: req.mode, c: req.credits,
      pt: req.promptTokens, ot: req.outputTokens, ms: req.end ? req.end - req.t : undefined,
      s: session, w: this.storageId,
    };
    this.store.appendRequest(line);
    this.recorded.add(req.id);
    this.pending.delete(req.id);
    log.info(`Pedido do chat: ${line.r} / ${line.b} · ${line.m} (${line.mode}): ${line.c.toFixed(2)} créditos`);
  }

  private fail(message: string): void {
    try { this.store.writeChatError(message); } catch { /* sem acesso à pasta de dados */ }
    if (message !== this.lastError) log.error(message);
    this.lastError = message;
  }

  dispose(): void {
    if (this.timer) clearInterval(this.timer);
  }
}

/** Título da conversa, lido do arquivo do Copilot; sem arquivo (conversa apagada), um rótulo genérico. */
function titleOf(userDir: string, w: string, session: string): string {
  const dir = w
    ? path.join(userDir, 'workspaceStorage', w, 'chatSessions')
    : path.join(userDir, 'globalStorage', 'emptyWindowChatSessions');
  const file = path.join(dir, `${session}.jsonl`);
  try {
    return parseFile(file, fs.statSync(file)).title;
  } catch {
    return '(conversa apagada)';
  }
}

/** Pedidos gravados a partir de uma data local, em ordem de horário. */
export function chatRequests(store: Store, userDir: string, fromDate?: string): ChatRequestView[] {
  const seen = new Set<string>();
  const titles = new Map<string, string>();
  const out: ChatRequestView[] = [];
  // Duas janelas sem pasta leem a mesma pasta de conversas: o mesmo pedido pode aparecer duas vezes.
  for (const l of store.readAll<RequestLine>('requests', fromDate)) {
    if (seen.has(l.id)) continue;
    seen.add(l.id);
    const key = `${l.w}/${l.s}`;
    if (!titles.has(key)) titles.set(key, titleOf(userDir, l.w, l.s));
    out.push({
      id: l.id, t: l.t, ms: l.ms, model: l.m, chosen: l.chosen, mode: l.mode, credits: l.c,
      promptTokens: l.pt, outputTokens: l.ot, title: titles.get(key)!,
    });
  }
  return out.sort((x, y) => x.t - y.t);
}
