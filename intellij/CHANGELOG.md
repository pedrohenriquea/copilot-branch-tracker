# Changelog

## 0.12.1

- Notas de versão na página do JetBrains Marketplace e link para o código-fonte.

## 0.12.0

- **Créditos exatos por turno no modo Agent (Copilot para JetBrains 1.20+).** O Copilot passou a gravar, por turno, créditos, tokens (entrada, cache, saída), modelo que respondeu e duração, num banco por projeto (`chat-agent-sessions/<pasta>/copilot-agent-sessions-nitrite.db`). O plugin lê esse banco e mostra os valores no painel.
- Como o Copilot trava o banco enquanto o projeto está aberto, os turnos aparecem primeiro com o valor estimado e são trocados pelo valor exato quando o projeto (ou a IDE) fecha. A diferença sai de "(fora do IntelliJ)" ou entra nele, para o total continuar igual ao da fonte.
- A pasta de cada projeto vem do `.idea/workspace.xml` (componente `CopilotPersistence`): os turnos de tarefas em projetos diferentes não se misturam.
- Auditorias encerradas passam a somar as linhas gravadas, incluindo as correções feitas depois do fim.
- Dependência opcional do plugin GitHub Copilot, para ler o banco com as mesmas bibliotecas que ele usa.
- O banco Xodus das versões anteriores do Copilot continua sendo lido.

## 0.11.0

Primeira versão para IDEs JetBrains (2024.3 ou mais nova), com as funções da extensão do VS Code 0.11.0:

- **Modo automático (padrão).** Cada turno do Copilot Chat vai para o projeto/branch da conversa, sem clique. Como o Copilot para JetBrains não grava créditos por turno, o crescimento da fonte entre duas leituras é dividido entre os turnos do intervalo, e a fonte é lida 90 s depois de cada turno novo.
- Sessões automáticas por branch, com pausa configurável e nome da tarefa tirado da branch.
- **Modo manual** com auditorias (iniciar, finalizar, descartar, encerramento por inatividade, atraso da fonte).
- Barra de status, painel (tool window com o mesmo HTML do VS Code), CSV, notificações e logs.
- Fonte: login do plugin GitHub Copilot (sem token) ou API de billing de AI credits com token no Password Safe.
