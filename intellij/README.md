# Branch Tracker for GitHub Copilot (JetBrains)

Plugin para IDEs JetBrains (IntelliJ IDEA, PyCharm, WebStorm e outras, 2024.3 ou mais nova) que mede quantos créditos do GitHub Copilot cada projeto/branch consome. Tem as mesmas funções da [extensão do VS Code](../vscode/README.md): modo automático (padrão), modo manual com auditorias, painel e CSV.

> Plugin independente, **não oficial**. Não é afiliado, patrocinado nem endossado pela GitHub, pela Microsoft ou pela JetBrains. Os valores são estimativas e não substituem a fatura oficial.

## Diferença em relação ao VS Code

Depende da versão do plugin GitHub Copilot:

| Copilot para JetBrains | Créditos por turno | Tokens e modelo que respondeu |
|---|---|---|
| **1.20 ou mais novo, modo Agent** | **Exatos**, gravados pelo Copilot. Enquanto o projeto está aberto, aparecem estimados; viram exatos quando o projeto fecha | Sim |
| Versões anteriores, ou modo Ask/Chat | **Estimados**: o crescimento da fonte entre duas leituras é dividido entre os turnos do intervalo | Não |

O Copilot 1.20 trava o banco de conversas do projeto enquanto ele está aberto, até para leitura. Por isso o valor ao vivo é uma estimativa, trocada pelo valor exato quando o projeto (ou a IDE) fecha.

O modo manual funciona igual ao do VS Code: todo o crescimento entre o início e o fim vai para a auditoria.

## Como usar

### Modo automático (padrão)

1. Abra o projeto na branch em que vai trabalhar e use o Copilot Chat normalmente.
2. A barra de status mostra os créditos da sessão atual da branch: `◉ 3,2 cr · PROJ-123`. Clique para abrir o painel.

Turnos seguidos na mesma branch formam uma **sessão**. Uma pausa maior que 30 min (configurável) começa outra. O nome da tarefa sai do nome da branch: `feature/PROJ-123-login` vira `PROJ-123`.

**Tarefas em paralelo:** abra cada tarefa como um projeto, ou use um `git worktree` por branch. O Copilot grava o nome do projeto em cada conversa, e o plugin usa a branch atual desse projeto. Turnos simultâneos dividem o crescimento da fonte (veja acima).

Para dar um nome à tarefa, use **Tools › Copilot Tracker › Iniciar auditoria na branch atual** ou `Ctrl+Alt+Shift+A`. No modo automático, a auditoria recebe **só os turnos da branch dela**.

### Modo manual

Rode **Tools › Copilot Tracker › Mudar modo** ou ajuste em **Settings › Tools › Copilot Branch Tracker**.

1. Abra o projeto na branch em que vai trabalhar.
2. Clique em **● Auditar** na barra de status (ou `Ctrl+Alt+Shift+A`; no Mac, `Cmd+Alt+Shift+A`) e dê um nome à tarefa, se quiser.
3. Trabalhe normalmente. A barra de status vira um cronômetro com os créditos até agora: `■ 00:42:13 · 12,3 cr · PROJ-123`.
4. Clique no cronômetro para finalizar.

Se iniciou por engano, use **Descartar auditoria em andamento**. No manual, o consumo volta para "fora de auditoria". No automático, os turnos voltam para a sessão automática da branch.

Na primeira leitura, o plugin oferece usar o login do GitHub Copilot da IDE. Clique em **Usar sessão do Copilot** e confirme (veja [Conexão](#conexão)).

## O painel

Fica na tool window **Copilot Tracker**, embaixo. Abre também por **Tools › Copilot Tracker › Abrir painel** ou pelo clique na barra de status. É o mesmo painel do VS Code, com as cores do tema da IDE:

- **Cartão do topo:** no automático, a sessão da branch atual. Com auditoria em andamento, o cronômetro e os botões para finalizar ou descartar.
- **Totais do período:** hoje, 7 dias, 30 dias ou tudo.
- **Tarefas:** uma linha por sessão automática (`auto`) ou auditoria. Clique para ver os créditos por modelo e os turnos do chat: horário, conversa, modelo escolhido, modo e créditos.
- **Por projeto / branch**, **Modo** e **Exportar CSV** (mesmas colunas do VS Code; tokens ficam 0).

O painel usa o navegador embutido da IDE (JCEF). Sem ele, use **Exportar CSV**.

## Como funciona

| Fonte | O que informa | De onde vem |
|---|---|---|
| Conversas do agente (Copilot 1.20+) | Cada turno: créditos, tokens, modelo que respondeu, horário | Banco Nitrite que o Copilot grava por projeto |
| Conversas do chat (versões anteriores) | Cada turno: horário, conversa, projeto e modelo escolhido | Banco Xodus que o Copilot grava por IDE |
| API do GitHub | Total de créditos da conta | `copilot_internal/user` (sessão) ou API de billing (token) |

### Fluxo (modo automático, Copilot 1.20+)

```text
 ┌──────────────────────────────────────────┐
 │ 1. Você envia um pedido no modo Agent    │
 └────────────────────┬─────────────────────┘
                      ▼
 ┌──────────────────────────────────────────┐
 │ 2. O Copilot grava no banco do projeto   │
 │    <github-copilot>/<ide>/               │
 │    chat-agent-sessions/<pasta>/          │
 │    copilot-agent-sessions-nitrite.db     │
 │    (travado enquanto o projeto está      │
 │    aberto)                               │
 └────────────────────┬─────────────────────┘
                      ▼  verificação a cada 5 s
 ┌──────────────────────────────────────────┐
 │ 3. Arquivo mudou: o plugin grava um      │
 │    turno provisório na branch atual do   │
 │    projeto dono da pasta                 │
 └────────────────────┬─────────────────────┘
                      ▼  90 s depois (e a cada 10 min)
 ┌──────────────────────────────────────────┐
 │ 4. Lê o total da conta na API e divide o ├──► Barra de status e painel
 │    crescimento entre os turnos (estimado)│    mostram na hora
 └────────────────────┬─────────────────────┘
                      ▼  quando o projeto fecha
 ┌──────────────────────────────────────────┐
 │ 5. O banco libera: o plugin lê os turnos │
 │    exatos (créditos, tokens, modelo) e   │
 │    troca as estimativas por eles         │
 └──────────────────────────────────────────┘
```

Nas versões anteriores do Copilot, o passo 2 grava no banco Xodus (`chat-sessions/<id>/*.xd`), que dá para ler com o projeto aberto. O passo 3 grava o turno, o 4 divide o crescimento e não há passo 5.

### 1. Bancos de conversas do Copilot

| Sistema | `<github-copilot>` |
|---|---|
| Windows | `%LOCALAPPDATA%\github-copilot` |
| macOS e Linux | `~/.config/github-copilot` (ou `$XDG_CONFIG_HOME/github-copilot`) |

`<ide>` é o código do produto em minúsculas: `iu` (IntelliJ IDEA Ultimate), `ic` (Community), `py` (PyCharm), `ws` (WebStorm) e outros.

**Copilot 1.20+ (modo Agent):** `chat-agent-sessions/<pasta>/copilot-agent-sessions-nitrite.db`, um banco Nitrite (H2 MVStore) por projeto. A `<pasta>` de cada projeto está no `.idea/workspace.xml` dele, no componente `CopilotPersistence`. Cada sessão (`NtAgentSession`) tem o campo `turnCreditsJson` com, por turno:

| Campo | O que é |
|---|---|
| `details.turnId` | id do turno |
| `creditsUsed` | créditos cobrados |
| `details.modelTotals[]` | `inputTokens`, `cachedTokens` e `outputTokens` por modelo |
| `lastActualModel` | modelo que respondeu (o escolhido fica em `modelName`, ex.: `ensemble` no modo automático) |
| `details.completedAt` / `details.elapsedMs` | fim e duração |

Para ler esse banco, o plugin usa as bibliotecas do próprio plugin Copilot (dependência opcional), na mesma versão com que ele grava.

**Versões anteriores:** `chat-sessions`, `chat-agent-sessions` e `chat-edit-sessions/<id>/*.xd`, banco Xodus por IDE, com o `projectName` em cada conversa. O plugin copia os `.xd` para `cache/`, lê a cópia e a apaga.

### 2. Como o plugin percebe um turno

1. A cada **5 s**, o plugin procura bancos alterados (data e tamanho).
2. **Banco do agente travado e alterado** = projeto em uso. O plugin grava um **turno provisório** na branch atual do projeto dono da pasta, um a cada rajada de alterações (uma pausa de 60 s separa os turnos). A pasta de um projeto novo, ainda não gravada no `workspace.xml`, vai para o projeto em foco.
3. **Banco do agente legível** (projeto fechado) = o plugin lê os turnos exatos e concilia (veja abaixo).
4. **Banco Xodus:** cada `XdTurn` novo é um turno, no projeto com o `projectName` da conversa.
5. Os turnos ficam em `requests-AAAA-MM.jsonl`, sem créditos, e o plugin agenda uma leitura da fonte para 90 s depois.

Ao abrir a IDE, bancos sem alteração há mais de 15 min são histórico. Turnos exatos de antes da primeira conciliação também.

### 3. Total na API do GitHub

- **Quando:** 90 s depois de turnos novos, a cada `pollMinutes` (padrão 10), a cada 2 min com auditoria aberta e na hora ao iniciar ou finalizar uma.
- **Sessão (padrão):** `GET https://api.github.com/copilot_internal/user`, com o login do plugin Copilot. Usado = franquia − restante + excedente.
- **Token:** `GET https://api.github.com/{users|organizations|enterprises}/{conta}/settings/billing/ai_credit/usage?year&month&day[&user]`.
- As chamadas usam o proxy configurado na IDE.

### 4. Para onde vão os créditos

**Modo automático, ao vivo (estimado)**

- O crescimento da fonte desde a leitura anterior é dividido igualmente entre os turnos (e provisórios) gravados nesse intervalo, cada um na branch dele.
- Se a fonte cresceu sem turno novo, os créditos vão para os turnos dos 10 min antes da leitura anterior: a cobrança de uma resposta longa pode aparecer só depois.
- Sem nenhum turno, o crescimento vai para "(fora do IntelliJ)", sem branch: Copilot CLI, github.com ou outra IDE.

**Modo automático, conciliação (exato, Copilot 1.20+)**

Quando o banco do agente de um projeto libera:

- Cada provisório ganha uma linha que anula o valor estimado.
- Cada turno exato entra com os créditos do Copilot, na branch do provisório mais próximo no tempo (ou na última branch vista na pasta) e na mesma auditoria com nome, se houver. Os tokens e o modelo que respondeu aparecem no painel.
- A diferença entre o exato e o estimado sai de "(fora do IntelliJ)" ou entra nele. Assim a soma de todas as linhas continua igual ao total da fonte.

**Nos dois modos:** iguais ao VS Code. A primeira leitura só marca o ponto de partida. A auditoria esquecida é encerrada depois de `auditIdleMinutes`. Vale o atraso da fonte (`lagMinutes`). Só uma IDE JetBrains lê a fonte por vez. No modo manual não há conciliação: a auditoria já recebe todo o crescimento.

## Conexão

### Sessão do Copilot (sem token, padrão)

O plugin Copilot guarda o login em `<github-copilot>/apps.json`. Com sua confirmação (**Usar sessão do Copilot**), o plugin usa esse login só para ler a cota em `copilot_internal/user`. O token não é copiado nem gravado.

- O consumo é franquia − restante + excedente, comparado entre leituras. Na virada do ciclo mensal o contador recomeça do zero.
- Se o login do Copilot mudar para outra conta, o plugin avisa em vez de medir a conta errada.
- O endpoint é interno e não documentado. Contas com cota ilimitada não têm contador.

### Token (API de billing)

Rode **Configurar conexão**, escolha conta pessoal, organização, enterprise ou URL personalizada, e informe o token. As permissões são as mesmas do VS Code: **Plan: read** (pessoal), **Administration: read** (org) ou owner/billing manager (enterprise). O token fica no cofre de senhas da IDE (Password Safe).

## Onde fica o histórico

Na pasta `copilot-branch-tracker` dentro da pasta de configuração da JetBrains. Abre pelo comando **Abrir pasta de dados**. A pasta é compartilhada por todas as IDEs JetBrains do usuário.

| Sistema | Pasta |
|---|---|
| Windows | `%APPDATA%\JetBrains\copilot-branch-tracker` |
| macOS | `~/Library/Application Support/JetBrains/copilot-branch-tracker` |
| Linux | `~/.config/JetBrains/copilot-branch-tracker` |

Os arquivos têm o mesmo formato da extensão do VS Code: `requests`, `credits`, `sessions` e `activity` (`-AAAA-MM.jsonl`), mais `state.json`, `chat-error.json` e `tracker.log`. Há também `agent-dirs.json`, com a última branch vista em cada pasta do agente, usada para conciliar depois que o projeto fecha. Nos pedidos, `e: true` marca um turno exato e ids `prov:...` são turnos provisórios. As configurações ficam em `copilotBranchTracker.xml`, nas opções da IDE.

## Privacidade

- Tudo fica na sua máquina. Nada é enviado a servidores além das chamadas à API do GitHub descritas acima.
- São gravados só repositório, branch, modelo, horário e números.
- Dos bancos do Copilot são lidos só horário, ids, projeto, modelo, créditos, tokens e título da conversa. O título aparece no painel, mas não é gravado nem vai para o log. No banco do agente, o título é a primeira linha do primeiro pedido (até 120 caracteres). O resto dos prompts e das respostas não é usado.

## Erros e logs

- Com erro, a barra de status mostra ⚠ (ou ⚙ se faltar conexão). O painel mostra o aviso no topo e o erro também aparece numa notificação.
- **Mostrar logs** abre `tracker.log` no editor, com cada leitura, as respostas de erro e para onde foram os créditos.
- **Conferir turnos do chat com a fonte**: rode uma vez, faça alguns pedidos, espere 2 ou 3 minutos e rode de novo. Mostra quanto a fonte cresceu e quantos turnos foram detectados. Se você fez pedidos e nenhum turno apareceu, a leitura do banco falhou.
- **Testar conexão** e **Diagnosticar cota da sessão** funcionam como no VS Code.

## Configurações

Em **Settings › Tools › Copilot Branch Tracker**. As opções são as mesmas do VS Code: modo, pausa da sessão automática, regex do nome, escopo, conta, usuário, URL, intervalo, inatividade, atraso e encerramento de auditoria esquecida. O atalho fica em **Keymap › Main Menu › Tools › Copilot Tracker**.

## Limitações

- Ao vivo, os créditos por turno são uma divisão do crescimento da fonte. No Copilot 1.20+ (modo Agent) eles viram exatos quando o projeto fecha; nas versões anteriores e no modo Ask/Chat, ficam estimados.
- Se a IDE travar ou for encerrada à força, a conciliação acontece na próxima abertura, com o banco liberado.
- Turno exato que não foi visto ao vivo (plugin desligado, IDE em outra máquina) vai para a última branch vista na pasta do projeto.
- Nas versões anteriores do Copilot, o modelo de cada turno é o escolhido no painel do chat no momento da leitura, não o que respondeu.
- Os formatos dos bancos são internos do plugin Copilot e podem mudar.
- O histórico do VS Code e o do JetBrains ficam separados. Usar as duas IDEs ao mesmo tempo com a mesma conta conta o mesmo consumo nas duas.

## Build

Requer JDK 21. O Gradle baixa a plataforma IntelliJ na primeira vez.

```bash
./gradlew buildPlugin    # build/distributions/copilot-branch-tracker-intellij-<versão>.zip
./gradlew test           # testes (COPILOT_XD_SAMPLE=<pasta de um banco copiado> testa a leitura real)
./gradlew verifyPlugin   # Plugin Verifier
./gradlew runIde         # IDE de teste com o plugin
```

Para instalar o zip: **Settings › Plugins › ⚙ › Install Plugin from Disk...**. Para publicar no canal `eap` do JetBrains Marketplace: `JETBRAINS_MARKETPLACE_TOKEN=... ./gradlew publishPlugin`.
