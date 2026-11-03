# Branch Tracker for GitHub Copilot

Extensão de VS Code que mede quantos créditos e tokens do GitHub Copilot cada projeto/branch consome. No modo automático (padrão), cada pedido do Copilot Chat vai para a branch da janela onde foi feito, sem clicar em nada. No modo manual, você inicia e finaliza uma auditoria por tarefa. A extensão mostra os créditos, os tokens, os modelos usados e cada pedido feito no Copilot Chat.

> Extensão independente, **não oficial**. Não é afiliada, patrocinada nem endossada pela GitHub ou pela Microsoft. GitHub e GitHub Copilot são marcas registradas da GitHub, Inc. Os valores são estimativas e não substituem a fatura oficial.

## Como usar

### Modo automático (padrão)

1. Abra o projeto na branch em que vai trabalhar e use o Copilot Chat normalmente.
2. A barra de status mostra os créditos da sessão atual da branch: `〜 3,2 cr · PROJ-123`. Clique para abrir o painel.

Pedidos seguidos na mesma branch formam uma **sessão**. Uma pausa maior que `autoGapMinutes` (padrão 30) começa outra. O nome da tarefa sai do nome da branch (`feature/PROJ-123-login` → `PROJ-123`, configurável em `autoLabelPattern`).

**Tarefas em paralelo:** use uma janela do VS Code por projeto ou, no mesmo repositório, um `git worktree` por branch. Cada janela anota a própria branch em cada pedido, então os créditos e tokens de cada tarefa ficam separados.

Quer um nome específico ou agrupar uma tarefa? Use **Auditoria com nome** no tooltip ou `Ctrl+Alt+Shift+A`. No modo automático, ela recebe **só os pedidos da branch dela**. Pedidos de outras janelas continuam nas sessões automáticas das branches deles.

### Modo manual

Rode **Copilot Tracker: Mudar modo (automático/manual)** ou defina `copilotTracker.mode` como `manual`.

1. Abra um arquivo do projeto, na branch em que vai trabalhar.
2. Clique em **● Auditar** na barra de status (ou `Ctrl+Alt+Shift+A`; no Mac, `Cmd+Alt+Shift+A`). Dê um nome à tarefa, se quiser (ex.: número do chamado), e tecle Enter.
3. Trabalhe normalmente. A barra de status vira um cronômetro com os créditos até agora: `⏹ 00:42:13 · 12,3 cr · PROJ-123`, com um alerta se você estiver em outra branch.
4. Clique no cronômetro (ou use o mesmo atalho) para finalizar. Aparece um resumo com os créditos e o tempo, e um atalho para o painel.

Iniciou por engano? Passe o mouse no cronômetro e escolha **Descartar**. No manual, o consumo volta para "fora de auditoria"; no automático, os pedidos voltam para a sessão automática da branch. A auditoria não fica no histórico.

Na primeira vez, a extensão se conecta sozinha à conta do Copilot já logada no VS Code (veja [Conexão](#conexão)). Se o VS Code pedir permissão, o item da barra de status mostra **⚙ Copilot Tracker**: clique e confirme em "Permitir".

## O painel

Clique em **Abrir painel** no tooltip da barra de status (ou rode **Copilot Tracker: Abrir painel**):

- **Cartão do topo:** no automático, a sessão da branch atual (créditos, pedidos, tokens); com auditoria em andamento, cronômetro, créditos e botões para finalizar ou descartar.
- **Totais do período** (hoje, 7 dias, 30 dias, tudo): créditos com branch (ou em auditorias), número de sessões e auditorias, tempo, tokens, valor de tabela e créditos sem branch.
- **Tarefas:** uma linha por sessão automática (marcada `auto`) ou auditoria; clique (ou Enter) para ver os créditos por modelo e os pedidos do Copilot Chat dela, com horário, conversa, modelo (o que respondeu e o escolhido, ex.: `auto`), modo, tokens e créditos.
- **Por projeto / branch:** soma de cada branch, com tokens.
- **Modo:** o botão "Modo: automático/manual" no topo alterna o modo.
- **Exportar CSV:** uma linha por sessão ou auditoria, com tipo, início, fim, duração, pedidos, tokens de entrada e saída, créditos e créditos por modelo.

## Como funciona

A métrica combina duas fontes:

| Fonte | O que informa | De onde vem |
|---|---|---|
| Conversas do Copilot Chat | Cada pedido: horário, modelo, modo, tokens e créditos (`copilotCredits`) | Arquivos que o próprio Copilot grava na sua máquina |
| API do GitHub | Total de créditos da conta | `copilot_internal/user` (sessão) ou API de billing (token) |

Os **pedidos** dizem de qual branch veio cada crédito. O **total** confere a soma e revela o consumo de fora do VS Code.

### Fluxo (modo automático)

```text
 ┌──────────────────────────────────────────┐
 │ 1. Você envia um pedido no Copilot Chat  │
 └────────────────────┬─────────────────────┘
                      ▼
 ┌──────────────────────────────────────────┐
 │ 2. O Copilot grava a conversa em         │
 │    <User>/workspaceStorage/<id>/         │
 │    chatSessions/<conversa>.jsonl         │
 └────────────────────┬─────────────────────┘
                      ▼  verificação a cada 5 s
 ┌──────────────────────────────────────────┐
 │ 3. A extensão encontra um requestId novo │
 │    e anota o projeto e a branch da       │
 │    janela (extensão Git do VS Code)      │
 └────────────────────┬─────────────────────┘
                      ▼
 ┌──────────────────────────────────────────┐
 │ 4. A resposta termina e o Copilot grava  │
 │    copilotCredits, tokens e modelo       │
 └────────────────────┬─────────────────────┘
                      ▼
 ┌──────────────────────────────────────────┐
 │ 5. A extensão grava o pedido, com a      │
 │    branch, em requests-AAAA-MM.jsonl     ├──► Barra de status e painel
 └────────────────────┬─────────────────────┘    mostram na hora
                      ▼  a cada 10 min (pollMinutes)
 ┌──────────────────────────────────────────┐
 │ 6. A extensão lê o total da conta na     │
 │    API do GitHub                         │
 └────────────────────┬─────────────────────┘
                      ▼
 ┌──────────────────────────────────────────┐
 │ 7. Concilia em credits-AAAA-MM.jsonl:    │
 │    • cada pedido → projeto/branch dele   │
 │      (ou a auditoria com nome da branch) │
 │    • total − pedidos →                   │
 │      "(fora do VS Code)"                 │
 └──────────────────────────────────────────┘
```

No **modo manual**, os passos 1 a 5 só detalham os modelos. No passo 7, todo o crescimento do total entre o início e o fim vai para a auditoria aberta e, sem auditoria, para "(fora de auditoria)".

### 1. Arquivos do Copilot Chat

O Copilot grava cada conversa em `<User>/workspaceStorage/<id>/chatSessions/<conversa>.jsonl`, onde `<id>` é a pasta da janela. Janelas sem pasta aberta usam `<User>/globalStorage/emptyWindowChatSessions/`.

| Sistema | `<User>` |
|---|---|
| Windows | `%APPDATA%\Code\User` |
| macOS | `~/Library/Application Support/Code/User` |
| Linux | `~/.config/Code/User` |

No VS Code Insiders, troque `Code` por `Code - Insiders`.

### 2. Como a extensão percebe um pedido

1. A cada **5 s**, cada janela lista os `.jsonl` da pasta dela e relê só os que mudaram (data e tamanho).
2. O arquivo é um log de alterações: a linha `kind 0` traz o estado inicial, a `1` altera um campo e a `2` acrescenta itens. A extensão reaplica as linhas e monta a conversa.
3. **Um `requestId` novo é um pedido que começou.** Nesse instante, a extensão anota o projeto e a branch da janela: o repositório Git do arquivo aberto no editor, com o nome tirado do remote `origin` (ex.: `org/repo`).
4. Quando a resposta termina, o Copilot grava `copilotCredits` no pedido. A extensão grava então a linha em `requests-AAAA-MM.jsonl`.
5. Se a resposta terminar e, 2 min depois, ainda não houver `copilotCredits`, a extensão grava um erro em `chat-error.json` e no log, porque o formato pode ter mudado.

Ao abrir a janela, conversas sem alteração há mais de 15 min são tratadas como histórico e ignoradas. O arquivo é lido inteiro, mas só os metadados e o título da conversa são usados. Prompts, respostas e código não são gravados nem vão para o log.

### 3. Total na API do GitHub

- **Quando:** a cada `pollMinutes` (padrão 10), a cada 2 min com auditoria aberta e na hora ao iniciar ou finalizar uma. Só uma janela consulta por vez; as outras usam o resultado dela.
- **Sessão (padrão):** `GET https://api.github.com/copilot_internal/user`, com o login GitHub do VS Code. Usado = franquia − restante + excedente.
- **Token:** `GET https://api.github.com/{users|organizations|enterprises}/{conta}/settings/billing/ai_credit/usage`, com o total do dia por modelo.
- **Conferência:** crescimento do total − soma dos pedidos = consumo de fora do VS Code (Copilot CLI, github.com, outra IDE).

### 4. Para onde vão os créditos

**Modo automático**

- Cada pedido vai para a branch anotada nele. Como os créditos vêm do pedido, e não da diferença entre leituras, tarefas simultâneas em janelas diferentes não se misturam.
- O que a fonte mostrar além dos pedidos (Copilot CLI, github.com, outra IDE) vai para "(fora do VS Code)", sem branch.
- Uma auditoria com nome recebe só os pedidos da branch dela, feitos entre o início e o fim.

**Modo manual**

- **Dentro da auditoria:** **todo** o crescimento da fonte vai para a branch dela, mesmo que você troque de branch ou use outra janela. Consumo feito fora do VS Code no mesmo período (github.com, Copilot CLI) também entra.
- **Fora de auditoria:** tudo vai para um único total, "(fora de auditoria)", sem rateio entre branches.
- Os pedidos do chat servem para o detalhe por modelo. O que a fonte mostrar além dos pedidos aparece como "sem detalhe de modelo".

**Nos dois modos**

- **Primeira leitura:** só marca o ponto de partida; o consumo anterior não é atribuído a nada.
- **Auditoria esquecida:** depois de `auditIdleMinutes` (padrão 30) sem uso do editor nem do chat em nenhuma janela, ela é encerrada no horário do último uso, com aviso.
- **Atraso da fonte:** com `lagMinutes` > 0, a auditoria ainda recebe o consumo lido até esse prazo depois do fim. Pedidos do chat feitos depois do fim não entram. Com a sessão do Copilot o atraso é praticamente zero.
- **Várias janelas:** só uma auditoria com nome por vez, válida para todas; só uma janela lê a fonte por vez, para não contar o mesmo consumo duas vezes.
- **Valor em US$:** preço de tabela (US$ 0,01 por crédito), não a cobrança. Créditos dentro da franquia do plano não geram custo extra.

## Conexão

### Sessão do Copilot (sem token, padrão)

Sem token configurado, a extensão usa a conta GitHub já conectada ao VS Code e lê a cota mensal de créditos, como faz a própria extensão do Copilot. Se o VS Code ainda pedir permissão, use **Usar sessão do Copilot** no aviso, no tooltip ou no comando **Copilot Tracker: Usar sessão do Copilot (sem token)** e confirme em "Permitir".

- Consumo = franquia − restante + excedente, comparado entre leituras.
- Na virada do ciclo mensal o contador recomeça do zero; o pouco consumo entre a última leitura e o reset não é contado.
- Se a sessão do VS Code mudar para outra conta, a extensão avisa em vez de medir a conta errada.
- Usa um endpoint interno e não documentado do GitHub (`copilot_internal/user`), que pode mudar sem aviso. Contas com cota ilimitada não têm contador e não podem ser medidas assim.

### Token (API de billing)

Rode **Copilot Tracker: Configurar conexão**, escolha conta pessoal, organização, enterprise ou URL personalizada, e depois **Copilot Tracker: Configurar token do GitHub**.

- **Conta pessoal** (Copilot Pro/Pro+ pago por você): fine-grained token da sua conta com a permissão de usuário **Plan: read**. Só aparece o consumo do plano pago por você.
- **Organização:** fine-grained token ou GitHub App com permissão de organização **Administration: read**. O dono precisa ser admin da org.
- **Enterprise:** token de um enterprise owner ou billing manager.
- O token fica no cofre de segredos do VS Code (SecretStorage), nunca nas configurações nem nos logs. Ele tem permissão de admin de billing: não distribua para o time.

Ao trocar de fonte (escopo, conta, URL ou sessão), a primeira leitura vira só a nova linha de base.

## Onde fica o histórico

Em `<User>/globalStorage/pedrohenriquea.copilot-branch-tracker/` (comando **Copilot Tracker: Abrir pasta de dados**). Os arquivos `.jsonl` são mensais e só recebem linhas novas, nunca são reescritos.

| Arquivo | Conteúdo |
|---|---|
| `requests-AAAA-MM.jsonl` | Um pedido do chat por linha: horário, projeto, branch, modelo, modo, créditos, tokens, duração |
| `credits-AAAA-MM.jsonl` | Para onde foi cada crédito: branch, auditoria, "(fora do VS Code)", ajustes |
| `sessions-AAAA-MM.jsonl` | Resumo de cada auditoria manual encerrada |
| `activity-AAAA-MM.jsonl` | Tempo de uso do editor por branch (encerra auditoria esquecida) |
| `state.json` | Última leitura da API, auditoria em andamento, janela que está consultando |
| `chat-error.json` | Último erro na leitura das conversas |

As sessões automáticas não são gravadas: o painel as calcula a partir de `credits` e `requests`. Apagar a pasta zera o histórico.

## Privacidade

- Tudo fica na sua máquina. Nada é enviado a servidores além das chamadas à API do GitHub descritas acima.
- São gravados só repositório, branch, modelo, horário e números. Nada de código, nomes de arquivo ou conteúdo de prompts.
- Das conversas do Copilot Chat são lidos só metadados (horário, modelo, modo, créditos, tokens) e o título da conversa, exibido no painel. O título não é gravado pela extensão nem vai para o log.

## Erros e logs

- Com erro, o item da barra de status fica vermelho (ou mostra ⚙ se faltar conexão). O tooltip traz a mensagem e links para tentar de novo, reconfigurar e ver logs; o painel mostra o mesmo aviso no topo.
- **Copilot Tracker: Mostrar logs** abre o canal no painel Output com cada leitura, o corpo das respostas de erro e para onde foram os créditos. Para mais detalhe, use **Developer: Set Log Level...** → Copilot Tracker → Debug.
- **Copilot Tracker: Testar conexão** faz uma leitura sem gravar nada.
- **Copilot Tracker: Conferir créditos do chat com a fonte** compara os créditos dos pedidos do chat com o crescimento da fonte: rode uma vez, faça alguns pedidos, espere um ou dois minutos e rode de novo. A sessão arredonda a cota em 0,1 crédito e a API de billing pode atrasar, então diferenças pequenas são esperadas.
- **Copilot Tracker: Diagnosticar cota da sessão (sem token)** registra no log só os campos de cota e plano da sessão.
- Se a leitura das conversas do chat falhar (o formato é interno do Copilot e pode mudar), o erro vai para o log. No manual, a auditoria continua medindo pelo total da fonte, só sem o detalhe por pedido; no automático, o consumo dessa rodada fica sem branch.
- Mensagens comuns: 401 = token inválido ou sessão expirada; 403 = token sem permissão de billing; 404 = escopo, conta ou URL errados; 422 = o usuário pode não pertencer à conta.

## Configurações

| Chave | Padrão | Para que serve |
|---|---|---|
| `copilotTracker.mode` | `auto` | `auto`: por pedido, na branch da janela; `manual`: só auditorias iniciadas por você |
| `copilotTracker.autoGapMinutes` | 30 | Automático: minutos sem pedidos na branch que encerram a sessão |
| `copilotTracker.autoLabelPattern` | `[A-Z][A-Z0-9]+-\d+` | Automático: regex que tira o nome da tarefa da branch (vazio = sem nome) |
| `copilotTracker.scope` | `session` | Fonte: `session` (sem token), `user`, `organization` ou `enterprise` |
| `copilotTracker.account` | vazio | Seu login (conta pessoal ou sessão) ou slug da org/enterprise |
| `copilotTracker.githubUser` | vazio | Login rastreado (vazio = sessão do VS Code ou dono do token) |
| `copilotTracker.apiUrl` | vazio | Endpoint completo, com `{account}` como marcador (vazio = padrão do escopo) |
| `copilotTracker.pollMinutes` | 10 | Intervalo de leitura fora de auditoria (durante uma, 2 min) |
| `copilotTracker.idleMinutes` | 5 | Minutos sem eventos para a janela deixar de contar como em uso |
| `copilotTracker.auditIdleMinutes` | 30 | Minutos sem uso que encerram uma auditoria esquecida |
| `copilotTracker.lagMinutes` | 0 | Atraso da fonte; prazo extra para fechar o total da auditoria |

O atalho pode ser trocado em **Preferences: Open Keyboard Shortcuts** (comando "Iniciar/finalizar auditoria").

## Limitações

- A fonte devolve **créditos** (tokens já convertidos pelo preço do modelo). 1 crédito = US$ 0,01 de tabela.
- Automático: a branch vem do arquivo aberto no editor da janela. Com vários repositórios na **mesma janela** (multi-root), um pedido vai para o repositório do arquivo aberto naquele momento; para tarefas em paralelo, use uma janela por projeto.
- Automático: só pedidos do Copilot Chat no VS Code têm branch. Copilot CLI, coding agent e review no github.com aparecem em "(fora do VS Code)".
- Manual: só uma auditoria por vez. Consumo de outro lugar durante a auditoria entra nela, porque a fonte não informa a origem.
- Dois computadores com a extensão e a **mesma conta** contam o mesmo consumo duas vezes.
- O detalhe por pedido depende do formato interno das conversas do Copilot Chat; só pedidos feitos com a extensão ativa entram.

## Build

```bash
npm install
npm run compile
npm run package       # versão estável
npm run package:pre   # pre-release (marcada como "Pre-Release" no Marketplace)
```
