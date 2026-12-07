# Plataformas e instalação

**Recomendamos o app para celular Android no dia a dia.** Os celulares Android são os únicos dispositivos em que testamos os recursos, o layout da interface e as interações. O Windows e o iOS ainda não têm alguns recursos do Android.

## Android

Android 7.0+. Escolha o APK para o seu dispositivo. A maioria dos celulares e tablets Android usa `arm64-v8a`.

A tradução de páginas de HQ é um recurso opcional que só existe no Android: ela reconhece no aparelho o texto de HQs em japonês ou chinês e desenha a tradução na página. O idioma original pode ser escolhido ou detectado por página; por enquanto, coreano não tem suporte. O texto reconhecido é enviado ao Google Translate; a imagem não é enviada. Os modelos de reconhecimento (cerca de 152 MB, mais um pacote opcional de ~21 MB para chinês) só são baixados depois que você confirma e não entram no backup. Windows, iOS e Web não têm esse recurso.

## Windows

No Windows, escolha o instalador ou o ZIP portátil x64 ou ARM64 que corresponda ao seu dispositivo. Os ZIPs portáteis podem ser extraídos e executados diretamente. Os arquivos marcados com `unsigned` não são assinados. Os backups do Windows incluem anotações de leitura, recursos da Taverna e conversas. As sessões dos sites são opcionais. Guarde o arquivo original e confira os trechos e as conversas restaurados.

## Web

A versão web é, por enquanto, uma demonstração. Não a recomendamos como cliente principal no dia a dia. Você pode [hospedá-la por conta própria](../../../clients/web/DEPLOYMENT.md) para uma pessoa. O acesso remoto exige HTTPS e uma credencial da instância. Os clientes não sincronizam automaticamente. A Web aceita JSON e `.parkbak`. As seções compartilhadas do .parkbak levam coleções, histórico, progresso, notas, alvos de inscrição, recursos e conversas da Taverna, configurações compartilhadas e sessões de sites opcionais. Confira no relatório de restauração os itens específicos de cada plataforma. Depois de importar, confira as coleções e o progresso; salve a mídia baixada separadamente.

## iOS

O iOS 15 ou posterior é necessário. Assine o IPA antes da instalação. Os arquivos marcados com `unsigned` precisam ser assinados novamente. A instalação depende do perfil de provisionamento. Ao atualizar, use o mesmo bundle ID e a mesma identidade de assinatura para manter o acesso aos dados e aos itens do Keychain. Não é possível instalar atualizações dentro do app.

O iOS pode suspender em segundo plano downloads, gravações ou traduções longos. Mantenha o app aberto durante tarefas longas. As verificações de inscrições são agendadas pelo sistema; forçar o encerramento do app pode interrompê-las. O HLS offline permanece como uma playlist com segmentos. Os jogos em HTML exigem o iOS 17 ou posterior para isolar os saves. O Flash não é compatível; os controles virtuais podem não chegar a frames de outra origem. O bloqueio do app oculta a prévia no seletor de apps. O bloqueio de capturas de tela, a virada de página com as teclas de volume e a seleção manual da taxa de atualização não estão disponíveis. Alguns sites podem exigir uma verificação que não pode ser concluída no iOS; a reprodução e os downloads dependem dos formatos compatíveis.
