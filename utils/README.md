# utils

## copilot_creditos_agentes.py

Mostra os créditos do Copilot por sessão e por agente, com totais por agente.
O script só lê (copia os bancos antes de abrir) e precisa apenas de Python 3.8+.

```
python utils/copilot_creditos_agentes.py                      # tabela sessão × agente + totais
python utils/copilot_creditos_agentes.py --desde 2026-11-01   # período (também aceita --ate)
python utils/copilot_creditos_agentes.py --pasta meu-projeto  # filtra por pasta ou repositório
python utils/copilot_creditos_agentes.py --agente revisor     # filtra por agente
python utils/copilot_creditos_agentes.py --csv creditos.csv   # exporta (separador ;); também aceita --json
```

Cada linha da saída é uma combinação de sessão e agente, com estas colunas: início, origem (VS Code ou CLI), título, repositório, branch, pasta, modo, agente, invocações, requisições, modelos, tempo de API e créditos.

- **Créditos por agente:** vêm do `agentMetrics` de `~/.copilot/session-state/<id>/events.jsonl`, convertidos com `totalNanoAiu / 1e9`.
- **Conferência:** a coluna `creditos_vscode_turnos` traz a soma do `turn_usage` do `session.db` do VS Code, para comparar com o agente principal.
- **Sessões sem log de eventos:** aparecem como agente `main`, com o total por turno.

## copilot_sessao_dump.py

Mostra tudo o que o GitHub Copilot (VS Code / Agent Host) grava em disco para cada sessão de chat ou agente.
O script só lê: copia os bancos para uma pasta temporária antes de abrir, então não altera nada do VS Code.
Precisa apenas de Python 3.8+ (biblioteca padrão).

```
python utils/copilot_sessao_dump.py --list            # lista as sessões com conversa
python utils/copilot_sessao_dump.py --agentes         # agentes/subagentes usados em todas as sessões
python utils/copilot_sessao_dump.py                   # extrai a mais recente
python utils/copilot_sessao_dump.py --session <id>    # extrai uma sessão específica
python utils/copilot_sessao_dump.py --last 5 --cli    # as 5 últimas + ~/.copilot/session-store.db
```

Para cada sessão, a saída tem:

- `RESUMO.md`: modelo, modo e agente, pasta e branch, créditos por turno, linhas por tabela, ferramentas e arquivos editados.
- `tabelas/`: todas as linhas de `agentSessionData/<id>/session.db`, mais as linhas ligadas à sessão em `agent-host.db` e no `session-store.db` do Copilot Chat.
- `arquivos/`: conteúdo antes e depois de cada arquivo editado pelo agente.
- `terminal/`: saída de cada comando que o agente rodou.
- `session-state/`: o log de eventos do Copilot SDK (`~/.copilot/session-state/<sdkSessionId>/events.jsonl`). Traz o prompt original, o prompt transformado e `model.messages_snapshot`, que é o contexto inteiro enviado ao modelo.
- `git_checkpoints.txt`: refs `refs/agents/<sessão>/checkpoints/...` que o agente cria no repositório.
- `ALERTAS_SEGREDOS.md`: possíveis tokens, chaves e senhas, com o valor mascarado.

### Agentes usados

`--agentes` percorre todos os `~/.copilot/session-state/*/events.jsonl` e gera:

- `AGENTES.md`: para cada agente ou subagente, o número de sessões e de invocações, os créditos, os modelos, o último uso, a descrição e as pastas onde rodou.
- `agentes_invocacoes.csv`: uma linha por invocação, com sessão, pasta, início, fim, status, modelo e origem do modelo.

As informações vêm de três fontes no log:

- eventos `subagent.selected`, `subagent.started`, `subagent.completed` e `subagent.failed`: nome, descrição, modelo e ferramentas permitidas;
- `agentMetrics` em `session.shutdown` e `session.usage_checkpoint`: consumo por agente;
- `agentMode`: o modo do agente.

O `RESUMO.md` de cada sessão também tem a seção "Agentes usados nesta sessão". Ele lista ainda os agentes e instruções definidos no projeto (`.github/agents`, `chatmodes`, `prompts`, `instructions`, `copilot-instructions.md`, `AGENTS.md`, `.vscode/mcp.json`).

**Atenção:** a saída tem o conteúdo bruto das conversas. Trate como sensível e apague depois.
O formato é interno do VS Code e muda entre versões.
