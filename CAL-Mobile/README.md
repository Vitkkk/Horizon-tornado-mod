# CAL Mobile 0.1.1 alpha

App Android nativo (Kotlin + Jetpack Compose + C++/JNI) que roda modelos de linguagem **no próprio
celular**, sem servidor e sem internet. Inferência do CAL 0.5 feita pelo **llama.cpp** (commit fixado
`6d8a8886fa44a4a404c58ace93052ea680193981`, em `third_party/llama.cpp`), com a ponte JNI baseada no
exemplo oficial `examples/llama.android`.

| Modelo | Estado nesta versão |
|---|---|
| **CAL 0.5** | Qwen3‑1.7B‑Base + adaptador QLoRA fundido → GGUF Q4_K_M → llama.cpp. Carregamento, tokenizador, streaming, histórico, parar e descarregar reais. **O GGUF não vem no APK**: é gerado com `tools/export_cal05` e importado no app. |
| **CAL BORN 0.1** | O HTML original (motor JavaScript que lê os mesmos pesos do `.catrobat`) numa WebView isolada, sem rede. Experimental. |
| **CAL 1.0** | Aparece no seletor como "Em desenvolvimento" e fica desativado. Nenhuma resposta é simulada em nome dele. |
| CAL Cosmo | Fora desta versão; a interface `CALModelBackend` já prevê novos backends e capacidades (imagem/áudio). |

> **Importante:** o adaptador real do CAL 0.5 ainda não foi fornecido (só o notebook de treino).
> Todo o pipeline foi validado com o Qwen3‑1.7B‑Base real e um **adaptador aleatório de teste**,
> claramente identificado como "não é o CAL 0.5". Veja `docs/TEST_REPORT.md`.

Capturas da interface real (renderizadas no Robolectric, com resposta gerada de verdade pelo motor):
`docs/screenshots/`. Relatório de testes: `docs/TEST_REPORT.md`.

## Instalar

1. Baixe `dist/CAL-Mobile-0.1.1-alpha-debug.apk` (arm64‑v8a, Android 10+; assinado com a chave de debug;
   SHA‑256 em `dist/CAL-Mobile-0.1.1-alpha-debug.apk.sha256`).
2. No celular, permita "instalar apps desconhecidos" para o navegador/gerenciador de arquivos e abra o APK.
3. O app **não pede nenhuma permissão** (nem internet).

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

Se o Maven Central limitar downloads do Robolectric, defina `ROBOLECTRIC_REPO_URL` para um espelho.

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

* Sem permissão `INTERNET`; inferência e WebView 100% locais. Sem telemetria.
* Sem acesso amplo ao armazenamento: arquivos entram só pelo seletor do sistema (SAF).
* Dados no armazenamento privado; `allowBackup=false` e regras que excluem tudo do backup/transferência.
* WebView do BORN: só arquivos do próprio APK (`WebViewAssetLoader`), sem acesso a arquivos/conteúdo,
  sem ponte JavaScript, qualquer outra URL recebe 403 e navegação externa é bloqueada.
* Texto do usuário não consegue injetar tokens de controle do template (`<|im_start|>` etc.).
* Chamadas nativas em uma única thread; erros do llama.cpp viram mensagens, não crashes.

## Limitações conhecidas (0.1 alpha)

* Não foi instalado nem executado em um aparelho/emulador real neste ambiente (ver relatório).
* O CAL 0.5 de verdade depende do adaptador treinado, ainda não entregue.
* Só CPU (sem GPU/NPU nesta versão). Sem serviço em primeiro plano: gerações longas com o app em
  segundo plano podem ser interrompidas pelo Android (ficam marcadas como "incompletas").
* Uso de tokens do BORN não entra no CAL Usage. Imagem e áudio: só a infraestrutura.
* APK de debug grande (~69 MB) por não usar R8; a maior parte é a biblioteca de ícones.
