# Ren alpha16

APK `0.1.0-alpha16-ren`, código 16, ARM64, variante **release**. É uma instalação nova: a chave de assinatura é nova e definitiva, e o pacote da release (`br.com.projetoia.app`) é diferente do pacote de depuração das alphas anteriores (`br.com.projetoia.app.debug`).

> **Situação:** código escrito sem compilação. Veja `AUDITORIA_ALPHA16.md` e `PASSAGEM_ALPHA16.md`. Não distribua antes de compilar, rodar a suíte e homologar no aparelho.

## O que mudou

- **OpenCode como motor de programação dos modelos gratuitos.**
  - Painel de programação → "Programar com OpenCode".
  - No primeiro uso, o app baixa o OpenCode **1.19.6** do registro npm oficial (cerca de 78 MB), confere o SHA-512 e instala em `/opt/opencode/1.19.6` no Linux compartilhado.
  - O OpenCode fala com o app por ACP (stdin/stdout). Não abre porta.
  - O OpenCode usa um gateway local do app. As chaves continuam no Keystore, e o roteamento e a política de custo continuam no app.
  - Só entram os modelos aprovados que passaram na verificação de chamada de ferramenta. OpenRouter só nas rotas gratuitas confirmadas.
  - Leitura de arquivos do projeto não pede aprovação. Cada edição e cada comando pede, com só "permitir uma vez" ou "rejeitar". Fora do projeto e rede (webfetch/websearch) são negados.
- **Anexos no OpenCode:** os anexos da conversa são copiados para `.ren-anexos/` dentro do projeto (fora do Git do projeto), porque o OpenCode não lê nada fora dele. O original nunca é alterado. Arquivos acima de 100 MB ficam de fora, com aviso ao modelo.
- **Voz no modo programação com OpenCode.** Nesse caso, edições e comandos pedidos por voz **sempre** esperam o toque em "Permitir uma vez", mesmo com a aprovação automática ligada. A voz continua desligada no agente nativo em projetos.
- **Claude Code removido.** O Ren não instala nem usa mais o Claude Code: o Linux compartilhado só baixa Ubuntu e ferramentas, e o OpenCode é o único motor externo. Conversas antigas que usavam Claude Code abrem normalmente e passam a usar o agente próprio do app. Motivo: o Claude Code só pode ser usado como a própria Anthropic distribui; embutir no app com login de assinatura de cliente não é permitido sem aprovação, e usar o Claude Code com modelos de outros provedores não é suportado.
- **Privacidade e robustez:**
  - `/upload` e `/tool_outputs` mostram só os arquivos da conversa em execução;
  - configurações ilegíveis não fecham mais o app (A07);
  - logs sem texto de OCR, corpos de erro ou payloads;
  - API web local sem CORS aberto.

## Atualização do OpenCode

A versão fica fixada em `ManagedEnvironment.OPENCODE_VERSION` e `install-opencode.sh`, com a integridade SHA-512 do npm. Para trocar de versão, os passos são:

1. Mudar versão e integridade nos dois lugares, num commit próprio.
2. Conferir no `@opencode-ai/sdk` da nova versão os tipos de `ProviderConfig`, `PermissionConfig` e as mensagens ACP.
3. Rodar os testes e homologar no aparelho.

Nunca trocar em silêncio. A versão anterior continua em `/opt/opencode/<versão>` até ser removida.

**Por que 1.19.6 e não a linha 2.x:** a 1.19.6 publica no `@opencode-ai/sdk` os tipos exatos usados aqui: configuração de provedor e permissões, eventos e ACP. Conferi tudo isso no próprio binário. Na 2.x, o esquema de configuração mudou (`providers`/`package`/`permissions`) e a documentação do servidor estava incompleta. Migrar para 2.x é uma tarefa separada, com seus próprios testes.
