import * as path from 'path';
import * as vscode from 'vscode';

// Subconjunto da API pública da extensão vscode.git que usamos.
interface Remote { name: string; fetchUrl?: string; pushUrl?: string; }
interface Head { name?: string; commit?: string; }
interface RepoState { HEAD: Head | undefined; remotes: Remote[]; onDidChange: vscode.Event<void>; }
interface Repository { rootUri: vscode.Uri; state: RepoState; }
interface GitAPI {
  repositories: Repository[];
  onDidOpenRepository: vscode.Event<Repository>;
}

export interface BranchContext { repo: string; branch: string; }

/** Branch usada para pastas do workspace que não são repositório Git. */
export const NO_GIT_BRANCH = '(sem git)';

export class GitInfo implements vscode.Disposable {
  private api?: GitAPI;
  /** Último contexto com arquivo aberto: um repositório ou uma pasta sem Git. */
  private last?: Repository | vscode.WorkspaceFolder;
  private disposables: vscode.Disposable[] = [];
  private readonly changed = new vscode.EventEmitter<void>();
  /** Disparado quando a branch ou o repositório ativo mudam. */
  readonly onDidChange = this.changed.event;

  async init(): Promise<void> {
    this.disposables.push(
      vscode.window.onDidChangeActiveTextEditor(() => this.changed.fire()),
      vscode.workspace.onDidChangeWorkspaceFolders(() => this.changed.fire()),
    );
    const ext = vscode.extensions.getExtension<{ getAPI(v: 1): GitAPI }>('vscode.git');
    if (!ext) return;
    const exports = ext.isActive ? ext.exports : await ext.activate();
    this.api = exports.getAPI(1);
    const watch = (r: Repository) => this.disposables.push(r.state.onDidChange(() => this.changed.fire()));
    this.api.repositories.forEach(watch);
    this.disposables.push(this.api.onDidOpenRepository(r => { watch(r); this.changed.fire(); }));
  }

  /**
   * Projeto e branch da janela, pelo arquivo aberto: o repositório Git que o
   * contém ou, fora de Git, a pasta do workspace com a branch "(sem git)". Sem
   * arquivo aberto (ex.: só chat ou terminal), mantém o último contexto.
   */
  current(): BranchContext | undefined {
    const repos = this.api?.repositories ?? [];
    const file = vscode.window.activeTextEditor?.document.uri;
    if (file?.scheme === 'file') {
      const repo = repos
        .filter(r => isInside(file.fsPath, r.rootUri.fsPath))
        .sort((a, b) => b.rootUri.fsPath.length - a.rootUri.fsPath.length)[0];
      const found = repo ?? vscode.workspace.getWorkspaceFolder(file);
      if (found) this.last = found;
    }
    const folders = vscode.workspace.workspaceFolders ?? [];
    const lastValid = this.last && (isRepo(this.last) ? repos.includes(this.last) : folders.includes(this.last));
    const ctx = lastValid ? this.last : repos[0] ?? folders[0];
    if (!ctx) return undefined;
    return isRepo(ctx) ? repoContext(ctx) : { repo: ctx.name, branch: NO_GIT_BRANCH };
  }

  dispose(): void {
    this.disposables.forEach(d => d.dispose());
    this.changed.dispose();
  }
}

function isRepo(x: Repository | vscode.WorkspaceFolder): x is Repository {
  return 'rootUri' in x;
}

function repoContext(repo: Repository): BranchContext {
  const head = repo.state.HEAD;
  const branch = head?.name ?? (head?.commit ? `detached@${head.commit.slice(0, 7)}` : '(sem branch)');
  return { repo: repoName(repo), branch };
}

function isInside(file: string, root: string): boolean {
  const rel = path.relative(root, file);
  return !!rel && !rel.startsWith('..') && !path.isAbsolute(rel);
}

/** "org/repo" a partir do remote origin; senão, o nome da pasta. */
function repoName(repo: Repository): string {
  const remote = repo.state.remotes.find(r => r.name === 'origin') ?? repo.state.remotes[0];
  const url = remote?.fetchUrl ?? remote?.pushUrl;
  const m = url?.match(/[:/]([^/:]+\/[^/]+?)(?:\.git)?\/?$/);
  return m ? m[1] : path.basename(repo.rootUri.fsPath);
}
