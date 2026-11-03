import * as vscode from 'vscode';
import { GitInfo } from './git';
import { log } from './log';
import { Store, localDate } from './store';

const TICK_MS = 15_000;
// Grava a cada tick: o rateio enxerga o tempo das outras janelas quase em tempo real.
const FLUSH_MS = 15_000;

/**
 * Conta tempo ativo na branch atual. A janela conta como ativa se:
 * - está em foco e houve qualquer evento nos últimos N minutos; ou
 * - algum arquivo foi editado nos últimos N minutos, mesmo sem foco
 *   (ex.: o agent mode do Copilot trabalhando enquanto você está em outra janela).
 * Assim, janelas abertas em segundo plano sem uso não dividem o rateio.
 */
export class ActivityTracker implements vscode.Disposable {
  private lastActivity = Date.now();
  private lastEdit = 0;
  private pending = new Map<string, { r: string; b: string; s: number }>();
  private disposables: vscode.Disposable[] = [];
  private timers: NodeJS.Timeout[] = [];

  constructor(
    private readonly git: GitInfo,
    private readonly store: Store,
    private readonly idleMs: () => number,
  ) {}

  start(): void {
    const touch = () => { this.lastActivity = Date.now(); };
    this.disposables.push(
      vscode.workspace.onDidChangeTextDocument(e => {
        // O canal "output" muda sozinho com logs; não é atividade do usuário.
        if (e.contentChanges.length === 0 || e.document.uri.scheme === 'output') return;
        touch();
        if (e.document.uri.scheme === 'file') this.lastEdit = Date.now();
      }),
      vscode.workspace.onDidSaveTextDocument(touch),
      vscode.window.onDidChangeActiveTextEditor(touch),
      vscode.window.onDidChangeTextEditorSelection(touch),
      vscode.window.onDidChangeActiveTerminal(touch),
      vscode.window.onDidChangeWindowState(s => { if (s.focused) touch(); }),
    );
    this.timers.push(setInterval(() => this.tick(), TICK_MS), setInterval(() => this.flush(), FLUSH_MS));
  }

  isActive(): boolean {
    const now = Date.now();
    const idle = this.idleMs();
    const focusedAndUsed = vscode.window.state.focused && now - this.lastActivity <= idle;
    return focusedAndUsed || now - this.lastEdit <= idle;
  }

  private tick(): void {
    if (!this.isActive()) return;
    const ctx = this.git.current();
    if (!ctx) return;
    const key = `${ctx.repo}\u0000${ctx.branch}`;
    const cur = this.pending.get(key) ?? { r: ctx.repo, b: ctx.branch, s: 0 };
    cur.s += TICK_MS / 1000;
    this.pending.set(key, cur);
  }

  /** Grava o tempo acumulado. Chamado a cada 15 s e antes de cada atribuição. */
  flush(): void {
    if (this.pending.size === 0) return;
    const t = Date.now();
    const d = localDate();
    try {
      for (const [key, p] of this.pending) {
        this.store.appendActivity({ t, d, r: p.r, b: p.b, s: p.s });
        this.pending.delete(key);
      }
    } catch (err) {
      // Mantém o pendente para tentar de novo no próximo flush.
      log.error(`Falha ao gravar atividade em ${this.store.dir}: ${err instanceof Error ? err.message : err}`);
    }
  }

  dispose(): void {
    this.flush();
    this.timers.forEach(clearInterval);
    this.disposables.forEach(d => d.dispose());
  }
}
