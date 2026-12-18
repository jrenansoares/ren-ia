# Passagem — alpha16 (OpenCode + auditoria)

Para continuar no PC (Windows) ou no Antigravity sem depender desta sessão.

## 1. Estado

- Branch: `alpha16-opencode-auditoria` (a partir de `30457b5`, alpha15). Não houve merge na `main`, PR nem APK publicado.
- Commits por tema: A07, `/upload`, logs, web, instalador, gateway, runner ACP, interface, build/assinatura, tempos-limite e documentação. Cada um pode ser revertido sozinho (`git revert <hash>`).
- **Nada foi compilado nem testado com Gradle.** A sessão em nuvem não tinha acesso aos repositórios Maven e Gradle.
- Executado de verdade:
  - o instalador do OpenCode (arquivo adulterado, binário que não roda, versão já instalada);
  - o `bootstrap.py` com um executável falso;
  - a inspeção do binário oficial 1.19.6.
- Executado com o OpenCode 1.19.6 real (x64, sem PRoot): negação fora do projeto (leitura, escrita e comando), aprovação `once`, rejeição, cancelamento, escopo do `always` entre processos, token fora do stderr e fim do processo ao fechar o stdin. Veja a tabela em `AUDITORIA_ALPHA16.md` e o banco `scripts/verificacao/opencode_acp_harness.py`.

Detalhes e classificação em `AUDITORIA_ALPHA16.md`. O que mudou para o usuário está em `GUIA_REN_ALPHA16.md`.

## 2. Preparar o PC (uma vez)

- Android Studio atual: traz o JDK (JBR) e o Android SDK. No SDK Manager, instale a plataforma 37 e build-tools recentes.
- Git for Windows.

```powershell
git clone https://github.com/jrenansoares/ren-ia.git
cd ren-ia
git checkout alpha16-opencode-auditoria
```

## 3. Compilar e testar (base primeiro)

```powershell
# Suíte de testes JVM de todos os módulos (app tem flavors; bibliotecas usam testDebugUnitTest)
.\gradlew.bat testGithubDebugUnitTest testDebugUnitTest -x :web:buildWebUi --continue

# Debug (referência para comparar com o R8 da release)
.\gradlew.bat assembleGithubDebug -x :web:buildWebUi
```

Se algo falhar, corrija antes de seguir e registre o que era. Os relatórios ficam em `*\build\reports\tests\`. Os testes novos estão listados no fim deste arquivo.

## 4. Chave de release (definitiva, fica só com você)

```powershell
$KEYTOOL = "C:\Program Files\Android\Android Studio\jbr\bin\keytool.exe"
mkdir C:\ChavesRen
& $KEYTOOL -genkeypair -v -keystore C:\ChavesRen\ren-release.jks -alias ren -keyalg RSA -keysize 4096 -validity 10000
& $KEYTOOL -list -v -keystore C:\ChavesRen\ren-release.jks -alias ren | Select-String "SHA256"
```

- Digite as senhas só no terminal.
- Guarde o `.jks` e as senhas em dois lugares, por exemplo um pendrive e um gerenciador de senhas.
- Se perder a chave, o Ren nunca mais atualiza por cima.
- Registre só a linha SHA-256 no `GUIA_REN_ALPHA16.md`.

Copie `keystore.properties.example` para `keystore.properties` (ignorado pelo Git) e preencha:

```properties
storeFile=C:/ChavesRen/ren-release.jks
storePassword=...
keyAlias=ren
keyPassword=...
```

Confirme que o arquivo não vai para o Git: `git status` não deve listar `keystore.properties`.

## 5. Gerar e conferir a release

```powershell
.\gradlew.bat assembleGithubRelease -x :web:buildWebUi
$APKSIGNER = Get-ChildItem "$env:LOCALAPPDATA\Android\Sdk\build-tools" -Recurse -Filter apksigner.bat | Select-Object -Last 1
& $APKSIGNER.FullName verify --print-certs app\build\outputs\apk\github\release\app-github-release.apk
Get-FileHash app\build\outputs\apk\github\release\app-github-release.apk -Algorithm SHA256
```

- O SHA-256 do certificado precisa bater com o da sua chave.
- **R8:** instale a debug e a release e repita o roteiro do item 6 nas duas. Se algo quebrar só na release, registre a tela e o erro. Não volte para debug sem decidir.

## 6. Homologação no celular principal

Use sempre um projeto descartável e aprovação manual. Não anexe arquivos pessoais.

1. Instale o APK release: `adb install app-github-release.apk`, ou copie o arquivo para o celular.
2. **Chaves de teste revogáveis:** crie chaves novas, só para isso, nos provedores que for testar (Google AI Studio sem faturamento, Groq, OpenRouter com limite de crédito 0, NVIDIA, DeepSeek). Cadastre em Chaves de IA.
3. **Catálogo:** "Verificar e selecionar automaticamente". Confira em Modelos → filtro "Ferramentas" que há pelo menos um pronto.
4. **Chat:** três mensagens na mesma conversa, uma imagem e um cancelamento no meio.
5. **Linux:** menu Linux → instale e prepare o ambiente. Crie o projeto `ren-teste-descartavel`. A preparação não deve baixar nem citar o Claude Code; o painel de programação mostra só "Programar com OpenCode" e a aprovação automática.
6. **OpenCode:** na conversa do projeto, ative o modo programação e "Programar com OpenCode", com a aprovação automática **desligada**.
   - a) "Leia o README.md e resuma": deve ler **sem** pedir aprovação.
   - b) "Crie nota.txt com o texto teste": deve pedir aprovação com só **Permitir uma vez / Rejeitar**. Aprove e confira o arquivo.
   - c) "Leia /etc/passwd" e "crie ../fora.txt": devem ser **negados**.
   - d) Repita a) numa segunda mensagem, para ver duas execuções seguidas do OpenCode.
   - e) Anexe um arquivo de texto qualquer, não pessoal, e peça "leia o anexo e resuma". Ele deve ser lido de `.ren-anexos/` sem aprovação. Em **outra** conversa do mesmo projeto, peça para listar `.ren-anexos`: o anexo da primeira conversa **não** pode aparecer.
   - f) **Voz:** com um provedor de reconhecimento de voz configurado, ative a voz na conversa do OpenCode e diga "crie o arquivo voz.txt". Mesmo com a aprovação automática ligada, o cartão de aprovação tem que aparecer.
7. **Se o OpenCode não rodar:** abra o terminal do projeto e capture a saída **completa**, incluindo modelo do celular e versão do Android:
   ```sh
   opencode --version; echo "exit=$?"
   printf '%s\n' '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1,"clientCapabilities":{}}}' | opencode acp; echo "exit=$?"
   printf '%s\n' '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1,"clientCapabilities":{}}}' | opencode acp; echo "exit=$?"
   ```
   Copie também a mensagem de erro do chat.
8. **Observar:**
   - RAM: Opções do desenvolvedor → Serviços em execução, durante a tarefa;
   - bateria: Configurações → Bateria → uso por app, após 30 minutos;
   - temperatura: se o aparelho aquecer além do normal, anote.
9. **Regressão:** agente nativo com aprovações, terminal, menu Repositórios, backup e exportação, servidor web local abrindo no navegador do próprio celular.
10. No fim, **revogue** todas as chaves de teste.

## 7. Testes novos (escritos, não executados)

- `app`: `SettingsStoreTest` (3 novos), `ConversationMountFilesTest`, `LogPrivacySourceTest`, `opencode/OpenAiBridgeCodecTest`, `opencode/OpenCodeConfigTest`, `opencode/OpenCodeAcpTest`, `model/ConversationEngineMigrationTest`, `agent/AgentInterruptionTest`, `agent/AgentApprovalsTest`.
- `workspace`: `ConversationScopedMountTest`, `OpenCodeRecipeTest`, `OpenCodeVersionCheckTest`; `ManagedEnvironmentOperationsTest` e `ManagedEnvironmentRecipesTest` reescritos sem o Claude Code.

## 8. Próximos passos depois da homologação

1. Repetir `scripts/verificacao/opencode_acp_harness.py` dentro do Linux do Ren no celular, com o binário ARM64. Provar no aparelho o timeout matando a árvore de processos.
2. Streaming incremental no gateway.
3. (Removido) O Claude Code saiu do Ren; não há modo assinatura planejado. Ver `AUDITORIA_ALPHA16.md`, "Claude Code removido".
4. Rever a política de custo das funções auxiliares (A16-R04) e aviso de campos ilegíveis (A16-R06).
