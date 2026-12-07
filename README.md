[Português (Brasil)](README.md) · [简体中文](docs/i18n/zh-Hans/README.md) · [繁體中文](docs/i18n/zh-Hant/README.md) · [日本語](docs/i18n/ja/README.md) · [한국어](docs/i18n/ko/README.md) · [English](docs/i18n/en/README.md) · [Español](docs/i18n/es/README.md) · [Русский](docs/i18n/ru/README.md) · [العربية](docs/i18n/ar/README.md)

# HentaiPark

Aplicativo cliente (Flutter/Dart) para Android, com versões para Windows, iOS e Web, que agrega conteúdo adulto (18+) de sites de terceiros: quadrinhos, animes, vídeos, imagens, novelas e jogos. Reúne busca entre sites, leitura, reprodução, favoritos, downloads e tradução de textos em um só lugar, e carrega cada site por meio de plugins JavaScript. Este repositório é um fork de [twobirdsfly/Hentai-Park](https://github.com/twobirdsfly/Hentai-Park) que adiciona a interface em português do Brasil.

> **18+** Uso restrito a adultos, dentro do que a lei local permite. O conteúdo vem de sites de terceiros; o HentaiPark não hospeda o conteúdo original.

Versão atual em `pubspec.yaml`: 0.15.6+87. Licença: AGPL-3.0 ([LICENSE](LICENSE)).

## Estado atual

- Fork com dois remotos: `origin` (sminato27/Hentai-Park) e `upstream` (twobirdsfly/Hentai-Park).
- O fork adiciona a tradução da interface em pt-BR (`assets/i18n/pt.json`), as permissões do iOS em português, o pacote de termos de world book e as traduções da documentação em `docs/i18n/pt/`. O restante do histórico vem do projeto original.
- Segundo a documentação do projeto, apenas a versão Android para celular foi testada em dispositivo real. Windows e iOS não têm todas as funções do Android. A versão Web é uma demonstração, com uma instância por pessoa e sem sincronização com os outros clientes (`docs/PLATFORMS.md`).
- O idioma `pt` tem arquivos `.lproj` do iOS (permissões em português), pacote de termos de world book e tradução do README, de `PLATFORMS.md`, `DIAGNOSTICS.md` e `SITES.md` em `docs/i18n/pt/`. `SOURCE_API.md` não foi traduzido. Não há pacotes de tradução de tags em `pt`: o repositório só distribui pacotes em chinês simplificado, como acontece com os outros idiomas (`docs/DEVELOPMENT.md`).
- As documentações de engenharia (`AGENTS.md`, `docs/`) estão em chinês simplificado. O README original em chinês está em `docs/i18n/zh-Hans/README.md`; as demais traduções estão em `docs/i18n/`.
- A tradução de páginas de HQ ainda não foi testada em dispositivo real pelo autor do fork: foi verificada só em testes na JVM, testes de Dart e builds de release. O texto original pode ser japonês ou chinês (o chinês vertical não é lido e o chinês exige um pacote opcional de ~21 MB); não há suporte a coreano, nem a tiras longas de webtoon (proporção altura/largura acima de 2,2), nem a tradução de capítulo inteiro; o texto de efeitos sonoros fica sem tradução. Detalhes em `docs/DEVELOPMENT.md`.

## Funções

Descritas na documentação do projeto; a disponibilidade varia por site e por plataforma.

- Busca entre vários sites, com filtros por tipo de mídia, e abertura direta por link ou código.
- Leitura de quadrinhos (rolagem, páginas, página dupla), reprodução de vídeo, leitura e narração de novelas, jogos web.
- Favoritos com grupos, progresso, histórico, inscrição em autores, canais e palavras-chave, e aviso de novos capítulos.
- Downloads para uso offline; importação e exportação em CBZ e exportação em PDF.
- Tradução de títulos, capítulos, descrições, tags, comentários, textos, legendas e danmaku; bloqueio de conteúdo por tags.
- Tradução de páginas de HQ (só no Android, opcional): reconhece no aparelho os balões e o texto em japonês ou chinês, traduz e desenha o resultado na página. Só o texto reconhecido vai ao Google Translate; a imagem não é enviada. Os modelos (cerca de 152 MB, mais um pacote opcional de ~21 MB para chinês) são baixados sob demanda e ficam fora do backup (`docs/DEVELOPMENT.md`, `docs/licenses/COMIC_TRANSLATE.md`).
- Bloqueio do app, modo anônimo, capa desfocada e backup (`.parkbak`) de favoritos, progresso, inscrições e configurações.
- Módulo "taverna" (chat com personagens e world books) que envia dados ao serviço compatível com OpenAI escolhido pelo usuário (`docs/SITES.md`).
- Pesquisa reversa de imagens e rankings, com a lista de serviços em `docs/SITES.md`.

## Estrutura

| Caminho | Conteúdo |
| --- | --- |
| `lib/core/` | Modelos, configurações, internacionalização, bloqueio do app, diagnóstico |
| `lib/engine/` | Carregamento e execução dos plugins, rede, cookies, isolamento, ponte nativa |
| `lib/images/`, `lib/library/` | Imagens e cache; biblioteca, downloads, backup e migração |
| `lib/ui/`, `lib/video/`, `lib/novel/`, `lib/game/`, `lib/tavern/`, `lib/subscriptions/` | Telas e módulos de vídeo, novela, jogo, taverna e inscrições |
| `lib/comic_translate/` | Tradução de páginas de HQ (Dart): ponte nativa, modelos e download, motor de tradução, cache, fila e sessão |
| `assets/sources/` | Plugins de sites (101 arquivos `.js`); `index.json` é o manifesto oficial |
| `assets/runtime/park_runtime.js` | Runtime dos plugins |
| `assets/i18n/` | Textos da interface (inclui `pt.json`) |
| `android/`, `ios/` | Projetos nativos |
| `android/app/src/main/kotlin/com/hentaipark/hentai_park/comic/` | Tradução de páginas de HQ (Kotlin): detecção, OCR com ONNX Runtime, apagar e desenhar o texto, canal `hentai_park/comic` |
| `clients/web/` | Cliente Web (Node.js e pnpm, com Docker) |
| `clients/windows/` | Cliente Windows (.NET, solução `HentaiPark.Windows.sln`) |
| `tools/` | Scripts de verificação, publicação e build |
| `docs/` | Documentação (desenvolvimento, plataformas, sites, protocolo de plugins, design) |
| `.github/workflows/` | Verificações e releases (Android, iOS, Windows, Web) |

## Como configurar e rodar

Somente o que está na documentação e nos workflows do repositório. Nada disso foi executado na elaboração deste README.

- Ferramentas indicadas em `docs/DEVELOPMENT.md`: Flutter 3.47.7 (Dart 3.13.5), JDK 17 e Node.js 22.
- Dependências e build Android:

```powershell
flutter pub get
flutter build apk --release --split-per-abi
```

  O build de release exige `android/key.properties` com `storeFile`, `storePassword`, `keyAlias` e `keyPassword`; sem isso ele falha e não usa assinatura de debug. Não versione esse arquivo.
- Verificações do projeto (as mesmas do CI, em `.github/workflows/check.yml`):

```powershell
./tools/check.ps1
```

- Verificação dos textos de interface: `node tools/check_localizations.mjs`.
- Cliente Windows, Web e iOS: ver `docs/windows/DEVELOPMENT.md`, `clients/web/DEPLOYMENT.md` e `docs/DEVELOPMENT.md`.

## Observações

- Plugins de terceiros são mantidos por seus autores; avalie a segurança antes de instalar.
- Backups `.parkbak` e o histórico de pesquisa reversa não são criptografados. A taverna envia mensagens e dados de personagem ao serviço escolhido e pode gerar custo.
- Ao enviar problemas, remova contas, cookies, tokens, backups e links assinados completos (`docs/DIAGNOSTICS.md`).
- Regras para quem altera o código: `AGENTS.md`. Plataformas: `docs/PLATFORMS.md`. Sites suportados: `docs/SITES.md`. Protocolo de plugins: `docs/SOURCE_API.md`. Notas de versão: `docs/RELEASE_NOTES.md`.
- Avisos de terceiros: `docs/licenses/README.md`.
