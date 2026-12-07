# Logs de execução e relatos de problemas

Os logs normais registram falhas, novas tentativas automáticas, resultados de chamadas a sites e mudanças no ciclo de vida do app. Antes de abrir uma issue, exporte um relatório anonimizado, revise o conteúdo e anexe-o junto com os passos para reproduzir o problema.

Para problemas difíceis, ative os logs de depuração só nesta execução, para capturar uma reprodução imediata, ou só na próxima abertura, para capturar a inicialização. Um aviso aparece quando o modo de depuração agendado começa. O modo de depuração termina quando você fecha o app; a opção da próxima abertura vale apenas para a próxima vez que você abrir o app.

Os logs persistentes ficam desativados por padrão: cada inicialização substitui os registros recentes de execução. Quando ativados, os registros se acumulam entre as inicializações e os mais antigos só são descartados ao chegar a 100 MiB. Ao desativá-los, o histórico de execução é substituído imediatamente. O histórico independente de falhas não é afetado.

A depuração acrescenta tempos de requisição, novas tentativas e estados de cache e de reprodução, sem contas, cookies, tokens, conteúdo, caminhos locais nem links assinados completos. A página mostra os registros recentes; as exportações incluem todos os logs de execução mantidos. O modo anonimizado também oculta os hosts de destino e as versões detalhadas do sistema. Revise as exportações antes de compartilhá-las.
