# Copilot Branch Tracker

Mede quantos créditos do GitHub Copilot cada projeto/branch consome. Extensão independente, não oficial.

| Pasta | O que é | Build |
|---|---|---|
| [vscode/](vscode/) | Extensão do VS Code (TypeScript). Publicada no Marketplace como `pedrohenriquea.copilot-branch-tracker`. | `npm install && npm run package:pre` |
| [intellij/](intellij/) | Plugin para IDEs JetBrains (Kotlin, IntelliJ Platform 2024.3+). | `./gradlew buildPlugin` |

As duas versões têm as mesmas funções: modo automático e manual, auditorias com nome, painel, CSV, fonte pela sessão do Copilot ou pela API de billing. A extensão do VS Code está na 0.11.0 e o plugin JetBrains na 0.12.0 (créditos exatos do Copilot 1.20+).

A diferença está na origem dos dados por pedido:

| | VS Code | JetBrains |
|---|---|---|
| Conversas do Copilot | `.jsonl` em `workspaceStorage/<id>/chatSessions` | Copilot 1.20+ (Agent): banco Nitrite por projeto em `github-copilot/<ide>/chat-agent-sessions`; versões anteriores: banco Xodus em `chat-sessions` |
| Créditos e tokens por pedido | gravados pelo Copilot, lidos na hora | Copilot 1.20+ (Agent): gravados pelo Copilot, mas o banco fica travado com o projeto aberto, então são estimados ao vivo e viram exatos quando o projeto fecha. Versões anteriores: só estimados |
| Projeto da conversa | pela janela | pela pasta do projeto (`CopilotPersistence`) ou pelo `projectName` |
| Sessão do Copilot (sem token) | login GitHub do VS Code | login do plugin Copilot (`github-copilot/apps.json`) |

O histórico de cada IDE fica numa pasta própria: as duas não somam juntas. Detalhes em [vscode/README.md](vscode/README.md) e [intellij/README.md](intellij/README.md).
