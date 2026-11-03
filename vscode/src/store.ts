import * as fs from 'fs';
import * as path from 'path';

/** Data local (fuso do usuário), usada nos relatórios. */
export function localDate(d = new Date()): string {
  const z = new Date(d.getTime() - d.getTimezoneOffset() * 60_000);
  return z.toISOString().slice(0, 10);
}

/** Data UTC, usada nas consultas de billing do GitHub. */
export function utcDate(d = new Date()): string {
  return d.toISOString().slice(0, 10);
}

/** Tempo ativo numa branch: t = momento do registro, s = segundos ativos. */
export interface ActivityLine { t: number; d: string; r: string; b: string; s: number; }

/**
 * pedido = créditos de um pedido do Copilot Chat, na branch ativa quando ele foi feito (modo automático).
 * externo = o que a fonte registrou além dos pedidos do chat (CLI, github.com, outra IDE).
 * manual = dentro de uma auditoria iniciada pelo usuário.
 * proporcional / ultima-branch = rateio por tempo, usado só quando a leitura das conversas falha.
 * ajuste = correção negativa porque a fonte reprocessou e o total diminuiu.
 */
export type Confidence = 'pedido' | 'externo' | 'manual' | 'proporcional' | 'ultima-branch' | 'nao-rastreado' | 'ajuste';

/** Modelo das linhas gravadas antes do detalhamento por modelo. */
export const UNKNOWN_MODEL = '(sem detalhe)';

/**
 * Créditos atribuídos a uma branch: c = créditos, a = valor em US$,
 * m = modelo (ausente em linhas antigas), s = id da auditoria manual, se houver.
 */
export interface CreditLine { t: number; d: string; r: string; b: string; c: number; a: number; k: Confidence; m?: string; s?: string; q?: string; }

/**
 * Pedido do Copilot Chat, gravado pela janela onde ele foi feito.
 * t = início, at = quando os créditos apareceram, r/b = branch ativa no início,
 * c = copilotCredits, s = id da conversa, w = pasta de workspaceStorage ('' = janela sem pasta).
 */
export interface RequestLine {
  id: string; t: number; at: number; d: string; r: string; b: string;
  m: string; chosen?: string; mode: string; c: number; pt?: number; ot?: number; ms?: number;
  s: string; w: string;
}

/** Auditoria manual em andamento. Vale para todas as janelas; só uma por vez. */
export interface Audit {
  id: string;
  r: string;
  b: string;
  label?: string;
  start: number;
  /** Preenchido ao finalizar; com atraso da API, o consumo ainda entra até end + lag. */
  end?: number;
  reason?: AuditEndReason;
  credits: number;
  amount: number;
}
export type AuditEndReason = 'manual' | 'inatividade';

/** Resumo de uma auditoria encerrada, gravado em sessions-AAAA-MM.jsonl. */
export interface SessionLine {
  id: string; d: string; r: string; b: string; label?: string;
  start: number; end: number; reason: AuditEndReason; c: number; a: number;
}

export interface Totals { credits: number; amount: number; }
export type ModelTotals = Record<string, Totals>;

/**
 * date = período da leitura: dia UTC (API de billing) ou data de reset do ciclo (sessão do Copilot).
 * source = endpoint + usuário que gerou a leitura; trocar a fonte invalida o delta.
 * models = total do dia por modelo (ausente em leituras antigas).
 */
export interface Snapshot { date: string; credits: number; amount: number; t: number; source?: string; models?: ModelTotals; }
export interface Lease { owner: string; until: number; }
export interface State {
  snapshot?: Snapshot;
  lastPoll?: number;
  lease?: Lease;
  lastKey?: { r: string; b: string };
  /** Último erro da consulta, para as janelas que não seguram o lease também o exibirem. */
  lastError?: { message: string; at: number };
  audit?: Audit;
  /** Créditos de pedidos do chat já atribuídos que a fonte ainda não mostrou (atraso da API). */
  chatPending?: number;
}

type Kind = 'activity' | 'credits' | 'sessions' | 'requests';

/**
 * Armazena tudo em arquivos append-only por mês, numa pasta compartilhada por
 * todas as janelas do VS Code. Linhas pequenas com appendFileSync evitam que
 * janelas diferentes sobrescrevam dados umas das outras.
 */
export class Store {
  constructor(readonly dir: string) {
    fs.mkdirSync(dir, { recursive: true });
  }

  /**
   * Copia o histórico de uma pasta anterior (ex.: extensão com outro publisher)
   * se esta ainda não tem dados. Copia em vez de mover para não perder nada.
   * Retorna quantos arquivos foram copiados.
   */
  importFrom(oldDir: string): number {
    if (path.resolve(oldDir) === path.resolve(this.dir) || !fs.existsSync(oldDir)) return 0;
    const isData = (f: string) => /^(activity|credits)-\d{4}-\d{2}\.jsonl$/.test(f);
    if (fs.readdirSync(this.dir).some(isData)) return 0;
    const files = fs.readdirSync(oldDir).filter(isData);
    for (const f of files) fs.copyFileSync(path.join(oldDir, f), path.join(this.dir, f));
    const oldState = path.join(oldDir, 'state.json');
    if (fs.existsSync(oldState)) {
      try {
        // O lease pertence a uma janela da extensão antiga; não deve bloquear esta.
        const { lease: _, ...rest } = JSON.parse(fs.readFileSync(oldState, 'utf8')) as State;
        this.writeState(rest);
      } catch { /* estado ilegível: começa do zero */ }
    }
    return files.length;
  }

  private file(kind: Kind, month: string): string {
    return path.join(this.dir, `${kind}-${month}.jsonl`);
  }

  appendActivity(l: ActivityLine): void {
    fs.appendFileSync(this.file('activity', l.d.slice(0, 7)), JSON.stringify(l) + '\n');
  }

  appendSession(l: SessionLine): void {
    fs.appendFileSync(this.file('sessions', l.d.slice(0, 7)), JSON.stringify(l) + '\n');
  }

  appendRequest(l: RequestLine): void {
    fs.appendFileSync(this.file('requests', l.d.slice(0, 7)), JSON.stringify(l) + '\n');
  }

  /** Último erro do leitor de conversas, de qualquer janela. Enquanto recente, a rodada fica sem detalhe por pedido. */
  writeChatError(message: string): void {
    fs.writeFileSync(path.join(this.dir, 'chat-error.json'), JSON.stringify({ at: Date.now(), message }));
  }

  readChatError(): { at: number; message: string } | undefined {
    try {
      return JSON.parse(fs.readFileSync(path.join(this.dir, 'chat-error.json'), 'utf8')) as { at: number; message: string };
    } catch {
      return undefined;
    }
  }

  appendCredit(l: CreditLine): void {
    fs.appendFileSync(this.file('credits', l.d.slice(0, 7)), JSON.stringify(l) + '\n');
  }

  /** Pedidos do chat gravados (por qualquer janela) em (fromT, toT], sem repetir os já contados. */
  newRequests(fromT: number, toT: number): RequestLine[] {
    const since = fromT ? localDate(new Date(fromT - 2 * 86_400_000)) : undefined;
    const seen = new Set<string>();
    const out: RequestLine[] = [];
    for (const q of this.readAll<RequestLine>('requests', since).sort((a, b) => a.at - b.at)) {
      if (q.at > toT || seen.has(q.id)) continue;
      seen.add(q.id);
      if (q.at > fromT) out.push(q);
    }
    return out;
  }

  /** Atividade registrada no intervalo (fromT, toT]. */
  readActivity(fromT: number, toT: number): ActivityLine[] {
    const months = new Set([localDate(new Date(fromT)).slice(0, 7), localDate(new Date(toT)).slice(0, 7)]);
    const out: ActivityLine[] = [];
    for (const m of months) {
      for (const l of this.readFile<ActivityLine>(this.file('activity', m))) {
        if (l.t > fromT && l.t <= toT) out.push(l);
      }
    }
    return out;
  }

  /**
   * Última branch com tempo ativo em qualquer janela, até o momento `toT`.
   * Procura no mês de `toT` e, se vazio, no anterior.
   */
  latestActivity(toT: number): { r: string; b: string; t: number } | undefined {
    const d = new Date(toT);
    const months = [localDate(d).slice(0, 7), localDate(new Date(d.getFullYear(), d.getMonth() - 1, 15)).slice(0, 7)];
    for (const m of months) {
      let best: ActivityLine | undefined;
      for (const l of this.readFile<ActivityLine>(this.file('activity', m))) {
        if (l.t <= toT && (!best || l.t >= best.t)) best = l;
      }
      if (best) return { r: best.r, b: best.b, t: best.t };
    }
    return undefined;
  }

  /** Lê todos os meses de um tipo, opcionalmente só a partir de uma data local. */
  readAll<T extends { d: string }>(kind: Kind, fromDate?: string): T[] {
    const prefix = `${kind}-`;
    const fromMonth = fromDate?.slice(0, 7);
    const out: T[] = [];
    for (const f of fs.readdirSync(this.dir)) {
      if (!f.startsWith(prefix) || !f.endsWith('.jsonl')) continue;
      const month = f.slice(prefix.length, prefix.length + 7);
      if (fromMonth && month < fromMonth) continue;
      for (const l of this.readFile<T>(path.join(this.dir, f))) {
        if (!fromDate || l.d >= fromDate) out.push(l);
      }
    }
    return out;
  }

  private readFile<T>(file: string): T[] {
    if (!fs.existsSync(file)) return [];
    const out: T[] = [];
    for (const line of fs.readFileSync(file, 'utf8').split('\n')) {
      if (!line.trim()) continue;
      try { out.push(JSON.parse(line) as T); } catch { /* linha corrompida: ignora */ }
    }
    return out;
  }

  readState(): State {
    try {
      return JSON.parse(fs.readFileSync(path.join(this.dir, 'state.json'), 'utf8')) as State;
    } catch {
      return {};
    }
  }

  writeState(s: State): void {
    const target = path.join(this.dir, 'state.json');
    const tmp = `${target}.${process.pid}.tmp`;
    fs.writeFileSync(tmp, JSON.stringify(s, null, 2));
    fs.renameSync(tmp, target);
  }
}
