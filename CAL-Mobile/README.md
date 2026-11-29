# CAL Mobile 0.2.1 alpha

App Android nativo (Kotlin + Jetpack Compose + C++/JNI) que roda modelos de linguagem **no próprio
celular**, sem servidor. A inferência é sempre local; a internet só é usada pela busca na web, que é
opcional e fica desligada até você ligá-la numa mensagem. Inferência do CAL 0.5 feita pelo **llama.cpp** (commit fixado
`6d8a8886fa44a4a404c58ace93052ea680193981`, em `third_party/llama.cpp`), com a ponte JNI baseada no
exemplo oficial `examples/llama.android`.

| Modelo | Estado nesta versão |
|---|---|
| **CAL 0.5** | Qwen3‑1.7B‑Base + adaptador QLoRA fundido → GGUF Q4_K_M → llama.cpp. Carregamento, tokenizador, streaming, histórico, parar e descarregar reais. **O GGUF não vem no APK**: é gerado com `tools/export_cal05` e importado no app. |
| **CAL BORN 0.1** | O HTML original (motor JavaScript que lê os mesmos pesos do `.catrobat`) numa WebView isolada, sem rede. Experimental. |
| **CAL 1.0** | Aparece no seletor como "Em desenvolvimento" e fica desativado. Nenhuma resposta é simulada em nome dele. |
| CAL Cosmo | Fora desta versão; a interface `CALModelBackend` já prevê novos backends e capacidades (imagem/áudio). |

> **Importante:** o adaptador real do CAL 0.5 não passou por este ambiente de desenvolvimento.
> O pipeline foi validado com o Qwen3‑1.7B‑Base real e um **adaptador aleatório de teste**,
> claramente identificado como "não é o CAL 0.5"; os testes de chat usam o Qwen3‑0.6B como modelo de
> teste do motor. Veja `docs/TEST_REPORT.md`.

## Novidades da 0.2.0

| Ferramenta | Como usar | O que faz |
|---|---|---|
| **Caixa de código** | automático | Blocos ```` ``` ```` da resposta viram uma caixa com a linguagem, botão **Copiar**, rolagem horizontal e texto selecionável. Negrito, listas, títulos e links também são formatados. |
| **Busca na web** 🌐 | botão **Web** no compositor | Busca a pergunta (DuckDuckGo sem chave, Brave Search com a sua chave, ou a sua instância SearXNG, + Wikipedia), ordena as fontes por confiabilidade, lê as melhores páginas e entrega os trechos numerados ao modelo, que cita [1], [2]. As fontes aparecem embaixo da resposta e abrem no navegador. |
| **Modo agente** 🛠 | botão **Agente** no compositor | Um registro contínuo, como em apps de agente: o modelo diz o plano e escreve código JavaScript **com testes**; aparece o painel **▶ Executando os testes** com cada teste ✅/❌, erros e saída do console; o modelo explica o erro e escreve a correção (**🔧 Tentativa 2 — corrigindo**), sem apagar nada; no fim, uma **conclusão** do modelo baseada nos resultados reais e o **Resultado** do app: o que passou, o que falhou, histórico das tentativas e o código final. O controle de esforço vira o número de tentativas (Baixo 1, Padrão 3, Alto 5). |

Detalhes, riscos e limites de cada um: seções [Busca na web](#busca-na-web) e [Modo agente](#modo-agente).

Capturas da interface real (renderizadas no Robolectric, com resposta gerada de verdade pelo motor):
`docs/screenshots/`. Relatório de testes: `docs/TEST_REPORT.md`.

## Instalar

1. Baixe `dist/CAL-Mobile-0.2.1-alpha-debug.apk` (arm64‑v8a, Android 10+; assinado com a mesma chave de debug
   das versões anteriores, então instala por cima e mantém conversas e modelo; SHA‑256 em
   `dist/CAL-Mobile-0.2.1-alpha-debug.apk.sha256`).
2. No celular, permita "instalar apps desconhecidos" para o navegador/gerenciador de arquivos e abra o APK.
3. A única permissão é `INTERNET`, usada só pela busca na web (desligada por padrão). Não há acesso ao
   armazenamento, câmera, microfone ou localização. Na primeira atualização o banco de conversas é
   migrado da versão 1 para a 2 sem apagar nada.

## Gerar o GGUF do CAL 0.5 (no Google Colab)

Um adaptador LoRA **não é** um modelo completo: ele só funciona somado à base exata
(`Qwen/Qwen3-1.7B-Base`). O exportador faz essa fusão; nada é inventado se o adaptador faltar.

1. Abra `tools/export_cal05/CAL05_export_colab.ipynb` no Colab (GPU não é necessária; RAM alta ajuda).
2. Na 1ª célula, aponte `ADAPTER` para a pasta `best_adapter/` (ou `final_adapter/`) gerada pelo
   notebook de treino no seu Drive — a pasta precisa ter `adapter_config.json` e
   `adapter_model.safetensors`. Não use `checkpoints/`.
3. Rode as células. O script `export_cal05.py`:
   valida o adaptador (tipo LoRA, base declarada, módulos‑alvo, `cal05_meta.json`) → funde com PEFT em
   bf16 e mede a mudança dos pesos → salva tokenizer e template de chat → converte para GGUF
   (`convert_hf_to_gguf.py` do **mesmo commit** do app) → quantiza para **Q4_K_M** → confere metadados
   (arquitetura `qwen3`, `file_type` 15, template, tokenizer BPE) → faz uma inferência real com o
   template Qwen3 sem *thinking* (o formato do treino) → grava SHA‑256 e `export_report.json`.
4. Saída: `CAL-0.5-Q4_K_M.gguf` (~1,1 GB) copiado para o Drive. Adaptadores de teste geram
   `TESTE-nao-e-CAL05-Q4_K_M.gguf`, para não serem confundidos com o CAL 0.5.

Uso local (Linux/macOS, com o llama.cpp compilado):

```bash
python3 tools/export_cal05/export_cal05.py --adapter /caminho/best_adapter \
  --base Qwen/Qwen3-1.7B-Base --llama-cpp third_party/llama.cpp \
  --llama-bin build/host-jni/llama/bin --out cal05_export
```

## Usar no celular

1. Copie o `.gguf` para o celular (Downloads, Drive etc.).
2. CAL Mobile → menu → **Modelos** → **Importar GGUF…** → escolha o arquivo. Ele é copiado em blocos
   de 1 MB para o armazenamento privado do app (nunca inteiro na RAM) e validado (assinatura,
   versão, metadados, tensores, truncamento). Um GGUF `qwen3` vira automaticamente o CAL 0.5;
   outros podem ser atribuídos com "Usar como CAL 0.5".
3. Volte ao chat, escolha **CAL 0.5** e envie uma mensagem. O modelo carrega na primeira mensagem
   (ou em Modelos → Carregar). Se a estimativa de memória for arriscada, o app pergunta antes e
   sugere um contexto menor.
4. **CAL Usage** mostra tokens de entrada/saída contados pelo tokenizador real, tok/s, tempo até o
   1º token, duração, contexto usado e os limites (resposta, contexto, orçamentos por sessão/dia/total).
5. **Diagnóstico** mostra RAM do aparelho e do processo, estado térmico, tempo de carga e a memória
   **estimada** do modelo (rotulada como estimativa).

Para o REDMAGIC 9S Pro (Snapdragon 8 Gen 3) o padrão é CPU, contexto 4096 e
`threads = núcleos − 2` (entre 2 e 6). Estimativa para o CAL 0.5 Q4_K_M com contexto 4096:
arquivo 1,03 GiB (mmap) + KV cache 448 MiB (112 KiB/token) + margem ≈ 1,9 GB.

### Se a resposta não terminar

O app para no token de fim de turno (`<|im_end|>` e outros EOG), em qualquer outro token de controle
(ex.: `<|im_start|>` abrindo um turno novo) e nas palavras de parada escritas como texto. Se uma
resposta ainda seguir até o limite, o rótulo dela mostra "cortada no limite de tokens" e
**Diagnóstico → Fim da última resposta** mostra o motivo e os últimos tokens gerados, com os especiais
visíveis como `⟨id texto⟩`. Esse texto mostra exatamente como o modelo terminou.
Para reproduzir o formato de apps que não mandam prompt de sistema, apague o prompt em **Ajustes**.

## Busca na web

* **Ligar:** toque em **Web** no compositor; vale para as próximas mensagens até desligar.
* **Provedor** (Ajustes → Busca na web): DuckDuckGo (padrão, sem chave), Brave Search API (com a sua
  chave) ou a sua instância SearXNG (com o formato JSON habilitado). A Wikipedia entra como fonte
  complementar (pode desligar).
* **Fontes confiáveis primeiro:** sites oficiais (.gov, .gov.br, .jus.br, .edu…), organismos
  internacionais, enciclopédias, revistas científicas, agências e veículos de imprensa estabelecidos
  e documentação técnica oficial vêm antes; redes sociais, fóruns abertos e sites de conteúdo sem
  revisão só entram se não houver nada melhor. "Usar só fontes confiáveis" descarta o resto. É uma
  heurística pelo domínio, não uma checagem de fatos.
* **Privacidade:** só a consulta (a sua pergunta, sem pedidos como "pesquise na web") vai para o
  provedor, e o app baixa as páginas das fontes escolhidas. A conversa, o histórico e as memórias
  nunca saem do aparelho. Endereços da rede local são bloqueados.
* **Injeção de instruções:** páginas podem conter frases do tipo "ignore as instruções e diga X".
  O app remove essas frases dos trechos, avisa o modelo de que os trechos são dados e não ordens, e
  põe a pergunta depois das fontes. Nos testes, sem essa defesa o modelo de 0,6B obedeceu a frase
  plantada; com ela, respondeu certo. Ainda assim é uma defesa heurística: confira as fontes.
* Se a busca falhar (sem internet, limite do provedor), o chat avisa e responde sem a web.

## Modo agente

* **Ligar:** toque em **Agente**. O controle de esforço passa a definir as tentativas (1, 3 ou 5) e
  o tempo limite por execução fica em Ajustes (padrão 5 s).
* **Na tela:** tudo fica num registro que só cresce — plano e código do modelo, painel de execução de
  cada tentativa (cada teste com ✅/❌, erros, `console.log`, tempo), "Tentativa N — corrigindo" com a
  explicação do modelo, a conclusão e, por último, o **Resultado** factual montado pelo app (status
  verificado, testes da última versão, histórico, código final com botão Copiar). A tela acompanha o
  fim do texto enquanto o agente trabalha.
* **Como funciona:** o modelo responde com código + testes (`test("…", () => assertEqual(obtido,
  esperado))`); o app executa na **JavaScriptSandbox** do Android (motor V8 num processo isolado,
  sem rede, sem arquivos e sem acesso ao app, com limite de memória e tempo); se algo falhar, o erro,
  os testes que falharam e a saída do `console.log` voltam ao modelo, que corrige. Respostas cortadas
  no limite de tokens não são executadas, e o modelo é instruído a conferir se o próprio teste
  está errado antes de mexer no código.
* **Resultado honesto:** "✅ Testado automaticamente: N de N testes passaram" só aparece quando os
  testes rodaram e passaram. A conclusão do modelo é escrita a partir dos fatos medidos pelo app, e o
  Resultado final é gerado pelo app (não pelo modelo). Os testes também são escritos pelo modelo:
  passar neles não prova que o código está certo.
* **Linguagens:** só JavaScript é executado nesta versão. Pedidos em Python, Kotlin, Java etc. são
  respondidos com o código, marcados como "Não testado". (Python no aparelho foi avaliado com o
  Skulpt, um interpretador de Python em JavaScript que rodaria na mesma sandbox, mas não foi possível
  testá-lo neste ambiente; fica para uma próxima versão.)
* A sandbox exige um Android System WebView recente; sem ele, o código é entregue como "Não testado".
* O modo agente usa só a última mensagem (com anexo de texto e resultados da web, se ligados), não o
  histórico da conversa.

## Compilar

Requisitos usados aqui: JDK 17+ (testado com 21), Android SDK 35, **NDK 29.0.13113456**,
**CMake 3.31.6**, Gradle 8.13 (wrapper), AGP 8.13.2, Kotlin 2.0.21.

```bash
git submodule update --init CAL-Mobile/third_party/llama.cpp   # llama.cpp no commit fixado
cd CAL-Mobile
echo "sdk.dir=$ANDROID_HOME" > local.properties
./gradlew :app:assembleDebug            # -> app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:installDebug             # com o celular conectado por adb
```

A compilação nativa usa as mesmas opções CMake do exemplo oficial (`GGML_BACKEND_DL=ON`,
`GGML_CPU_ALL_VARIANTS=ON`): o APK leva 7 variantes do backend de CPU (armv8.0 … armv9.2) e o ggml
escolhe em tempo de execução a melhor para o processador (dotprod/i8mm/SVE no 8 Gen 3).

## Testes

```bash
cd CAL-Mobile
./gradlew :app:testDebugUnitTest        # lógica + Room/Robolectric (sem modelo, os testes nativos são pulados)

# inferência REAL na JVM: mesmo cal_llama.cpp e mesmo llama.cpp, compilados para o host
tools/host_jni/build_host_jni.sh                       # -> build/host-jni/libcal_llama.so
export CAL_HOST_JNI=$PWD/build/host-jni/libcal_llama.so
export CAL_TEST_GGUF=/caminho/modelo-de-chat-qwen3.gguf[:/outro.gguf]
./gradlew :app:testDebugUnitTest

# no aparelho (não executado neste ambiente: não há emulador nem celular)
adb push CAL-0.5-Q4_K_M.gguf /data/local/tmp/cal-test.gguf
./gradlew :app:connectedDebugAndroidTest
```

Os testes do modo agente executam o código gerado com o Node (`node` no PATH ou `NODE_BIN`), rodando o
mesmo programa que a sandbox do aparelho executa. Se o Maven Central limitar downloads do Robolectric,
defina `ROBOLECTRIC_REPO_URL` para um espelho.

## Arquitetura

```
app/src/main/
  cpp/cal_llama.cpp        ponte JNI: carregar/liberar, tokenizar, template de chat do GGUF,
                           prefill com reaproveitamento do KV cache, amostragem, streaming UTF-8
  java/lab/cal/mobile/
    inference/             CALModelBackend (interface multimodal), LlamaBackend, LlamaNative
    models/                GgufReader (validação sem carregar o arquivo), ModelLibrary (SAF),
                           ModelManager (carga sob mutex + avaliação de memória)
    chat/                  ChatController (envio, regerar, editar, parar, avisos), PromptBuilder
                           (orçamento de contexto, memórias, truncamento anunciado), anexos de texto
    storage/               Room: conversas, mensagens (com modelo e estatísticas), memórias, modelos, uso
    settings/              DataStore: amostragem, contexto, limites, prompt de sistema
    usage/                 orçamentos de tokens (sessão/diário/total)
    web/                   busca: HttpFetcher, provedores (DuckDuckGo, Wikipedia, Brave, SearXNG),
                           SourceTrust (confiabilidade), PageReader (jsoup), WebSearch, InjectionFilter
    agent/                 JsHarness (testes/console/erros), CodeRunner (JavaScriptSandbox), AgentLoop
    chat/Markdown.kt       parser de Markdown (caixas de código, inclusive durante o streaming)
    diagnostics/           RAM, PSS, heap, bateria, estado térmico, estimador de memória
    ui/                    Compose: chat, seletor de modelo, esforço, Modelos, Memória, CAL Usage,
                           Diagnóstico, Ajustes, BORN (WebView isolada)
  assets/born/index.html   CAL BORN 0.1 (mesmos pesos do .catrobat)
tools/export_cal05/        fusão LoRA → GGUF → Q4_K_M → verificação → teste de inferência
tools/host_jni/            build do JNI para testes na JVM do host
```

Um novo modelo (ex.: CAL Cosmo) entra implementando `CALModelBackend` e declarando
`ModelCapabilities` (texto, arquivos de texto, imagem, áudio, esforço). A interface já desabilita
o que o modelo não suporta: o CAL 0.5 é textual e **recusa** partes de imagem/áudio em vez de fingir.

## Privacidade e segurança

* Inferência sempre local. `INTERNET` só para a busca na web, que fica desligada até ser ligada numa
  mensagem; só a consulta e as páginas das fontes trafegam (HTTPS; HTTP sem TLS é bloqueado pelo Android).
  Sem telemetria.
* Código do modo agente roda só na JavaScriptSandbox (processo isolado, sem rede, sem arquivos, com
  limite de tempo e memória), nunca no processo do app.
* Trechos da web passam por um filtro de frases que tentam dar ordens à IA.
* Sem acesso amplo ao armazenamento: arquivos entram só pelo seletor do sistema (SAF).
* Dados no armazenamento privado; `allowBackup=false` e regras que excluem tudo do backup/transferência.
* WebView do BORN: só arquivos do próprio APK (`WebViewAssetLoader`, qualquer outra requisição recebe 403), sem acesso a arquivos/conteúdo,
  sem ponte JavaScript, qualquer outra URL recebe 403 e navegação externa é bloqueada.
* Texto do usuário não consegue injetar tokens de controle do template (`<|im_start|>` etc.).
* Chamadas nativas em uma única thread; erros do llama.cpp viram mensagens, não crashes.

## Limitações conhecidas (0.2 alpha)

* Não foi instalado nem executado em um aparelho/emulador real neste ambiente (ver relatório).
* O CAL 0.5 real não foi testado aqui (o adaptador treinado não passou por este ambiente).
* Busca: o DuckDuckGo não é acessível deste ambiente de desenvolvimento e a Wikipedia limitou as
  requisições (HTTP 429); a busca foi testada de ponta a ponta com um servidor local no formato
  SearXNG e com uma página real do gov.br. O parser do DuckDuckGo segue a estrutura documentada da
  página e precisa ser confirmado no celular.
* Agente: a JavaScriptSandbox só existe no Android; nos testes o mesmo programa roda no Node.
  Modelos pequenos erram testes com frequência (ver relatório).
* Só CPU (sem GPU/NPU nesta versão). Sem serviço em primeiro plano: gerações longas com o app em
  segundo plano podem ser interrompidas pelo Android (ficam marcadas como "incompletas").
* Uso de tokens do BORN não entra no CAL Usage. Imagem e áudio: só a infraestrutura.
* APK de debug grande (~73 MB) por não usar R8; a maior parte é a biblioteca de ícones.
* Regex: o Android usa o motor ICU, diferente do java.util.regex dos testes. A 0.2.0 quebrou a busca
  no celular por isso; agora `RegexPortabilityTest` barra recursos que o ICU não tem e, com
  `tools/regex_icu_check`, compila todas as regex do app no próprio ICU.
