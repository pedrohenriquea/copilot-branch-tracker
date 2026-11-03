# Changelog

## 0.11.0

- **Modo automático (novo padrão).** Não é mais preciso clicar em "Auditar": cada pedido do Copilot Chat vai para o projeto/branch da janela onde foi feito, com os créditos e tokens informados pelo Copilot. Tarefas em paralelo, em janelas diferentes (ou worktrees), ficam separadas.
- Pedidos seguidos na mesma branch formam **sessões automáticas**; uma pausa maior que `autoGapMinutes` (padrão 30) começa outra. O nome da tarefa sai do nome da branch (`autoLabelPattern`, ex.: `PROJ-123`).
- No automático, o que a fonte mostrar além dos pedidos vai para "(fora do VS Code)", e uma **auditoria com nome** recebe só os pedidos da branch dela. Descartar devolve os pedidos para a sessão automática.
- O **modo manual** continua disponível: `copilotTracker.mode: "manual"` ou o comando "Mudar modo (automático/manual)". Ele funciona como na 0.10.0.
- Barra de status no automático: créditos da sessão da branch atual, sem clique.
- Painel: sessões automáticas e auditorias na mesma lista, coluna de tokens, totais de tokens e botão de modo.
- CSV com tipo (automática/manual), número de pedidos e tokens de entrada e saída.

## 0.10.0

- **Só auditoria manual.** O consumo vai para uma branch apenas enquanto há uma auditoria aberta; fora dela, tudo fica num único total "(fora de auditoria)". Saíram o rateio por tempo ativo e as configurações `outsideAudit` e `showAuditButton`.
- Barra de status com um item só: **● Auditar** para iniciar, cronômetro com créditos para finalizar, ⚙ quando falta conectar. O tooltip tem Finalizar, Descartar e Abrir painel.
- Novo **Descartar auditoria** (iniciada por engano): o consumo volta para fora de auditoria.
- Créditos da auditoria acompanham o uso: pedidos do Copilot Chat entram no número na hora, e a fonte é lida a cada 2 min durante a auditoria.
- Novo painel centrado em auditorias: cartão da auditoria atual, totais do período, lista com detalhe por modelo e pedidos do chat, soma por projeto/branch.
- CSV com uma linha por auditoria.
- Auditoria esquecida também considera o uso do chat antes de encerrar por inatividade.
- A primeira leitura só marca o ponto de partida, sem jogar o consumo anterior em "fora de auditoria".
- Fonte padrão: sessão do Copilot (sem token).
- Mensagem de boas-vindas na primeira execução e comandos de iniciar/finalizar/descartar só aparecem na paleta quando fazem sentido.

## 0.9.0

- Os créditos passam a ser atribuídos **pedido a pedido**: cada janela observa as conversas do Copilot Chat, anota a branch ativa no instante do pedido e grava os créditos informados pelo Copilot (`requests-AAAA-MM.jsonl`).
- O que a fonte registrar além dos pedidos (CLI, github.com, outra IDE) vai para "(fora do VS Code)". Pedidos que a fonte ainda não mostrou ficam pendentes, sem gerar resíduo falso.
- O rateio por tempo ativo vira reserva: só é usado na rodada em que a leitura das conversas falhar.
- Novo comando "Copilot Tracker: Conferir créditos do chat com a fonte".
- A seção "Tarefas no Copilot Chat" mostra só pedidos gravados pela extensão, com a branch exata de cada um; a estimativa por atividade e a importação de conversas antigas foram removidas.

## 0.8.0

- Nova seção **Tarefas no Copilot Chat** no painel: cada conversa com projeto/branch, modelos, modo e créditos; clique para ver os pedidos (horário, duração, tokens, modelo que respondeu e o escolhido, como "auto").
- Resumo por modelo com pedidos, créditos e tokens, inclusive na fonte "Sessão do Copilot", que antes não tinha detalhe por modelo.
- Os créditos de cada pedido vêm do próprio Copilot (arquivos de conversa do VS Code). Só metadados são lidos; o texto das conversas não é guardado nem vai para o log.
- Cada janela grava quais projetos tem abertos (`workspaces.json`), para ligar as conversas ao repositório certo.

## 0.7.2

- Sem token configurado, a extensão passa a usar sozinha a sessão do Copilot já conectada ao VS Code (fonte "Sessão do Copilot", sem token).
- Se o VS Code ainda não liberou a sessão para a extensão, aparece um aviso com o botão **Usar sessão do Copilot**, que só pede "Permitir", como no diagnóstico.
- Novo comando "Copilot Tracker: Usar sessão do Copilot (sem token)".
- O diagnóstico da cota oferece **Usar esta conta no rastreio**.

## 0.7.1

- Botão fixo **● Auditar** na barra de status: inicia com um clique; durante a auditoria vira um cronômetro (hh:mm:ss) que finaliza com um clique.
- Atalho `Ctrl+Alt+Shift+A` (Mac: `Cmd+Alt+Shift+A`) para iniciar/finalizar.
- Configuração `showAuditButton` para esconder o botão quando não há auditoria.

## 0.7.0

- **Auditoria manual**: comandos "Iniciar auditoria na branch atual" e "Finalizar auditoria". Enquanto aberta, todo o consumo vai para a branch de início, sem rateio, com leitura exata no início e no fim.
- Barra de status com a auditoria em andamento (créditos e duração) e alerta se você estiver em outra branch.
- Encerramento automático de auditoria esquecida (`auditIdleMinutes`), no horário da última atividade.
- Painel com a lista de auditorias; resumo de cada uma em `sessions-AAAA-MM.jsonl`.
- Configuração `outsideAudit` para mandar o consumo fora de auditoria para "(fora de auditoria)" em vez do rateio.

## 0.6.1

- Consumo sem atividade no intervalo (ex.: só chat) vai para a última branch usada em qualquer janela, e não mais para a branch da janela que consulta a API.
- O tempo ativo é gravado a cada 15 s (antes, 60 s): o rateio enxerga o tempo das outras janelas quase em tempo real.

## 0.6.0

- Uma janela com erro, ou com uma versão antiga da extensão, não bloqueia mais as consultas das outras janelas: outra assume quando não há leitura válida recente.
- Pastas sem Git passam a contar tempo (branch `(sem git)`). Arquivos fora de qualquer repositório não são mais atribuídos ao primeiro repositório aberto.
- Janelas em segundo plano sem uso deixam de contar tempo; edições do agente em segundo plano continuam contando.
- Quando o total da fonte diminui, a diferença é gravada como ajuste negativo em vez de ser descartada.

## 0.5.1

- Sessão do Copilot: reaproveita a mesma sessão GitHub que a extensão do Copilot usa (mesmos escopos e provedor). Antes, pedir outros escopos abria um login novo no navegador mesmo com o Copilot já logado.
- Suporte a GitHub Enterprise com domínio próprio (`*.ghe.com`): segue `github.copilot.advanced.authProvider` e `github-enterprise.uri`.

## 0.5.0

- Nova fonte **Sessão do Copilot (sem token)**: acompanha o consumo pela conta GitHub conectada ao VS Code, lendo a cota mensal de créditos. Para quem não consegue gerar token com acesso a billing.
- Avisa quando a sessão do VS Code é de outra conta, quando expira e quando a cota é ilimitada.

## 0.4.0

- Primeira versão publicada no Marketplace (publisher `pedrohenriquea`).
- Importa automaticamente o histórico da versão instalada por VSIX (`pedro-amaral.copilot-branch-tracker`).
- Ícone próprio.

## 0.3.x

- Créditos por modelo: painel "Por modelo" e coluna `creditos_por_modelo` no CSV.
- Comando "Diagnosticar cota da sessão (sem token)".

## 0.2.x

- Escopo "conta pessoal" (Copilot Pro/Pro+).
- Logs no painel Output, comandos "Configurar conexão" e "Testar conexão", avisos de erro com ações.
- Troca de escopo, conta ou URL não gera consumo falso.

## 0.1.0

- Tempo ativo e créditos por projeto e branch, painel e exportação CSV.
