import * as vscode from 'vscode';
import { ChatRequestView } from './chatlog';
import { GitInfo } from './git';
import { PollStatus } from './poller';
import { AuditRow, ReportOptions, auditRows, outsideByDate } from './report';
import { Audit, Store, localDate } from './store';

export interface DashboardDeps {
  store: Store;
  git: GitInfo;
  status: () => PollStatus;
  /** Descrição curta da fonte consultada (escopo, conta, URL). */
  source: () => string;
  /** Pedidos do Copilot Chat gravados, com o título da conversa. */
  requests: () => ChatRequestView[];
  /** Créditos de pedidos da auditoria aberta que a fonte ainda não contou. */
  live: (a: Audit) => number;
  /** Modo, pausa das sessões automáticas e nome tirado da branch. */
  report: () => ReportOptions;
}

/** Comandos que a webview pode disparar. */
const ALLOWED = new Set([
  'copilotTracker.startAudit', 'copilotTracker.stopAudit', 'copilotTracker.discardAudit',
  'copilotTracker.pollNow', 'copilotTracker.exportCsv', 'copilotTracker.showLogs',
  'copilotTracker.configure', 'copilotTracker.setToken', 'copilotTracker.useSession', 'copilotTracker.switchMode',
]);

export class Dashboard {
  private static panel?: vscode.WebviewPanel;
  private static deps?: DashboardDeps;

  static show(deps: DashboardDeps): void {
    this.deps = deps;
    if (this.panel) {
      this.panel.reveal();
      this.refresh();
      return;
    }
    const panel = vscode.window.createWebviewPanel(
      'copilotTracker', 'Auditorias do Copilot', vscode.ViewColumn.Active, { enableScripts: true, retainContextWhenHidden: true },
    );
    this.panel = panel;
    panel.webview.html = html(nonce());
    panel.onDidDispose(() => { this.panel = undefined; });
    panel.webview.onDidReceiveMessage((m: { type: string; id?: string }) => {
      if (m.type === 'ready') this.refresh();
      if (m.type === 'command' && m.id && ALLOWED.has(m.id)) void vscode.commands.executeCommand(m.id);
    });
  }

  static refresh(): void {
    if (!this.panel || !this.deps) return;
    const { store, git, status, source, requests, live, report } = this.deps;
    const state = store.readState();
    const opts = report();
    const audits: AuditRow[] = auditRows(store, state.audit, opts);
    void this.panel.webview.postMessage({
      type: 'data',
      audits,
      outside: outsideByDate(store),
      requests: requests(),
      live: state.audit ? live(state.audit) : 0,
      today: localDate(),
      current: git.current() ?? null,
      lastPoll: state.lastPoll ?? null,
      status: status(),
      source: source(),
      lagMinutes: vscode.workspace.getConfiguration('copilotTracker').get<number>('lagMinutes', 0),
      mode: opts.mode,
      gapMinutes: Math.round(opts.gapMs / 60_000),
      now: Date.now(),
    });
  }
}

function nonce(): string {
  const chars = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789';
  return Array.from({ length: 32 }, () => chars[Math.floor(Math.random() * chars.length)]).join('');
}

function html(n: string): string {
  return /* html */ `<!DOCTYPE html>
<html lang="pt-BR">
<head>
<meta charset="UTF-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'nonce-${n}'; script-src 'nonce-${n}';">
<meta name="viewport" content="width=device-width, initial-scale=1">
<style nonce="${n}">
  :root { --credit: var(--vscode-charts-orange); --live: var(--vscode-charts-red); }
  body { font-family: var(--vscode-font-family); font-size: var(--vscode-font-size); color: var(--vscode-foreground); padding: 20px 24px; max-width: 1000px; }
  header { display: flex; flex-wrap: wrap; align-items: baseline; justify-content: space-between; gap: 12px; margin-bottom: 16px; }
  h1 { font-size: 1.35em; font-weight: 600; margin: 0; }
  h2 { font-size: 1.1em; font-weight: 600; margin: 28px 0 8px; }
  .muted { color: var(--vscode-descriptionForeground); }
  .controls { display: flex; gap: 6px; align-items: center; flex-wrap: wrap; }
  .seg { display: inline-flex; border: 1px solid var(--vscode-panel-border); border-radius: 4px; overflow: hidden; }
  .seg button { background: transparent; color: var(--vscode-foreground); border: 0; padding: 4px 10px; cursor: pointer; font: inherit; }
  .seg button[aria-pressed="true"] { background: var(--vscode-button-secondaryBackground, var(--vscode-button-background)); color: var(--vscode-button-secondaryForeground, var(--vscode-button-foreground)); }
  .link { background: transparent; border: 0; color: var(--vscode-textLink-foreground); cursor: pointer; font: inherit; padding: 4px 6px; }
  .btn { background: var(--vscode-button-background); color: var(--vscode-button-foreground); border: 0; border-radius: 2px; padding: 6px 14px; cursor: pointer; font: inherit; }
  .btn:hover { background: var(--vscode-button-hoverBackground); }
  .btn.secondary { background: var(--vscode-button-secondaryBackground); color: var(--vscode-button-secondaryForeground); }
  .btn.secondary:hover { background: var(--vscode-button-secondaryHoverBackground); }
  button:focus-visible, tr[tabindex]:focus-visible { outline: 1px solid var(--vscode-focusBorder); outline-offset: 1px; }
  .card { border: 1px solid var(--vscode-panel-border); border-radius: 4px; padding: 14px 16px; margin-bottom: 20px; display: flex; flex-wrap: wrap; gap: 12px 24px; align-items: center; justify-content: space-between; }
  .card.live { border-color: var(--live); }
  .card .title { font-weight: 600; font-size: 1.1em; }
  .card .clock { font-size: 1.6em; font-weight: 600; font-variant-numeric: tabular-nums; }
  .card .actions { display: flex; gap: 8px; }
  .dot { display: inline-block; width: 9px; height: 9px; border-radius: 50%; background: var(--live); margin-right: 6px; vertical-align: 1px; }
  .warn { color: var(--vscode-editorWarning-foreground); }
  .totals { display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 1px; background: var(--vscode-panel-border); border: 1px solid var(--vscode-panel-border); margin-bottom: 8px; }
  .totals div { background: var(--vscode-editor-background); padding: 10px 14px; }
  .totals b { display: block; font-size: 1.5em; font-weight: 600; font-variant-numeric: tabular-nums; }
  .totals span { color: var(--vscode-descriptionForeground); }
  .scroll { overflow-x: auto; }
  table { width: 100%; border-collapse: collapse; font-variant-numeric: tabular-nums; min-width: 640px; }
  th { text-align: right; font-weight: 500; color: var(--vscode-descriptionForeground); padding: 6px 8px; border-bottom: 1px solid var(--vscode-panel-border); }
  th:first-child, td:first-child, th.l, td.l { text-align: left; }
  td { text-align: right; padding: 6px 8px; border-bottom: 1px solid var(--vscode-panel-border); }
  tr.audit { cursor: pointer; }
  tr.audit:hover { background: var(--vscode-list-hoverBackground); }
  tr.audit td:first-child::before { content: "▸ "; color: var(--vscode-descriptionForeground); }
  tr.audit.open td:first-child::before { content: "▾ "; }
  tr.detail td { background: var(--vscode-editor-inactiveSelectionBackground, transparent); text-align: left; padding: 8px 12px 12px 26px; }
  .detail table { min-width: 0; margin-top: 6px; }
  .detail td, .detail th { padding: 3px 8px; border-bottom-color: transparent; font-size: 0.95em; }
  .text { max-width: 300px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .chips { display: flex; flex-wrap: wrap; gap: 6px; }
  .chip { border: 1px solid var(--vscode-panel-border); border-radius: 10px; padding: 1px 8px; }
  .kind { font-size: 0.85em; border: 1px solid var(--vscode-panel-border); border-radius: 8px; padding: 0 6px; margin-left: 6px; color: var(--vscode-descriptionForeground); }
  .bars { width: 140px; }
  .bar { position: relative; height: 8px; background: var(--vscode-panel-border); border-radius: 2px; }
  .bar i { position: absolute; left: 0; top: 0; bottom: 0; background: var(--credit); border-radius: 2px; }
  .empty { padding: 24px 0 8px; line-height: 1.7; }
  .empty ol { margin: 8px 0 0; padding-left: 20px; }
  .note { color: var(--vscode-descriptionForeground); margin-top: 20px; line-height: 1.5; }
  kbd { border: 1px solid var(--vscode-panel-border); border-radius: 3px; padding: 0 4px; font-size: 0.9em; }
  .banner { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 8px; padding: 8px 12px; margin-bottom: 16px; border: 1px solid var(--vscode-inputValidation-warningBorder); background: var(--vscode-inputValidation-warningBackground); }
  .banner.error { border-color: var(--vscode-inputValidation-errorBorder); background: var(--vscode-inputValidation-errorBackground); }
  .banner .msg { flex: 1 1 320px; line-height: 1.4; }
  [hidden] { display: none !important; }
</style>
</head>
<body>
<header>
  <div>
    <h1>Auditorias do Copilot</h1>
    <div class="muted" id="where"></div>
  </div>
  <div class="controls">
    <div class="seg" role="group" aria-label="Período">
      <button data-p="1" aria-pressed="false">Hoje</button>
      <button data-p="7" aria-pressed="true">7 dias</button>
      <button data-p="30" aria-pressed="false">30 dias</button>
      <button data-p="0" aria-pressed="false">Tudo</button>
    </div>
    <button class="link" data-cmd="copilotTracker.exportCsv">Exportar CSV</button>
    <button class="link" data-cmd="copilotTracker.pollNow" title="Lê o consumo na fonte agora">Atualizar</button>
    <button class="link" data-cmd="copilotTracker.showLogs">Logs</button>
    <button class="link" data-cmd="copilotTracker.switchMode" id="modeBtn" title="Alterna entre modo automático e manual"></button>
  </div>
</header>
<div class="banner" id="banner" role="alert" hidden>
  <span class="msg" id="bannerMsg"></span>
  <span><button class="link" id="bannerFix"></button><button class="link" data-cmd="copilotTracker.pollNow">Tentar de novo</button></span>
</div>
<section class="card" id="card" aria-live="polite"></section>
<section class="totals" id="totals"></section>
<div id="lists">
  <h2>Auditorias</h2>
  <div class="scroll"><table id="auditTable"></table></div>
  <h2>Por projeto / branch</h2>
  <div class="scroll"><table id="branchTable"></table></div>
</div>
<div class="empty" id="emptyAuto" hidden>
  <strong>Nenhum consumo com branch neste período.</strong>
  <p>No modo automático não é preciso clicar em nada: cada pedido do Copilot Chat vai para o projeto e a branch da janela onde foi feito. Pedidos seguidos na mesma branch formam uma sessão.</p>
  <p class="muted">Para tarefas em paralelo, use uma janela por projeto (ou um <code>git worktree</code> por branch). Quer dar um nome à tarefa? Use <strong>Auditoria com nome</strong>: ela recebe só os pedidos da branch dela.</p>
</div>
<div class="empty" id="empty" hidden>
  <strong>Nenhuma auditoria neste período.</strong>
  <ol>
    <li>Abra um arquivo do projeto, na branch em que vai trabalhar.</li>
    <li>Clique em <strong>● Auditar</strong> na barra de status (ou <kbd>Ctrl+Alt+Shift+A</kbd>) e dê um nome à tarefa, se quiser.</li>
    <li>Use o Copilot normalmente. Ao terminar, clique no cronômetro da barra de status para finalizar.</li>
  </ol>
  <p class="muted">Todo o consumo do Copilot entre o início e o fim vai para a branch da auditoria. Fora de uma auditoria, ele só aparece no total "fora de auditoria".</p>
</div>
<p class="note" id="note"></p>
<script nonce="${n}">
  const vscode = acquireVsCodeApi();
  let data = null;
  let period = 7;
  const openRows = new Set();

  const fmtCr = v => v.toLocaleString('pt-BR', { maximumFractionDigits: 1, minimumFractionDigits: 1 });
  const fmtCr2 = v => v.toLocaleString('pt-BR', { maximumFractionDigits: 2, minimumFractionDigits: 2 });
  const fmtUsd = v => 'US$ ' + v.toLocaleString('pt-BR', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
  const fmtDur = ms => { const m = Math.max(0, Math.round(ms / 60000)); return m < 60 ? m + ' min' : Math.floor(m / 60) + 'h' + String(m % 60).padStart(2, '0'); };
  const fmtClock = ms => { const s = Math.max(0, Math.floor(ms / 1000)); const p = x => String(x).padStart(2, '0'); return p(Math.floor(s / 3600)) + ':' + p(Math.floor(s / 60) % 60) + ':' + p(s % 60); };
  const fmtWhen = t => new Date(t).toLocaleString('pt-BR', { day: '2-digit', month: '2-digit', hour: '2-digit', minute: '2-digit' });
  const fmtTime = t => new Date(t).toLocaleTimeString('pt-BR', { hour: '2-digit', minute: '2-digit' });
  const fmtTok = v => v === undefined || v === null ? '—' : v >= 1000 ? (v / 1000).toLocaleString('pt-BR', { maximumFractionDigits: 1 }) + ' mil' : String(v);
  const esc = s => String(s).replace(/[&<>"]/g, ch => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[ch]));
  const name = a => (a.label ? esc(a.label) : '<span class="muted">' + (a.kind === 'auto' ? esc(a.branch) : 'sem nome') + '</span>') +
    (a.kind === 'auto' ? '<span class="kind" title="Sessão automática: pedidos seguidos nesta branch">auto</span>' : '');
  const auto = () => data.mode === 'auto';
  const manualOpen = () => data.audits.find(x => x.open && x.kind === 'manual');
  const elapsed = a => (a.end || Date.now()) - a.start;

  function cutoff() {
    if (!data || period === 0) return '';
    const d = new Date(data.today + 'T12:00:00');
    d.setDate(d.getDate() - (period - 1));
    return d.toISOString().slice(0, 10);
  }

  function renderBanner() {
    const st = data.status;
    const banner = document.getElementById('banner');
    banner.hidden = st.kind === 'ok';
    if (st.kind === 'ok') return;
    banner.classList.toggle('error', st.kind === 'error');
    document.getElementById('bannerMsg').textContent = st.message + (st.at ? ' (' + fmtTime(st.at) + ')' : '');
    const fix = document.getElementById('bannerFix');
    const sessionFix = st.kind === 'needs-setup';
    const tokenFix = !sessionFix && /token/i.test(st.message) && !/billing/i.test(st.message);
    fix.textContent = sessionFix ? 'Usar sessão do Copilot' : tokenFix ? 'Configurar token' : 'Configurar conexão';
    fix.dataset.cmd = sessionFix ? 'copilotTracker.useSession' : tokenFix ? 'copilotTracker.setToken' : 'copilotTracker.configure';
  }

  function renderCard() {
    const card = document.getElementById('card');
    const a = manualOpen();
    const cur = data.current;
    card.classList.toggle('live', !!a);
    if (!a && auto()) {
      const s = cur && data.audits.find(x => x.kind === 'auto' && x.open && x.repo === cur.repo && x.branch === cur.branch);
      card.innerHTML = '<div><div class="title">Modo automático</div><div class="muted">' +
        (cur ? 'Pedidos do Copilot Chat nesta janela vão para <strong>' + esc(cur.repo) + '</strong> / <strong>' + esc(cur.branch) + '</strong>.'
             : 'Abra um arquivo do projeto: os pedidos vão para a branch dele.') + '</div></div>' +
        (s ? '<div><div class="clock">' + fmtCr2(s.credits) + ' cr</div><div class="muted">sessão desde ' + fmtTime(s.start) + ' · ' + s.reqIds.length +
          ' pedido' + (s.reqIds.length === 1 ? '' : 's') + ' · ' + fmtTok(s.promptTokens) + ' → ' + fmtTok(s.outputTokens) + ' tokens</div></div>'
           : '<div class="muted">Sem pedidos nesta branch nos últimos ' + data.gapMinutes + ' min.</div>') +
        '<div class="actions"><button class="btn secondary" data-cmd="copilotTracker.startAudit"' + (cur ? '' : ' disabled') +
        ' title="Dá um nome à tarefa; recebe só os pedidos desta branch">Auditoria com nome</button></div>';
      return;
    }
    if (!a) {
      card.innerHTML = '<div><div class="title">Nenhuma auditoria em andamento</div><div class="muted">' +
        (cur ? 'Vai medir em <strong>' + esc(cur.repo) + '</strong> / <strong>' + esc(cur.branch) + '</strong>.'
             : 'Abra um arquivo do projeto para medir na branch dele.') +
        ' Atalho: <kbd>Ctrl+Alt+Shift+A</kbd></div></div>' +
        '<div class="actions"><button class="btn" data-cmd="copilotTracker.startAudit"' + (cur ? '' : ' disabled') + '>● Iniciar auditoria</button></div>';
      return;
    }
    const elsewhere = cur && (cur.repo !== a.repo || cur.branch !== a.branch);
    const closing = !!a.end;
    const total = a.credits + (data.live || 0);
    card.innerHTML = '<div><div class="title"><span class="dot"></span>' + name(a) + '</div>' +
      '<div class="muted">' + esc(a.repo) + ' / ' + esc(a.branch) + ' · desde ' + fmtTime(a.start) + '</div>' +
      (elsewhere ? '<div class="warn">Você está em ' + esc(cur.repo) + ' / ' + esc(cur.branch) + (auto()
        ? '. Os pedidos daqui não entram na auditoria; vão para a sessão automática desta branch.'
        : ', mas o consumo continua indo para esta auditoria.') + '</div>' : '') +
      (closing ? '<div class="muted">Finalizada; fechando o total depois do atraso configurado (' + data.lagMinutes + ' min).</div>' : '') +
      '</div><div><div class="clock" id="clock">' + fmtClock(elapsed(a)) + '</div><div class="muted">' + fmtCr2(total) + ' créditos' +
      (data.live > 0 ? ' (' + fmtCr2(data.live) + ' de pedidos ainda não lidos na fonte)' : '') + '</div></div>' +
      (closing ? '' : '<div class="actions"><button class="btn" data-cmd="copilotTracker.stopAudit">Finalizar</button>' +
        '<button class="btn secondary" data-cmd="copilotTracker.discardAudit" title="Iniciada por engano: o consumo sai da auditoria">Descartar</button></div>');
  }

  /** Pedidos do chat que entraram na auditoria ou na sessão. */
  function requestsOf(a) {
    const ids = new Set(a.reqIds);
    return data.requests.filter(r => ids.has(r.id));
  }

  function detail(a) {
    const models = Object.entries(a.models).sort((x, y) => y[1].credits - x[1].credits);
    let h = '<div class="muted">' + fmtWhen(a.start) + ' → ' + (a.end && !(a.kind === 'auto' && a.open) ? fmtWhen(a.end) : 'agora') +
      (a.reason === 'inatividade' ? ' · encerrada por inatividade' : '') +
      (a.kind === 'auto' ? ' · sessão automática (' + (a.open ? 'encerra após ' + data.gapMinutes + ' min sem pedidos' : 'encerrada por pausa') + ')' : '') +
      ' · ' + fmtTok(a.promptTokens) + ' → ' + fmtTok(a.outputTokens) + ' tokens</div>';
    const live = a.kind === 'manual' && a.open && data.live > 0 ? '<span class="chip" title="Pedidos do chat que a fonte ainda não contou; entram na próxima leitura">ainda não lido: ' + fmtCr2(data.live) + '</span>' : '';
    if (models.length || live) {
      h += '<div class="chips" style="margin-top:6px">' + live + models.map(([m, t]) => '<span class="chip"' + (m === '(sem detalhe)' ? ' title="Consumo que a fonte mostrou sem um pedido do chat correspondente (ex.: Copilot CLI, github.com)"' : '') + '>' +
        esc(m === '(sem detalhe)' ? 'sem detalhe de modelo' : m) + ': ' + fmtCr2(t.credits) + '</span>').join('') + '</div>';
    }
    const reqs = requestsOf(a);
    if (!reqs.length) return h + '<div class="muted" style="margin-top:6px">Nenhum pedido do Copilot Chat registrado aqui.</div>';
    h += '<table><thead><tr><th class="l">Horário</th><th class="l">Conversa</th><th class="l">Modelo</th><th class="l">Modo</th><th>Tokens</th><th>Créditos</th></tr></thead><tbody>';
    for (const r of reqs) {
      h += '<tr><td class="l">' + fmtTime(r.t) + (r.ms ? ' <span class="muted">· ' + Math.max(1, Math.round(r.ms / 1000)) + ' s</span>' : '') +
        '</td><td class="l text" title="' + esc(r.title) + '">' + esc(r.title) + '</td><td class="l">' + esc(r.model) +
        (r.chosen ? ' <span class="muted">(' + esc(r.chosen) + ')</span>' : '') + '</td><td class="l muted">' + esc(r.mode) +
        '</td><td class="muted">' + fmtTok(r.promptTokens) + ' → ' + fmtTok(r.outputTokens) + '</td><td>' + fmtCr2(r.credits) + '</td></tr>';
    }
    return h + '</tbody></table>';
  }

  function render() {
    if (!data) return;
    renderBanner();
    renderCard();
    const cur = data.current;
    document.getElementById('where').innerHTML = cur
      ? 'Agora em <strong>' + esc(cur.repo) + '</strong> / <strong>' + esc(cur.branch) + '</strong>'
      : 'Nenhum repositório aberto nesta janela.';

    const from = cutoff();
    const list = data.audits.filter(a => a.date >= from);
    const liveOf = a => a.kind === 'manual' && a.open ? data.live || 0 : 0;
    const credits = a => a.credits + liveOf(a);
    const tc = list.reduce((s, a) => s + credits(a), 0);
    const ta = list.reduce((s, a) => s + a.amount + liveOf(a) * 0.01, 0);
    const tt = list.reduce((s, a) => s + elapsed(a), 0);
    const tok = list.reduce((s, a) => s + a.promptTokens + a.outputTokens, 0);
    const outside = Object.entries(data.outside).filter(([d]) => d >= from).reduce((s, [, c]) => s + c, 0);
    document.getElementById('modeBtn').textContent = auto() ? 'Modo: automático' : 'Modo: manual';
    document.getElementById('totals').innerHTML =
      '<div><b>' + fmtCr(tc) + '</b><span>' + (auto() ? 'créditos com branch' : 'créditos em auditorias') + '</span></div>' +
      '<div><b>' + list.length + '</b><span>' + (auto() ? 'sessões e auditorias' : 'auditoria' + (list.length === 1 ? '' : 's')) + '</span></div>' +
      '<div><b>' + fmtDur(tt) + '</b><span>' + (auto() ? 'tempo em sessões' : 'tempo auditado') + '</span></div>' +
      '<div><b>' + fmtTok(tok) + '</b><span>tokens</span></div>' +
      '<div><b>' + fmtUsd(ta) + '</b><span>valor de tabela</span></div>' +
      '<div><b>' + fmtCr(Math.max(0, outside)) + '</b><span' + (auto() ? ' title="Consumo que a fonte mostrou além dos pedidos do chat: Copilot CLI, github.com, outra IDE"' : '') + '>' +
        (auto() ? 'créditos sem branch' : 'créditos fora de auditoria') + '</span></div>';

    const empty = list.length === 0;
    document.getElementById('empty').hidden = !empty || auto();
    document.getElementById('emptyAuto').hidden = !empty || !auto();
    document.getElementById('lists').hidden = empty;

    if (!empty) {
      let h = '<thead><tr><th>Tarefa</th><th class="l">Projeto / branch</th><th>Início</th><th>Duração</th><th>Tokens</th><th>Créditos</th><th>Créd./hora</th></tr></thead><tbody>';
      for (const a of list) {
        const open = openRows.has(a.id);
        const hours = elapsed(a) / 3600000;
        h += '<tr class="audit' + (open ? ' open' : '') + '" data-row="' + esc(a.id) + '" tabindex="0" aria-expanded="' + open + '"><td class="text">' + name(a) +
          (a.open ? ' <span class="dot" title="em andamento"></span>' : '') + '</td><td class="l">' + esc(a.repo) + ' / ' + esc(a.branch) +
          '</td><td class="muted">' + fmtWhen(a.start) + '</td><td>' + fmtDur(elapsed(a)) + '</td><td class="muted">' + fmtTok(a.promptTokens + a.outputTokens) +
          '</td><td>' + fmtCr2(credits(a)) + '</td><td class="muted">' + (hours >= 0.05 ? fmtCr(credits(a) / hours) : '–') + '</td></tr>';
        if (open) h += '<tr class="detail"><td colspan="7">' + detail(a) + '</td></tr>';
      }
      document.getElementById('auditTable').innerHTML = h + '</tbody>';

      const groups = new Map();
      for (const a of list) {
        const key = a.repo + '\\u0000' + a.branch;
        const g = groups.get(key) || { repo: a.repo, branch: a.branch, n: 0, ms: 0, credits: 0, tok: 0 };
        g.n++; g.ms += elapsed(a); g.credits += credits(a); g.tok += a.promptTokens + a.outputTokens;
        groups.set(key, g);
      }
      const gs = [...groups.values()].sort((x, y) => y.credits - x.credits);
      let b = '<thead><tr><th>Projeto / branch</th><th>' + (auto() ? 'Sessões' : 'Auditorias') + '</th><th>Tempo</th><th>Tokens</th><th>Créditos</th><th>% do total</th><th class="bars"></th></tr></thead><tbody>';
      for (const g of gs) {
        const pct = tc ? 100 * g.credits / tc : 0;
        b += '<tr><td>' + esc(g.repo) + ' / ' + esc(g.branch) + '</td><td>' + g.n + '</td><td>' + fmtDur(g.ms) + '</td><td class="muted">' + fmtTok(g.tok) + '</td><td>' + fmtCr2(g.credits) +
          '</td><td class="muted">' + pct.toLocaleString('pt-BR', { maximumFractionDigits: 1 }) + '%</td><td class="bars"><div class="bar"><i style="width:' + pct.toFixed(1) + '%"></i></div></td></tr>';
      }
      document.getElementById('branchTable').innerHTML = b + '</tbody>';
    }

    const last = data.lastPoll ? fmtTime(data.lastPoll) : 'nunca';
    document.getElementById('note').textContent =
      'Fonte: ' + data.source + '. Última leitura: ' + last + '. O valor em US$ é o preço de tabela dos créditos (US$ 0,01 cada), não a cobrança: créditos dentro da franquia do plano não geram custo extra.';
  }

  function toggle(id) { openRows.has(id) ? openRows.delete(id) : openRows.add(id); render(); }

  document.querySelectorAll('.seg button').forEach(btn => btn.addEventListener('click', () => {
    period = Number(btn.dataset.p);
    document.querySelectorAll('.seg button').forEach(b => b.setAttribute('aria-pressed', String(b === btn)));
    render();
  }));
  document.addEventListener('click', e => {
    const id = e.target.closest('[data-cmd]')?.dataset.cmd;
    if (id) { vscode.postMessage({ type: 'command', id }); return; }
    const row = e.target.closest('[data-row]')?.dataset.row;
    if (row) toggle(row);
  });
  document.addEventListener('keydown', e => {
    const row = e.target.closest && e.target.closest('[data-row]');
    if (row && (e.key === 'Enter' || e.key === ' ')) { e.preventDefault(); toggle(row.dataset.row); }
  });
  // Cronômetro do cartão sem redesenhar a página.
  setInterval(() => {
    const a = data && data.audits.find(x => x.kind === 'manual' && x.open && !x.end);
    const el = document.getElementById('clock');
    if (a && el) el.textContent = fmtClock(elapsed(a));
  }, 1000);
  window.addEventListener('message', e => { if (e.data.type === 'data') { data = e.data; render(); } });
  vscode.postMessage({ type: 'ready' });
</script>
</body>
</html>`;
}
