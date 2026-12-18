## Versão atual

Ren alpha16 (`0.1.0-alpha16-ren`, código 16), em desenvolvimento na branch `alpha16-opencode-auditoria`. **Ainda não compilada nem homologada.** Veja [GUIA_REN_ALPHA16.md](GUIA_REN_ALPHA16.md), [AUDITORIA_ALPHA16.md](AUDITORIA_ALPHA16.md) e [PASSAGEM_ALPHA16.md](PASSAGEM_ALPHA16.md). A última versão compilada é a alpha15 ([GUIA_REN_ALPHA15.md](GUIA_REN_ALPHA15.md), [BUILD_VALIDATION.json](BUILD_VALIDATION.json)).

# Ren

Aplicativo Android de conversas com provedores de IA, projetos locais, terminal e ferramentas de programação. O código-fonte e o estado conhecido estão descritos em [README_PROJETO_IA.md](README_PROJETO_IA.md), em português.


## Principais recursos

- Chat com provedores configurados pelo usuário e seleção de modelo por conversa.
- Teste individual de modelos e contingência automática opcional entre modelos aprovados.
- Projetos Android com ambiente Linux compartilhado e menu para instalar e localizar repositórios Git.
- Ferramentas de arquivos e terminal sujeitas às aprovações da conversa.
- Programação com OpenCode 1.19.6 (alpha16) usando só modelos gratuitos aprovados, por um gateway local do app; chaves no Keystore.

## Compilar

```bash
./gradlew assembleGithubDebug -x :web:buildWebUi     # depuração
./gradlew assembleGithubRelease -x :web:buildWebUi   # distribuição (alpha16+, exige keystore.properties)
```

A compilação depende da versão de Gradle declarada no wrapper e de um Android SDK compatível. Execute e valide a instalação em aparelho antes de distribuir qualquer APK.

## Licença

Consulte `LICENSE` e os avisos dos componentes. Código incorporado de terceiros permanece sujeito às respectivas licenças; a marca e as alterações próprias não removem esses termos.
