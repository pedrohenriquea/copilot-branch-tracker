import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';
import { ActivityTracker } from './activity';
import { ChatRequestView, ChatWatcher, chatRequests } from './chatlog';
import { Dashboard } from './dashboard';
import { GitInfo } from './git';
import { log } from './log';
import { OUTSIDE_AUDIT_REPO, Poller, TOKEN_KEY, auditName, describeError, notifyError } from './poller';
import { AuditRow, ReportOptions, auditRows, openAutoSession, toCsv } from './report';
import { diagnoseSession, pickSession, saveSessionConfig } from './session';
import { Audit, RequestLine, Store, localDate } from './store';
import { readConfig, resolveEndpoint } from './usage';

/** IDs anteriores da extensão, cujo histórico é importado na primeira ativação. */
const LEGACY_IDS = ['pedro-amaral.copilot-branch-tracker'];

export async function activate(context: vscode.ExtensionContext): Promise<void> {
  context.subscriptions.push(log);
  log.info(`Ativada (v${context.extension.packageJSON.version}). Dados em ${context.globalStorageUri.fsPath}`);

  const store = new Store(context.globalStorageUri.fsPath);
  // Até a 0.3.x o publisher era "pedro-amaral": traz o histórico dessa pasta.
  for (const old of LEGACY_IDS) {
    try {
      const n = store.importFrom(path.join(path.dirname(store.dir), old));
      if (n > 0) {
        log.info(`Histórico importado de ${old}: ${n} arquivo(s).`);
        void vscode.window.showInformationMessage(
          'Copilot Tracker: histórico da versão anterior importado. Se não houver sessão do Copilot conectada, rode "Copilot Tracker: Configurar conexão".');
      }
    } catch (err) {
      log.error(`Falha ao importar histórico de ${old}: ${err instanceof Error ? err.message : err}`);
    }
  }
  const git = new GitInfo();
  try {
    await git.init();
  } catch (err) {
    log.error(`Extensão Git indisponível; tempo por branch não será contado: ${err instanceof Error ? err.message : err}`);
  }

  // Pedidos do Copilot Chat desta janela: o Copilot grava as conversas na pasta
  // de workspaceStorage da janela (ou numa pasta comum, em janelas sem pasta).
  const userDir = path.resolve(context.globalStorageUri.fsPath, '..', '..');
  const storageId = context.storageUri ? path.basename(path.dirname(context.storageUri.fsPath)) : '';
  const chatDir = storageId
    ? path.join(userDir, 'workspaceStorage', storageId, 'chatSessions')
    : path.join(userDir, 'globalStorage', 'emptyWindowChatSessions');
  const watcher = new ChatWatcher(store, chatDir, storageId, () => {
    const ctx = git.current();
    return ctx ? { r: ctx.repo, b: ctx.branch } : { r: '(sem workspace)', b: '-' };
  });
  context.subscriptions.push(watcher);
  const readRequests = (): ChatRequestView[] => {
    try {
      return chatRequests(store, userDir);
    } catch (err) {
      log.error(`Falha ao ler os pedidos do Copilot Chat: ${err instanceof Error ? err.message : err}`);
      return [];
    }
  };

  const tracker = new ActivityTracker(git, store, () => readConfig().idleMinutes * 60_000);
  const poller = new Poller(store, tracker, context.secrets);

  const describeSource = () => {
    const cfg = readConfig();
    if (!cfg.account) return 'não configurada';
    if (cfg.scope === 'session') return `sessão do Copilot de ${cfg.account} (estimado pela cota)`;
    if (cfg.apiUrl) return `URL personalizada (${resolveEndpoint(cfg)})`;
    const label = { organization: 'organização', enterprise: 'enterprise', user: 'conta pessoal' }[cfg.scope] ?? 'organização';
    return `${label} ${cfg.account}`;
  };

  const reportOptions = (fromDate?: string): ReportOptions => {
    const cfg = readConfig();
    return { mode: cfg.mode, gapMs: cfg.autoGapMinutes * 60_000, labelPattern: cfg.autoLabelPattern, fromDate };
  };

  const exportCsv = async () => {
    const uri = await vscode.window.showSaveDialog({
      filters: { CSV: ['csv'] },
      defaultUri: vscode.Uri.file(`auditorias-copilot-${localDate()}.csv`),
    });
    if (!uri) return;
    await vscode.workspace.fs.writeFile(uri, Buffer.from(toCsv(auditRows(store, store.readState().audit, reportOptions())), 'utf8'));
    void vscode.window.showInformationMessage(`CSV exportado: ${uri.fsPath}`);
  };

  // Conferência dos créditos do chat: a 1ª execução marca o total da fonte; a
  // seguinte compara o quanto ele cresceu com a soma dos pedidos gravados no intervalo.
  let check: { at: number; credits: number; source: string } | undefined;
  const verifyChat = async () => {
    let r: Awaited<ReturnType<Poller['test']>>;
    try {
      r = await vscode.window.withProgress(
        { location: vscode.ProgressLocation.Notification, title: 'Copilot Tracker: lendo a fonte...' },
        () => poller.test(),
      );
    } catch (err) {
      const message = describeError(err);
      log.error(`Conferência: leitura da fonte falhou: ${message}`);
      void notifyError(message);
      return;
    }
    const begin = async () => {
      check = { at: Date.now(), credits: r.total.credits, source: r.source };
      log.info(`Conferência iniciada: ${r.total.credits.toFixed(2)} créditos ${r.period} em ${r.source}.`);
      void vscode.window.showInformationMessage(
        `Copilot Tracker: conferência iniciada (${r.total.credits.toFixed(1)} créditos ${r.period}). ` +
        'Faça alguns pedidos no Copilot Chat, espere um ou dois minutos e rode o comando de novo.');
    };
    if (!check || check.source !== r.source) return begin();

    const since = check.at;
    const seen = new Set<string>();
    const reqs = store.readAll<RequestLine>('requests', localDate(new Date(since - 86_400_000)))
      .filter(q => q.at > since && !seen.has(q.id) && seen.add(q.id));
    const chat = reqs.reduce((s, q) => s + q.c, 0);
    const src = r.total.credits - check.credits;
    const diff = src - chat;
    const pct = chat > 0 ? ` (${(100 * diff / chat).toLocaleString('pt-BR', { maximumFractionDigits: 1 })}%)` : '';
    const when = new Date(since).toLocaleTimeString('pt-BR', { hour: '2-digit', minute: '2-digit' });
    const summary = `Desde ${when}: a fonte cresceu ${src.toFixed(2)} créditos e os pedidos do chat somam ${chat.toFixed(2)} ` +
      `(${reqs.length} pedido(s)). Diferença: ${diff >= 0 ? '+' : ''}${diff.toFixed(2)}${pct}.`;
    log.info(`Conferência: ${summary} Fonte ${r.source}.`);
    for (const q of reqs) log.info(`  ${new Date(q.t).toLocaleTimeString()} ${q.r} / ${q.b} · ${q.m}: ${q.c.toFixed(4)}`);
    const pick = await vscode.window.showInformationMessage(
      `Copilot Tracker: ${summary} A sessão arredonda a cota em 0,1 crédito e a API de billing pode atrasar; ` +
      'diferenças pequenas ou temporárias são esperadas.', 'Recomeçar', 'Ver logs');
    if (pick === 'Recomeçar') await begin();
    else if (pick === 'Ver logs') log.show();
  };

  const testConnection = async () => {
    try {
      const r = await vscode.window.withProgress(
        { location: vscode.ProgressLocation.Notification, title: 'Copilot Tracker: testando conexão...' },
        () => poller.test(),
      );
      log.info(`Teste OK: ${r.source} (usuário ${r.user}) → ${r.total.credits.toFixed(2)} créditos ${r.period}`);
      void vscode.window.showInformationMessage(
        `Copilot Tracker: conexão OK. ${r.user} tem ${r.total.credits.toFixed(1)} créditos ${r.period} em ${describeSource()}.`);
    } catch (err) {
      const message = describeError(err);
      log.error(`Teste falhou: ${message}`);
      void notifyError(message, /401/.test(message) && readConfig().scope !== 'session');
    }
  };

  let configTimer: NodeJS.Timeout | undefined;

  const configure = async () => {
    const cfg = readConfig();
    type Pick = vscode.QuickPickItem & { value: 'session' | 'user' | 'organization' | 'enterprise' | 'custom' };
    const isCurrent = (v: Pick['value']) => (v === 'custom' ? !!cfg.apiUrl && cfg.scope !== 'session' : !cfg.apiUrl && cfg.scope === v) ? '$(check) atual' : '';
    const picked = await vscode.window.showQuickPick<Pick>([
      { value: 'session', label: 'Sessão do Copilot (sem token)', description: isCurrent('session'), detail: 'Usa a conta GitHub conectada ao VS Code. Estimado pela cota mensal; sem detalhe por modelo.' },
      { value: 'user', label: 'Conta pessoal', description: isCurrent('user'), detail: 'Copilot Pro/Pro+ pago por você: api.github.com/users/{login}/settings/billing/ai_credit/usage' },
      { value: 'organization', label: 'Organização', description: isCurrent('organization'), detail: 'api.github.com/organizations/{conta}/settings/billing/ai_credit/usage' },
      { value: 'enterprise', label: 'Enterprise', description: isCurrent('enterprise'), detail: 'api.github.com/enterprises/{conta}/settings/billing/ai_credit/usage' },
      { value: 'custom', label: 'URL personalizada', description: isCurrent('custom'), detail: cfg.apiUrl || 'Endpoint completo; use {account} onde entra a conta' },
    ], { title: 'Copilot Tracker: onde o Copilot é cobrado?', ignoreFocusOut: true });
    if (!picked) return;

    const c = vscode.workspace.getConfiguration('copilotTracker');
    // Grava onde o valor já estiver definido, para a configuração do workspace não sobrepor a mudança.
    const save = (key: string, value: string) => {
      const target = c.inspect(key)?.workspaceValue !== undefined
        ? vscode.ConfigurationTarget.Workspace : vscode.ConfigurationTarget.Global;
      return c.update(key, value, target);
    };

    if (picked.value === 'session') {
      const how = await vscode.window.showQuickPick(
        [
          { label: 'Usar a conta GitHub já conectada ao VS Code', choose: false },
          { label: 'Escolher outra conta GitHub', description: 'ex.: a conta da empresa', choose: true },
        ],
        { title: 'Copilot Tracker: qual conta acompanhar?', ignoreFocusOut: true },
      );
      if (!how) return;
      let session: vscode.AuthenticationSession;
      try {
        ({ session } = await pickSession(how.choose));
      } catch (err) {
        log.error(`Sem sessão GitHub: ${err instanceof Error ? err.message : err}`);
        void vscode.window.showWarningMessage(`Copilot Tracker: não foi possível obter a sessão GitHub do VS Code. ${err instanceof Error ? err.message : ''}`);
        return;
      }
      await saveSessionConfig(session.account.label);
      log.info(`Conexão alterada para ${describeSource()}`);
      return applyAndCheck();
    }

    let apiUrl = '';
    if (picked.value === 'custom') {
      const typed = await vscode.window.showInputBox({
        title: 'URL do endpoint de uso de AI credits',
        value: cfg.apiUrl || 'https://api.github.com/organizations/{account}/settings/billing/ai_credit/usage',
        prompt: '{account} é trocado pela conta. Os parâmetros year, month, day e user são adicionados automaticamente.',
        ignoreFocusOut: true,
        validateInput: v => /^https?:\/\/\S+$/.test(v.trim()) ? undefined : 'Informe uma URL http(s) válida.',
      });
      if (typed === undefined) return;
      apiUrl = typed.trim();
    }

    // Conta pessoal: sugere o login da sessão GitHub do VS Code.
    let suggested = cfg.account;
    if (picked.value === 'user' && cfg.scope !== 'user') {
      try {
        const session = await vscode.authentication.getSession('github', ['read:user'], { silent: true });
        suggested = session?.account.label ?? suggested;
      } catch { /* sem sessão */ }
    }
    const titles = { user: 'Seu login no GitHub', enterprise: 'Slug da enterprise', organization: 'Slug da organização', custom: 'Conta usada no {account}' };
    const account = await vscode.window.showInputBox({
      title: titles[picked.value],
      value: suggested,
      prompt: 'Como aparece na URL do GitHub (ex.: github.com/minha-org → minha-org).',
      ignoreFocusOut: true,
      validateInput: v => v.trim() ? undefined : 'Obrigatório.',
    });
    if (account === undefined) return;

    if (picked.value !== 'custom') await save('scope', picked.value);
    else if (cfg.scope === 'session') await save('scope', 'organization');
    await save('apiUrl', apiUrl);
    await save('account', account.trim());
    log.info(`Conexão alterada para ${describeSource()}`);
    await applyAndCheck();
  };

  const pollNow = () => vscode.window.withProgress(
    { location: vscode.ProgressLocation.Window, title: 'Copilot Tracker: consultando API' },
    () => poller.poll(true),
  );

  // Consulta logo após uma mudança feita pelos comandos; erros já viram aviso no poller.
  const applyAndCheck = async () => {
    if (configTimer) clearTimeout(configTimer);
    await pollNow();
    if (poller.current.kind === 'ok') {
      void vscode.window.showInformationMessage(`Copilot Tracker: conexão OK com ${describeSource()}.`);
    }
  };

  // Item único da barra de status. Modo automático: créditos da sessão da branch
  // atual, sem clique. Modo manual: "● Auditar" inicia. Com auditoria em
  // andamento, cronômetro e créditos, finaliza com um clique. Problemas de
  // conexão aparecem no mesmo item.
  const auditItem = vscode.window.createStatusBarItem('copilotTracker.audit', vscode.StatusBarAlignment.Left, 51);
  auditItem.name = 'Copilot Tracker: auditoria';
  const fmtDuration = (ms: number) => {
    const m = Math.max(0, Math.floor(ms / 60_000));
    return m < 60 ? `${m} min` : `${Math.floor(m / 60)}h${String(m % 60).padStart(2, '0')}`;
  };
  const fmtClock = (ms: number) => {
    const s = Math.max(0, Math.floor(ms / 1000));
    const pad = (n: number) => String(n).padStart(2, '0');
    return `${pad(Math.floor(s / 3600))}:${pad(Math.floor(s / 60) % 60)}:${pad(s % 60)}`;
  };
  const trusted = ['copilotTracker.showLogs', 'copilotTracker.configure', 'copilotTracker.pollNow', 'copilotTracker.useSession',
    'copilotTracker.setToken', 'copilotTracker.openDashboard', 'copilotTracker.startAudit', 'copilotTracker.stopAudit', 'copilotTracker.discardAudit', 'copilotTracker.switchMode'];
  const fmtTokens = (n: number) => n >= 1000 ? `${(n / 1000).toLocaleString('pt-BR', { maximumFractionDigits: 1 })} mil` : String(n);
  // Estado lido do arquivo compartilhado; o cronômetro só redesenha a partir deste cache.
  let auditCache: Audit | undefined;
  let liveCache = 0;
  let autoCache: AuditRow[] = [];
  const renderAudit = () => {
    const a = auditCache;
    const ctx = git.current();
    const ps = poller.current;
    const auto = readConfig().mode === 'auto';
    const md = new vscode.MarkdownString('', true);
    md.isTrusted = { enabledCommands: trusted };
    md.supportThemeIcons = true;
    if (ps.kind !== 'ok') {
      md.appendMarkdown(`$(${ps.kind === 'error' ? 'warning' : 'gear'}) **${ps.kind === 'error' ? 'Erro ao ler o consumo' : 'Conexão pendente'}**\n\n`);
      md.appendText(ps.message);
      md.appendMarkdown(ps.kind === 'needs-setup'
        ? '\n\n[Usar sessão do Copilot](command:copilotTracker.useSession) · [Outras opções](command:copilotTracker.configure)'
        : '\n\n[Tentar de novo](command:copilotTracker.pollNow) · [Configurar conexão](command:copilotTracker.configure) · [Logs](command:copilotTracker.showLogs)');
      md.appendMarkdown('\n\n---\n\n');
    }

    if (!a) {
      if (ps.kind === 'needs-setup') {
        auditItem.text = '$(gear) Copilot Tracker';
        auditItem.command = 'copilotTracker.useSession';
        auditItem.backgroundColor = new vscode.ThemeColor('statusBarItem.warningBackground');
      } else if (auto) {
        const s = ctx ? openAutoSession(autoCache, ctx.repo, ctx.branch) : undefined;
        auditItem.text = `${ps.kind === 'error' ? '$(warning)' : '$(pulse)'} ${s ? `${s.credits.toFixed(1)} cr` : 'Auto'}${ctx ? ` · ${s?.label || ctx.branch}` : ''}`;
        auditItem.command = 'copilotTracker.openDashboard';
        auditItem.backgroundColor = ps.kind === 'error' ? new vscode.ThemeColor('statusBarItem.errorBackground') : undefined;
        md.appendMarkdown('**Modo automático**\n\n');
        if (!ctx) md.appendText('Abra um arquivo do projeto: os pedidos do Copilot Chat vão para a branch dele.');
        else {
          md.appendText(`Pedidos do Copilot Chat nesta janela vão para ${ctx.repo} / ${ctx.branch}.\n\n`);
          md.appendText(s
            ? `Sessão desde ${new Date(s.start).toLocaleTimeString()}: ${s.credits.toFixed(2)} créditos em ${s.reqIds.length} pedido(s), ` +
              `${fmtTokens(s.promptTokens)} → ${fmtTokens(s.outputTokens)} tokens.`
            : `Sem pedidos nesta branch nos últimos ${readConfig().autoGapMinutes} min.`);
        }
        md.appendMarkdown('\n\n[Abrir painel](command:copilotTracker.openDashboard) · [Auditoria com nome](command:copilotTracker.startAudit) · ' +
          '[Mudar para manual](command:copilotTracker.switchMode)');
        auditItem.tooltip = md;
        auditItem.show();
        return;
      } else {
        auditItem.text = ps.kind === 'error' ? '$(warning) Auditar' : '$(record) Auditar';
        auditItem.command = 'copilotTracker.startAudit';
        auditItem.backgroundColor = ps.kind === 'error' ? new vscode.ThemeColor('statusBarItem.errorBackground') : undefined;
        md.appendMarkdown(ctx
          ? `**Iniciar auditoria** em \`${ctx.repo}\` / \`${ctx.branch}\`\n\nTodo o consumo do Copilot até você finalizar vai para esta branch. Atalho: Ctrl+Alt+Shift+A.`
          : 'Abra um arquivo do projeto para iniciar uma auditoria na branch dele.');
      }
      md.appendMarkdown('\n\n[Abrir painel](command:copilotTracker.openDashboard)');
      auditItem.tooltip = md;
      auditItem.show();
      return;
    }
    const elsewhere = !!ctx && (ctx.repo !== a.r || ctx.branch !== a.b);
    const closing = !!a.end;
    const credits = a.credits + liveCache;
    auditItem.text = `${closing ? '$(sync~spin)' : '$(stop-circle)'} ${fmtClock((a.end ?? Date.now()) - a.start)} · ` +
      `${credits.toFixed(1)} cr · ${a.label || a.b}${elsewhere ? ' $(warning)' : ''}`;
    auditItem.backgroundColor = new vscode.ThemeColor(ps.kind === 'error' ? 'statusBarItem.errorBackground' : 'statusBarItem.warningBackground');
    auditItem.command = closing ? 'copilotTracker.openDashboard' : 'copilotTracker.stopAudit';
    md.appendMarkdown(`**Auditoria${a.label ? `: ${a.label}` : ''}**\n\n`);
    md.appendText(`${a.r} / ${a.b}\nDesde ${new Date(a.start).toLocaleTimeString()} · ${credits.toFixed(2)} créditos até agora`);
    if (liveCache > 0) md.appendText(` (${liveCache.toFixed(2)} de pedidos do chat ainda não lidos na fonte)`);
    md.appendText('\n\n');
    if (elsewhere) {
      md.appendText(auto
        ? `Você está em ${ctx!.repo} / ${ctx!.branch}: os pedidos daqui vão para a sessão automática desta branch, não para a auditoria.\n\n`
        : `Você está em ${ctx!.repo} / ${ctx!.branch}, mas o consumo continua indo para a auditoria.\n\n`);
    }
    md.appendMarkdown(closing
      ? 'Finalizada; fechando o total depois do atraso configurado (lagMinutes).\n\n[Abrir painel](command:copilotTracker.openDashboard)'
      : '[Finalizar](command:copilotTracker.stopAudit) · [Descartar](command:copilotTracker.discardAudit) · [Abrir painel](command:copilotTracker.openDashboard)');
    auditItem.tooltip = md;
    auditItem.show();
  };
  let wasAuditing: boolean | undefined;
  const updateAudit = () => {
    auditCache = poller.activeAudit();
    liveCache = auditCache ? poller.liveCredits(auditCache) : 0;
    try {
      autoCache = readConfig().mode === 'auto'
        ? auditRows(store, auditCache, reportOptions(localDate(new Date(Date.now() - 86_400_000)))).filter(r => r.kind === 'auto')
        : [];
    } catch (err) {
      log.error(`Falha ao montar as sessões automáticas: ${err instanceof Error ? err.message : err}`);
    }
    const auditing = !!auditCache;
    if (auditing !== wasAuditing) {
      wasAuditing = auditing;
      void vscode.commands.executeCommand('setContext', 'copilotTracker.auditing', auditing);
      // Durante a auditoria, consultas mais frequentes (outra janela pode ter iniciado).
      poller.reschedule();
    }
    renderAudit();
  };

  /** Resumo de uma auditoria encerrada, com atalho para o painel. */
  const announce = async (a: Audit, prefix: string, warn = false) => {
    const show = warn ? vscode.window.showWarningMessage : vscode.window.showInformationMessage;
    const pick = await show(`Copilot Tracker: ${prefix} "${auditName(a)}": ${a.credits.toFixed(2)} créditos em ${fmtDuration((a.end ?? Date.now()) - a.start)}.`, 'Abrir painel');
    if (pick === 'Abrir painel') void vscode.commands.executeCommand('copilotTracker.openDashboard');
  };

  context.subscriptions.push(
    git, tracker, poller, auditItem,
    poller.onStatus(() => { updateAudit(); Dashboard.refresh(); }),
    poller.onAudit(({ ended }) => {
      updateAudit();
      Dashboard.refresh();
      if (ended?.reason === 'inatividade') {
        void announce(ended, `sem uso desde ${new Date(ended.end!).toLocaleTimeString()}, auditoria encerrada`, true);
      }
    }),
    git.onDidChange(renderAudit),

    vscode.commands.registerCommand('copilotTracker.startAudit', async () => {
      if (poller.current.kind === 'needs-setup') {
        const pick = await vscode.window.showWarningMessage(
          'Copilot Tracker: para medir o consumo, conecte uma conta primeiro.', 'Usar sessão do Copilot', 'Outras opções');
        if (pick === 'Usar sessão do Copilot') await vscode.commands.executeCommand('copilotTracker.useSession');
        else if (pick === 'Outras opções') await vscode.commands.executeCommand('copilotTracker.configure');
        if (poller.current.kind === 'needs-setup') return;
      }
      const ctx = git.current();
      if (!ctx) {
        void vscode.window.showWarningMessage('Copilot Tracker: abra um arquivo do projeto para iniciar a auditoria na branch dele.');
        return;
      }
      const open = poller.activeAudit();
      if (open) {
        const pick = await vscode.window.showWarningMessage(
          `Já existe uma auditoria em andamento: "${auditName(open)}".`, 'Finalizar e iniciar nova');
        if (pick !== 'Finalizar e iniciar nova') return;
        await vscode.commands.executeCommand('copilotTracker.stopAudit');
        if (poller.activeAudit()) return;
      }
      const label = await vscode.window.showInputBox({
        title: `Auditoria em ${ctx.repo} / ${ctx.branch}`,
        prompt: readConfig().mode === 'auto'
          ? 'Nome da tarefa (opcional). Enter para iniciar; os pedidos desta branch até finalizar entram na auditoria.'
          : 'Nome da tarefa (opcional). Enter para iniciar; todo o consumo até finalizar vai para esta branch.',
        placeHolder: 'ex.: PROJ-123 ajuste no login',
        ignoreFocusOut: true,
      });
      if (label === undefined) return;
      try {
        const a = await vscode.window.withProgress(
          { location: vscode.ProgressLocation.Notification, title: 'Copilot Tracker: lendo o consumo atual...' },
          () => poller.startAudit(ctx.repo, ctx.branch, label.trim()),
        );
        updateAudit();
        Dashboard.refresh();
        log.info(`Auditoria iniciada: ${auditName(a)}`);
        void vscode.window.setStatusBarMessage(`$(record) Auditoria "${auditName(a)}" iniciada. Clique no cronômetro para finalizar.`, 5_000);
      } catch (err) {
        void vscode.window.showWarningMessage(`Copilot Tracker: ${err instanceof Error ? err.message : err}`);
      }
    }),

    // Um atalho só: inicia se não há auditoria, finaliza se há.
    vscode.commands.registerCommand('copilotTracker.toggleAudit', () =>
      vscode.commands.executeCommand(poller.activeAudit() ? 'copilotTracker.stopAudit' : 'copilotTracker.startAudit')),

    vscode.commands.registerCommand('copilotTracker.stopAudit', async () => {
      if (!poller.activeAudit()) {
        void vscode.window.showInformationMessage('Copilot Tracker: nenhuma auditoria em andamento.');
        return;
      }
      const r = await vscode.window.withProgress(
        { location: vscode.ProgressLocation.Notification, title: 'Copilot Tracker: lendo o consumo final...' },
        () => poller.stopAudit(),
      );
      updateAudit();
      Dashboard.refresh();
      if (!r) return;
      const a = r.audit;
      if (r.closed) await announce(a, 'auditoria finalizada');
      else if (poller.current.kind !== 'ok') {
        await announce(a, 'auditoria finalizada sem a leitura final (fecha na próxima leitura bem-sucedida)', true);
      } else await announce(a, 'auditoria finalizada; o total fecha após o atraso configurado (lagMinutes)');
    }),

    vscode.commands.registerCommand('copilotTracker.discardAudit', async () => {
      const open = poller.activeAudit();
      if (!open) {
        void vscode.window.showInformationMessage('Copilot Tracker: nenhuma auditoria em andamento.');
        return;
      }
      const pick = await vscode.window.showWarningMessage(
        `Descartar a auditoria "${auditName(open)}"?`,
        { modal: true, detail: `Os ${(open.credits + poller.liveCredits(open)).toFixed(2)} créditos dela passam para ` +
          (readConfig().mode === 'auto' ? 'a sessão automática da branch.' : `"${OUTSIDE_AUDIT_REPO}".`) },
        'Descartar');
      if (pick !== 'Descartar') return;
      poller.discardAudit();
      updateAudit();
      Dashboard.refresh();
      void vscode.window.setStatusBarMessage('$(trash) Auditoria descartada.', 4_000);
    }),

    vscode.commands.registerCommand('copilotTracker.setToken', async () => {
      const token = await vscode.window.showInputBox({
        title: 'Token do GitHub com leitura de billing',
        prompt: 'Fica guardado no cofre de segredos do VS Code, não nas configurações.',
        password: true,
        ignoreFocusOut: true,
      });
      if (!token) return;
      await context.secrets.store(TOKEN_KEY, token.trim());
      log.info('Token atualizado.');
      poller.resetUser();
      // Na sessão do Copilot o token não é usado: pede para escolher onde ele vale.
      if (!readConfig().account || readConfig().scope === 'session') return configure();
      await applyAndCheck();
    }),

    vscode.commands.registerCommand('copilotTracker.clearToken', async () => {
      await context.secrets.delete(TOKEN_KEY);
      log.info('Token removido.');
      void vscode.window.showInformationMessage('Copilot Tracker: token removido.');
      await poller.poll(true);
    }),

    vscode.commands.registerCommand('copilotTracker.useSession', async () => {
      let session: vscode.AuthenticationSession;
      try {
        ({ session } = await pickSession(false));
      } catch (err) {
        log.error(`Sem sessão GitHub: ${err instanceof Error ? err.message : err}`);
        void vscode.window.showWarningMessage(`Copilot Tracker: não foi possível obter a sessão GitHub do VS Code. ${err instanceof Error ? err.message : ''}`);
        return;
      }
      await saveSessionConfig(session.account.label);
      log.info(`Conexão alterada para ${describeSource()}`);
      await applyAndCheck();
    }),

    vscode.commands.registerCommand('copilotTracker.switchMode', async () => {
      const mode = readConfig().mode;
      type Pick = vscode.QuickPickItem & { value: 'auto' | 'manual' };
      const picked = await vscode.window.showQuickPick<Pick>([
        { value: 'auto', label: 'Automático', description: mode === 'auto' ? '$(check) atual' : '',
          detail: 'Cada pedido do Copilot Chat vai para o projeto/branch da janela onde foi feito. Sem clique; tarefas em janelas diferentes não se misturam.' },
        { value: 'manual', label: 'Manual', description: mode === 'manual' ? '$(check) atual' : '',
          detail: 'Só conta o que estiver dentro de uma auditoria iniciada por você; todo o consumo do período vai para ela.' },
      ], { title: 'Copilot Tracker: modo de medição', ignoreFocusOut: true });
      if (!picked || picked.value === mode) return;
      const c = vscode.workspace.getConfiguration('copilotTracker');
      await c.update('mode', picked.value, c.inspect('mode')?.workspaceValue !== undefined
        ? vscode.ConfigurationTarget.Workspace : vscode.ConfigurationTarget.Global);
      log.info(`Modo alterado para ${picked.value === 'auto' ? 'automático' : 'manual'}.`);
    }),

    vscode.commands.registerCommand('copilotTracker.configure', configure),
    vscode.commands.registerCommand('copilotTracker.testConnection', testConnection),
    vscode.commands.registerCommand('copilotTracker.verifyChat', verifyChat),
    vscode.commands.registerCommand('copilotTracker.showLogs', () => log.show()),
    vscode.commands.registerCommand('copilotTracker.diagnoseSession', diagnoseSession),
    vscode.commands.registerCommand('copilotTracker.openDashboard', () =>
      Dashboard.show({
        store, git, status: () => poller.current, source: describeSource, requests: readRequests,
        live: a => poller.liveCredits(a), report: () => reportOptions(),
      })),
    vscode.commands.registerCommand('copilotTracker.pollNow', async () => {
      await pollNow();
      updateAudit();
      Dashboard.refresh();
    }),
    vscode.commands.registerCommand('copilotTracker.exportCsv', exportCsv),
    vscode.commands.registerCommand('copilotTracker.openDataFolder', () => {
      fs.mkdirSync(store.dir, { recursive: true });
      void vscode.env.openExternal(vscode.Uri.file(store.dir));
    }),

    vscode.workspace.onDidChangeConfiguration(e => {
      if (!e.affectsConfiguration('copilotTracker')) return;
      if (['mode', 'autoGapMinutes', 'autoLabelPattern'].some(k => e.affectsConfiguration(`copilotTracker.${k}`))) {
        updateAudit();
        Dashboard.refresh();
        // Só o modo e as sessões mudaram: não precisa consultar a fonte.
        if (!['scope', 'account', 'githubUser', 'apiUrl', 'pollMinutes'].some(k => e.affectsConfiguration(`copilotTracker.${k}`))) return;
      }
      if (e.affectsConfiguration('copilotTracker.pollMinutes')) poller.reschedule();
      if (e.affectsConfiguration('copilotTracker.githubUser')) poller.resetUser();
      // Várias chaves mudam em sequência (ex.: escopo + conta): espera assentar
      // para não consultar com metade da configuração nova.
      if (configTimer) clearTimeout(configTimer);
      configTimer = setTimeout(() => void poller.poll(), 1_500);
    }),
    { dispose: () => configTimer && clearTimeout(configTimer) },
  );

  tracker.start();
  watcher.start();
  poller.start();
  // Outras janelas podem iniciar ou finalizar a auditoria, e pedidos do chat chegam
  // a qualquer momento: relê o estado compartilhado.
  const auditTimer = setInterval(updateAudit, 10_000);
  // Cronômetro: redesenha a cada segundo só com a auditoria em andamento, sem ler arquivo.
  const clockTimer = setInterval(() => { if (auditCache && !auditCache.end) renderAudit(); }, 1_000);
  context.subscriptions.push({ dispose: () => { clearInterval(auditTimer); clearInterval(clockTimer); } });
  updateAudit();

  // Primeira execução (ou primeira com o modo automático): explica como funciona.
  if (!context.globalState.get<boolean>('welcomedAuto')) {
    void context.globalState.update('welcomedAuto', true);
    void context.globalState.update('welcomed', true);
    const auto = readConfig().mode === 'auto';
    void vscode.window.showInformationMessage(auto
      ? 'Copilot Tracker: modo automático. Cada pedido do Copilot Chat vai para o projeto/branch da janela onde foi feito, ' +
        'sem precisar clicar em "Auditar". Tarefas em paralelo: uma janela por projeto ou branch.'
      : 'Copilot Tracker: para medir quanto o Copilot gasta numa tarefa, clique em "● Auditar" na barra de status, ' +
        'trabalhe normalmente e clique no cronômetro para finalizar.',
    'Abrir painel', ...(auto ? ['Usar modo manual'] : []),
    ).then(pick => {
      if (pick === 'Abrir painel') void vscode.commands.executeCommand('copilotTracker.openDashboard');
      else if (pick === 'Usar modo manual') void vscode.commands.executeCommand('copilotTracker.switchMode');
    });
  }
}

export function deactivate(): void {
  // Os disposables registrados em context.subscriptions gravam o tempo pendente.
}
