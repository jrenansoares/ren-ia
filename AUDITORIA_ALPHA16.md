# Auditoria do Ren — alpha16

Data: 18/12/2026. Branch: `alpha16-opencode-auditoria`, a partir de `30457b5` (alpha15).

## Como ler este documento

Cada achado tem um destes marcadores:

- **Fato**: confirmado lendo o código ou executando algo nesta sessão.
- **Hipótese**: plausível, mas ainda não confirmado.
- **Bloqueio**: não foi possível verificar nesta sessão.

**A base NÃO foi verificada.** A sessão em nuvem não alcança `services.gradle.org`, `plugins.gradle.org`, `repo.maven.apache.org`, `maven.google.com`, `dl.google.com` nem `jitpack.io`, e o PC do usuário não estava conectado. Por isso nenhum `./gradlew`, nenhum teste JVM e nenhum lint foi executado. Todos os testes novos estão escritos, mas **não foram executados**. A primeira ação no PC é compilar e rodar a suíte (veja `PASSAGEM_ALPHA16.md`).

O que foi executado de verdade nesta sessão:

- o script `install-opencode.sh`;
- o `bootstrap.py` do OpenCode, com um executável falso;
- a inspeção do binário oficial do OpenCode 1.19.6 (ELF, glibc, rotas e variáveis).

## Corrigidos nesta branch

| ID | Prioridade | Achado (antes) | Onde | Correção | Evidência |
|---|---|---|---|---|---|
| A16-01 | P0 | `filesDir/upload` era montado inteiro em todo processo Linux: um agente lia anexos de **outras conversas** | `RepositoryModule.kt` (bind `/upload`), `WorkspaceManager.runtimeBindMounts` | Visão por projeto com só os anexos citados no histórico da conversa em execução (`stageConversationFiles`, `WorkspaceManager.kt:113`). A limpeza da visão nunca segue symlinks | Fato (código). `ConversationScopedMountTest` e `ConversationMountFilesTest` não executados |
| A16-02 | P1 | `filesDir/tool_outputs` também era global (saídas longas de ferramentas de todas as conversas) | mesmo bind | Mesma visão por conversa; saídas criadas no turno entram na visão do projeto (`ChatToolFactory.withOutputTruncation`) | Fato (código); teste não executado |
| A16-03 | P1 (A07) | `Runtime.getRuntime().halt(1)` quando as configurações não carregavam: ciclo de fechamento ao perder a chave do Keystore | `PreferencesStore.kt` (init) | Leitura campo a campo. Campo ilegível fica com o padrão, o valor bruto é preservado e copiado para `<campo>__unreadable_backup` antes de ser substituído. Falha total mostra tela de erro com "Tentar novamente", sem gravar nada | Fato (código); 3 testes em `SettingsStoreTest`, não executados |
| A16-04 | P1 | Texto reconhecido por OCR registrado no logcat | `OcrTransformer.kt` | Removido | Fato; `LogPrivacySourceTest` |
| A16-05 | P1 | Corpo de erro do servidor WebDAV e URLs no logcat | `WebDavClient.kt` | Só método e status | Fato; `LogPrivacySourceTest` |
| A16-06 | P1 | `printStackTrace` da listagem de modelos do provedor (a exceção pode trazer o corpo da resposta) | `SettingProviderDetailPage.kt` | Removido | Fato; `LogPrivacySourceTest` |
| A16-07 | P2 | Mensagens de servidores MCP e OAuth no log | `McpOAuthCoordinator.kt`, `McpSessionRegistry.kt` | Só a classe da exceção | Fato |
| A16-08 | P2 (desempenho) | Os adaptadores serializavam o corpo inteiro da requisição só para um log desligado; havia `printStackTrace` em falha de imagem | `InteractionsAPI.kt`, `ClaudeProvider.kt`, `ResponseAPI.kt`, `OpenAIProvider.kt`, `GoogleProvider.kt`, `ChatCompletionsAPI.kt` | Removidos | Fato |
| A16-09 | P1 (A11) | API web local com CORS `anyHost()`: com JWT desligado, qualquer página aberta no navegador do celular lia as conversas | `web/.../Entry.kt` | CORS removido (a interface é servida pelo mesmo servidor) | Fato; sem teste automatizado |
| A16-10 | P2 | `WebServerService` assumia rede (LAN) quando o extra não vinha | `WebServerService.kt` | Padrão só-localhost | Fato |
| A16-11 | P1 (A17) | APK distribuído depurável (variante debug) | `app/build.gradle.kts` | alpha16 sai pela variante **release**, com chave própria e arquivo local ignorado pelo Git | Fato (config). **Risco R8 não medido** (veja A16-R03) |

## Abertos

| ID | Prioridade | Achado | Onde | Situação |
|---|---|---|---|---|
| A16-R01 | P0 | OpenCode (binário Bun 1.4.4) pode não rodar no PRoot do celular. Há relatos de crash do Bun 1.4 em Android e de travamento na 2ª execução em proot ARM64 (OpenCode 1.1.x) | aparelho | **Hipótese.** Primeiro teste da homologação |
| A16-R02 | P1 | PRoot roda com o UID do app e não isola. Um comando aprovado pode ler o ambiente do processo (token do gateway do turno) e qualquer arquivo do projeto | `ProotShellRunner.kt:136`, `projetoia-opencode/bootstrap.py:25` | **Fato, risco residual aceito.** O token vale só no turno e só para rotas gratuitas aprovadas. Cada edição e comando pede aprovação. Nenhuma chave de provedor entra no Linux |
| A16-R03 | P1 | A variante release liga o R8 e o módulo `app` não tem `proguard-rules.pro`. Reflexão ou serialização podem quebrar só na release | `app/build.gradle.kts:66` | **Hipótese.** Compilar debug e release e comparar no aparelho. Se quebrar, reportar com evidência; **não** voltar para debug em silêncio |
| A16-R04 | P1 (A01) | Funções auxiliares (consolidação de memória, títulos) podem não aplicar a mesma política de custo do roteador | `MemoryConsolidationScheduler.kt` | **Não verificado nesta rodada.** Rever no PC |
| A16-R05 | P2 | O terminal do projeto vê os anexos da última conversa preparada; duas conversas no mesmo projeto ao mesmo tempo trocam a visão uma da outra | `WorkspaceManager.stageConversationFiles` | Fato; limite conhecido |
| A16-R06 | P2 | Campos ilegíveis (A07) não ganham aviso na tela; o usuário só percebe pela falta das chaves | `PreferencesStore.kt:226` (`unreadableFields`) | Fato; ligar a um aviso depois |
| A16-R07 | P2 (A10) | `usesCleartextTraffic="true"` global | `AndroidManifest.xml:61` | Fato. Reclassificado como P2: provedores embutidos usam HTTPS e fechar quebraria servidores HTTP da LAN configurados pelo usuário |
| A16-R08 | P2 | `printStackTrace` em telas (Markdown, LaTeX, Mermaid, backup) pode levar trechos de conteúdo ao logcat | `ui/components/richtext/*`, `backup/tabs/*` | Fato; baixo impacto (logcat de app só é lido via adb) |
| A16-R09 | P2 | O gateway do OpenCode não faz streaming incremental: a resposta chega inteira no fim | `OpenAiBridgeCodec.kt:207` | Fato; melhoria posterior. Tempos-limite do OpenCode fixados em 300 s |
| A16-R10 | P1 (A21) | Gate de Android Lint reprovado na alpha04 | — | **Bloqueio** (sem build) |

## OpenCode na alpha16: o que está provado e o que não está

Os cenários marcados como "provado" foram **executados** com o binário oficial `opencode-linux-x64@1.19.6` (SHA-512 `SUQS023u…hzhU1A==`, conferido com o npm; imprime exatamente `1.19.6`). O OpenCode subiu pelo `bootstrap.py` do Ren, em ACP, contra um gateway falso que exige o token do turno. A configuração foi replicada à mão a partir de `OpenCodeConfig` (o código Kotlin não foi executado). Para reproduzir: `scripts/verificacao/opencode_acp_harness.py`. Foi rodado em x86_64 sem PRoot. **No aparelho, nada disso foi provado ainda.**

| Tema | Resultado | Como foi verificado |
|---|---|---|
| Versão e origem (ARM64) | `opencode-linux-arm64@1.19.6`, SHA-512 `WnlZe6…P+c9Q==` conferido; ELF aarch64, glibc ≥ 2.17, Bun 1.4.4 | Executado (hash, `readelf`) |
| Instalador | Rejeita arquivo adulterado e binário que não executa; religa a versão já instalada sem baixar; corrigido o falso positivo da checagem de versão | Executado (`install-opencode.sh`) |
| Leitura dentro do projeto | Funciona **sem** pedir aprovação | **Provado** |
| `external_directory`, leitura (`/etc/passwd`) | **Negada** pela regra, sem chegar a pedir aprovação | **Provado** |
| `external_directory`, escrita (`../fora.txt`) | **Negada**; o arquivo não foi criado | **Provado** |
| `external_directory`, comando (`cat /etc/hostname > …`) | **Negado** antes de pedir aprovação; nada foi criado | **Provado** |
| Escrita dentro do projeto | Pede aprovação com `once`, `always` e `reject`; com `once` o arquivo é criado | **Provado** |
| Comando rejeitado | Não executa (o marcador não existe) | **Provado** |
| Cancelamento com aprovação pendente | `session/cancel` aborta a ferramenta; o turno termina com `cancelled`; nada executa | **Provado** |
| Escopo do `always` | Depois do `always`, um **processo novo pede aprovação de novo**; nada é gravado no HOME | **Provado** entre processos. Dentro da mesma sessão não foi medido. O Ren nunca envia `always`, e cada turno abre processo e sessão novos |
| Ferramentas negadas | `webfetch`, `websearch`, `task`, `skill`, `question` e `lsp` **nem são oferecidas** ao modelo; oferecidas: `bash`, `edit`, `glob`, `grep`, `read`, `todowrite`, `write` | **Provado** (corpo das requisições no gateway) |
| Token | Fora do stderr em todos os cenários; fora dos argumentos e da lista de processos (só `opencode acp`) | **Provado** |
| Ambiente | Só a lista explícita de variáveis; atualização automática, catálogo, LSP, plugins padrão e configuração do projeto desligados | **Provado** (bootstrap com executável falso) |
| Fim do processo | Fechar o stdin encerra o OpenCode em 0,06–0,12 s | **Provado** |
| Timeout mata a árvore de processos | `AgentProcessTransport.close()` usa `destroyForcibly` e o PRoot roda com `--kill-on-exit` | Leitura de código; falta provar no aparelho |
| Dois turnos seguidos | Cada turno é um processo novo que sobe e responde (cenários em sequência); o contexto vai no histórico da conversa | Provado só que processos seguidos funcionam; a retomada de contexto pelo Kotlin não foi executada |
| `/upload` por conversa | Restrição no `WorkspaceManager` (testes JVM escritos, não executados) | Código |
| Anexos no OpenCode | `/upload` fica fora do projeto e é negado. O runner copia só os anexos da conversa para `<cwd>/.ren-anexos`, e a leitura ali funciona **sem** pedir aprovação | **Provado** no banco ACP (leitura em `.ren-anexos` e negação de `/upload`). Cópia, limpeza e `.git/info/exclude` têm testes JVM não executados |
| Voz no OpenCode | Liberada só com o motor OpenCode; mensagem de voz nunca aprova automaticamente | Código e teste JVM (não executado) |
| `stderr` | O OpenCode escreve trechos de código interno ao fechar; o Ren guarda só os últimos 4 KiB e tira token e URL antes de exibir | Leitura de código (`AgentProcessTransport.diagnostic`) |
| PRoot e W^X (targetSdk 37) | O Bun extrai e carrega uma `.so` do `TMPDIR`. O AndCode faz o mesmo com targetSdk 35/36 e loader do PRoot em `nativeLibraryDir`, como o Ren | **Hipótese** (risco menor); provar no aparelho |

## Claude Code removido

Decisão do dono do projeto, depois de pesquisa nas regras da Anthropic:

- Claude Code oficial no computador do próprio usuário: permitido, mas isso é fora do Ren.
- App de terceiros embutindo o Claude Code com login da assinatura do cliente: zona cinzenta, exige aprovação prévia da Anthropic. Não é seguro distribuir.
- Usar o token OAuth da assinatura fora do Claude Code: proibido.
- Claude Code apontado para modelos de outros provedores por gateway: não suportado pela Anthropic.

O que saiu (commit `refactor(programacao): remove o Claude Code…`):

- runner, gateway Anthropic e codec, bootstrap e instalador (`install-claude.sh`), chave "Claude Code" e consultores no painel, e testes ligados a eles;
- o Linux compartilhado não baixa nem exige mais o Claude Code: a preparação termina no smoke test, e a inspeção só lê a versão do Ubuntu e o número de atualizações.

O que ficou:

- transporte de processo e aprovações, em pacote neutro `data/ai/agent/`, usados pelo OpenCode;
- marcação de turno interrompido (`interruptedAgentMessage`), agora aplicada ao OpenCode;
- campos `programmingClaudeCode` e `programmingConsultants` no formato salvo, sempre falsos. Conversas antigas decodificam e caem no agente nativo (teste `ConversationEngineMigrationTest`, escrito, não executado).

Provado: o novo `inspect.py` rodou com `apt-get` simulado (com e sem `--updates`, e com falha do `apt-get`), e emitiu o registro esperado. Não provado: compilação e testes JVM (sem build nesta rodada).

Quem já tinha uma alpha anterior com o Claude Code instalado no Linux mantém o pacote lá até apagar o Linux; o Ren não o usa mais.

## Referências estudadas (MIT, só leitura, nenhum código copiado)

| Referência | Adotado | Rejeitado e por quê |
|---|---|---|
| yuga-hashimoto/and-code | `opencode acp` por stdio em vez de `serve` (sem porta, sem senha, processo só no turno); ambiente do processo limpo; configuração por `OPENCODE_CONFIG_CONTENT`; autoatualização, catálogo e LSP desligados | Alcance amplo (todos os arquivos, ADB, controle do aparelho, navegador do agente); chaves de provedor em `auth.json` dentro do Linux; troca para Alpine/musl (o Ren mantém o Ubuntu glibc) |
| mistqkw/cl0udly-mobile | Ideia de revisão de diff por arquivo, para depois | `opencode serve` com senha |
| Eslamasabry/opencode-mobile-next | — | Não estudado a fundo (cota) |
| scarif-labs/horus | Confirma a premissa: PRoot não é sandbox | Não estudado a fundo (cota) |
| anomalyco/opencode-mobile | — | Não clonado; é controle remoto, e o ACP cobre o protocolo |
