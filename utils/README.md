# utils

## copilot_sessao_dump.py

Mostra tudo o que o GitHub Copilot (VS Code / Agent Host) grava em disco para cada sessão de chat ou agente.
O script só lê: copia os bancos para uma pasta temporária antes de abrir, então não altera nada do VS Code.
Precisa apenas de Python 3.8+ (biblioteca padrão).

```
python utils/copilot_sessao_dump.py --list            # lista as sessões com conversa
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

**Atenção:** a saída tem o conteúdo bruto das conversas. Trate como sensível e apague depois.
O formato é interno do VS Code e muda entre versões.
