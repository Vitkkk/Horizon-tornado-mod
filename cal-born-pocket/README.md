# CAL Born — Pocket Edition 0.1

Modelo de linguagem neural **autorregressivo** (Transformer decoder-only, estilo GPT) cuja
**inferência roda inteiramente dentro do Pocket Code (Catrobat)**: só blocos, variáveis,
listas e fórmulas nativas. Sem WebView, JavaScript, Python, servidor ou API externa —
funciona offline. O treinamento foi feito em PyTorch e os pesos foram incorporados ao projeto.

| | |
|---|---|
| Arquivo para importar | [`dist/CAL-Born-Pocket-0.1.catrobat`](dist/CAL-Born-Pocket-0.1.catrobat) (≈ 309 KB) |
| Parâmetros treináveis | **33.728** |
| Arquitetura | 2 camadas · d_model 32 · 2 cabeças (d_head 16) · FFN 64 (GELU) · contexto 64 · vocabulário 256 (BPE) |
| Pesos no projeto | 83.456 caracteres de dígitos (2 por peso, 99 níveis por linha) em 11 variáveis |
| Validação | perda 0,3853 (modelo implantado = PyTorch com quantização simulada: 0,3853) |
| Teste no interpretador oficial | projeto carregado e executado pelo **código oficial do Catroid** na JVM; geração gulosa **idêntica token a token** à referência Python (ver [TEST_REPORT.md](TEST_REPORT.md)) |

> **Limitação declarada:** não havia celular nem emulador Android disponível (o contêiner não tem
> KVM). O projeto **não foi aberto no app Pocket Code em um aparelho**. Ele foi carregado e
> executado com o código-fonte oficial do Catroid (mesmo `ProjectManager.loadProject`,
> mesmo XStream, mesmas classes de blocos/fórmulas/ações) rodando na JVM, sem a parte gráfica.
> Velocidade em celular é **estimativa** (seção "Desempenho").

## Versão web (rápida, abre no celular)

`dist/CAL-Born-Pocket-0.1-web.html` — um único arquivo HTML (110 KB, funciona offline):
copie para o celular e abra no navegador. É o **mesmo modelo, com os mesmos textos de pesos do
`.catrobat` e as mesmas contas** (`web/cal_engine.js`, porta de `deploy_reference.py`), só que em
JavaScript: ~0,2 ms por token (milhares de tokens/s) em vez de ~1 token/s no Pocket Code.
Conferido no Node contra a referência: tokenização e geração gulosa idênticas em 38/38 prompts e
códigos da projeção final idênticos em 1.564 posições (`tests/test_web_engine.py`).

Extras para testar o modelo: toque em qualquer token da resposta para ver as 8 (ou até 20)
alternativas com a probabilidade do modelo e a chance no sorteio; a mensagem do usuário aparece
quebrada nos tokens que o modelo leu; sliders de temperatura, top-k e tamanho; contexto contínuo
ou isolado. Gerar de novo: `python3 build_web.py`.

---

## Como usar no Pocket Code

1. Copie `CAL-Born-Pocket-0.1.catrobat` para o celular e abra-o com o Pocket Code
   (pelo gerenciador de arquivos, "Abrir com → Pocket Code", ou pela importação de projeto do app).
2. Toque em ▶ (executar). A linha de status mostra **"carregando pesos 1/11…"** até
   **"modelo carregado"** (indicador de carregamento).
3. Toque na **caixa de texto** e digite a mensagem (teclado do próprio Pocket Code).
4. Toque em **Gerar**. A resposta aparece **token a token** no painel (lilás); suas mensagens em branco.
5. **Parar** interrompe a geração; **Limpar** apaga o contexto (KV cache) e o chat.
6. **temp − / +** ajusta a temperatura (0,0–1,5; 0 = guloso). **máx − / +** ajusta o tamanho
   máximo da resposta (4–48 tokens). Top-k = 8.
7. A barra superior mostra **tok/s**; o rodapé do painel mostra **33.728 parâmetros** e o uso do contexto (`T/64`).

O texto é normalizado para minúsculas (o vocabulário do modelo é minúsculo); caracteres fora do
alfabeto (emoji etc.) são descartados.

## Estrutura do repositório

```
cal-born-pocket/
├── dist/CAL-Born-Pocket-0.1.catrobat     ← projeto Pocket Code pronto para importar
├── dist/CAL-Born-Pocket-0.1-web.html     ← versão web (HTML único, offline, mesmo modelo)
├── dist/CAL-Born-Pocket-0.1-projeto-completo.zip
├── build_web.py / web/     ← motor JavaScript + interface da versão web
├── train.py                ← treinamento (PyTorch): tokenizer + Transformer + QAT
├── export_weights.py       ← dobra LayerNorm, quantiza, gera os textos de pesos
├── build_catrobat.py       ← gera o projeto .catrobat (motor de inferência + interface)
├── catrobat_core.py        ← modelo de projeto Catrobat + serializador XML no formato XStream
├── make_assets.py          ← imagens da interface (preto, roxo, lilás)
├── deploy_reference.py     ← referência numérica do modelo implantado (mesmas operações dos blocos)
├── tokenizer.json          ← vocabulário BPE (256) + merges
├── data/                   ← gerador do dataset, dataset de treino/validação, prompts inéditos
├── model/final/            ← checkpoint.pt, config.json, train_log.json, tokenizer.json
├── model/export/           ← weights_catrobat.json, weights_float.npz, weights_deployed.npz, export_report.json
├── tests/                  ← testes (Python + JUnit no código oficial do Catroid) e resultados
├── docs/                   ← prévia do layout, notas de arquitetura
└── TEST_REPORT.md          ← relatório de testes com os números medidos
```

## Reproduzir

```bash
pip install torch numpy pillow
python3 data/make_dataset.py                       # dataset (semente fixa)
python3 train.py --out model/final --act gelu --cla 1 --ff 64 --steps 24000 --qat-frac 0.25
python3 export_weights.py                          # -> model/export/weights_catrobat.json
python3 build_catrobat.py                          # -> dist/CAL-Born-Pocket-0.1.catrobat
python3 tests/test_deploy_vs_float.py              # modelo implantado x PyTorch
CATROID=<checkout do Catroid> python3 tests/test_catrobat_package.py
python3 tests/test_kernels.py
CATROID=<checkout> ANDROID_HOME=<sdk> tests/run_catroid_jvm.sh <dir> <prompts.txt> 32
python3 tests/compare_jvm_vs_reference.py <dir>/jvm_results.json 32
```
O treino leva ≈ 6 min em 4 núcleos de CPU.

---

## Arquitetura neural

Pre-LN GPT miniaturizado:

```
x = tok_emb[id] + pos_emb[t]
para cada camada l = 0,1:
    a = LN1(x);  q = Wq a  (K, V: ver CLA)
    atenção causal multi-cabeça: softmax(q·k/√16 − max) · v
    x = x + Wo · atenção
    x = x + W2 · GELU(W1 · LN2(x))
logits = Wh · LNf(x)
```

* **Implementado:** tokenização BPE (vocabulário por merges BPE; codificação gulosa por maior
  prefixo, idêntica no Python e nos blocos), token e positional embeddings, projeções Q/K/V,
  scaled dot-product attention, máscara causal (o KV cache só contém posições passadas),
  softmax numericamente estável (subtração do máximo), conexões residuais, LayerNorm, FFN com
  GELU, projeção para o vocabulário, temperature sampling, top-k sampling, **KV cache**.
* **Cross-Layer Attention (CLA):** K/V são calculados só na camada 0 e reutilizados pela
  camada 1 (Brandon et al., 2024). Em experimento controlado a perda ficou igual/melhor
  (0,397 com CLA × 0,403 sem), e no Pocket Code isso divide por 2 a memória do KV cache e
  reduz o *prefill* de cada token do prompt a embedding → LN → K/V (64 chamadas `act` em vez
  de ~435).
* **Experimentos de arquitetura** (12k passos, mesma semente; perda de validação com quantização):
  base CLA+ReLU 0,397 · sem CLA 0,403 · CLA+GELU 0,381 · CLA+FFN128 0,363. Escolhido CLA+GELU+FFN64
  (dentro das faixas pedidas).

## Treinamento

* Dataset sintético em português (determinístico): diálogos (saudações, identidade, sentimentos,
  agradecimentos), conhecimentos básicos (capitais, cores, animais, corpo humano, dias, meses,
  contrários, profissões, definições, fatos de ciência, contas pequenas) e estruturas variadas
  (perguntas, histórias curtas, gostos). 6.140 amostras de treino (654 mil caracteres), 323 de
  validação, com conversas de 2–3 turnos. **31 pares pergunta/entidade foram retirados do treino**
  (`data/heldout_prompts.txt`) para testar prompts inéditos.
* Formato: `<U>pergunta<C>resposta<E>`; cada amostra começa na posição 0 (como no app).
* AdamW, lr 4e-3 com aquecimento + cosseno, batch 64, 24.000 passos, clip 1,0.
* **QAT**: nos últimos 25 % do treino os pesos *já dobrados com a LayerNorm* e os embeddings são
  quantizados (99 níveis por linha, straight-through estimator) — exatamente a quantização gravada
  no projeto. Por isso o modelo implantado tem a mesma perda que o PyTorch quantizado.
* Evolução (val loss): passo 0: 5,66 · 4k: 0,481 · 8k: 0,428 · 12k: 0,397 · 16k: 0,384 · 24k: 0,385
  (perda do treino 0,331). Log completo em `model/final/train_log.json`.

## Motor de inferência em blocos — decisões tiradas do código-fonte do Catroid

O desenho foi guiado pela leitura do interpretador oficial (`github.com/Catrobat/Catroid`):

| Fato no Catroid | Consequência no motor |
|---|---|
| `SequenceAction.act` do libGDX conclui **1 bloco por chamada** de `stage.act()`; o `StageListener` chama `stage.act` até 50×/quadro (orçamento de 8 ms) | poucos blocos com fórmulas grandes; trabalho distribuído entre **8 objetos trabalhadores** que executam em paralelo |
| `+ − × ÷` em `FormulaElement.interpretBinaryOperator` usam **BigDecimal DECIMAL128**; funções (`power`, `exp`, `ln`, `max`…) usam `double` | produto escalar = `ln( Π power(e_k, c_k) )` com `e_k = exp(α·x_k)`: **1** multiplicação BigDecimal por MAC em vez de 2 |
| `item(i, lista)` converte **a lista inteira** em texto a cada acesso | pesos em **textos de dígitos** lidos com `subtext()` (O(1)); listas só para vocabulário e chat |
| cada nó de fórmula carrega um `EnumMap` de funções (~1 KB) | fórmulas são *templates* reaproveitados em laços; pesos nunca viram constantes de fórmula |
| busca de variável é linear (locais, depois globais) | variáveis mais usadas (`e1..e64`, `H`, `q*`) declaradas primeiro |
| `SetVariableBrick` converte texto numérico em `Double` | todo texto só de dígitos começa com `#` (descoberto ao rodar no interpretador oficial) |
| loops só ganham atraso de 20 ms se contêm blocos de movimento/aparência (`LoopUtil`) | laços do motor só têm blocos de dados → sem atraso |

**Representação dos pesos:** cada matriz é um texto; cada linha = `escala(12) bias(10) códigos(2·K)`.
A escala já embute `10⁴/α` e o bias `10⁴·b + 5·10⁶`, então o bloco calcula direto o código de
saída de 7 dígitos `round(s''·(ln Π e_k^{c_k} − H) + b'')` (resolução 10⁻⁴). `H = 49·Σ α x_k`
corrige o deslocamento dos códigos (é zero para entradas normalizadas por LayerNorm). γ/β das
LayerNorms e 1/√d_head estão dobrados nos pesos.

**Pipeline por token** (objeto `Motor`, via "enviar mensagem e esperar"):
`d_emb` (embedding, paralelo) → por camada: estatísticas da LN → `d_ln` (exp-normalização,
paralelo) → `mv32` (projeção, 8 trabalhadores, laço de linhas) → `d_qkv0`/`d_q1`
(decodificação dos códigos) → `kv_cap` → `att_s` (scores em todos os clones + redução do
máximo) → `att_v` (pesos `exp(s−max)`, soma Z e acumulação ponderada dos valores) → `d_ao` →
`mv32` (Wo) → `d_res` (residual) → LN → `mv32` (W1) → `d_f1` (GELU) → `mv64` (W2) → `d_res` →
LN final → `mvh` (projeção no vocabulário com **top-k por inserção atômica num texto ordenado**)
→ amostragem (softmax estável com temperatura sobre os 8 candidatos; `rand(0.0, 1.0)`) → `kv_save`.

**KV cache = clones:** cada posição do contexto é um clone do objeto `KV` com 64 variáveis
locais (`exp(k)` e `v`). O original captura K/V da posição atual; ao fim do token ele se clona
(o clone herda os valores). Na atenção, todos os clones calculam o score em paralelo
(`ln Π power(exp(k_j), q_j) = q·k/√d`), reduzem o máximo com `max()` e acumulam
`w·v` com "mudar variável" (soma em `double`, sem condição de corrida pois o libGDX é
single-thread). "Limpar" apaga os clones.

**Janela de contexto:** se `T + prompt + 3 + máx > 64`, o contexto é reiniciado
("— contexto reiniciado —"); prompts longos são truncados aos últimos tokens.

**Tokenizer em blocos:** normalização (lista MAIÚSC → MINÚSC, descarta caracteres fora do
vocabulário) e maior-prefixo guloso com `índice de item` sobre a lista `VOC` (1 bloco decide
o comprimento do token entre 1 e 10). Decodificação: `item(id+1, VOC)`.

## Números do projeto gerado

1.475 blocos · 136 scripts · 20 objetos · 315 variáveis globais · 18.568 nós de fórmula ·
code.xml 6,4 MB (comprime para 309 KB) · 1.304 referências XStream.

## Desempenho

Medido no interpretador oficial (JVM, sem renderização):
* **64** chamadas `act` por token do prompt (prefill) e **~435** por token gerado;
* tempo de JVM (desktop, HotSpot): ~0,1 s por token gerado.

Estimativa para celular (não medida): um aparelho executa o mesmo código em ART algumas vezes
mais devagar que a JVM de desktop, e o Pocket Code limita as ações a ~8 ms por quadro, além de
redesenhar os textos (`ShowText`) a cada quadro. Esperamos algo da ordem de **0,5 a 2 tokens/s**
em aparelhos intermediários; o indicador `tok/s` da interface mostra o valor real.

## Limitações observadas

* **Não testado em aparelho/emulador** (sem KVM no ambiente). A validação usou o código oficial
  do Catroid na JVM; renderização, teclado (`Perguntar`) e temporização real de quadros não foram
  exercitados. A interface (posições, cores, imagens) foi conferida só por uma prévia composta
  (`docs/ui_layout_preview.png`), não por captura do app.
* **Qualidade:** 33,7 mil parâmetros e um dataset pequeno. Responde bem a padrões vistos e a
  várias combinações inéditas (ex.: "me diga a capital do brasil", retirada do treino), mas erra
  contas ("2 mais 3 é 3"), mistura fatos e produz trechos sem sentido fora da distribuição.
* **Memória:** cada clone de posição carrega uma cópia dos scripts do objeto `KV` (o Catroid copia
  scripts ao clonar). Medição na JVM em TEST_REPORT.md.
* Vocabulário só em minúsculas; números com casas decimais digitados podem ser reformatados pelo
  Catroid; o "Perguntar" pode converter respostas puramente numéricas em número.
* Top-k fixo em 8; os tokens de controle `<U>` e `<C>` nunca são amostrados (mascarados).
* O formato foi gerado para a versão de linguagem Catrobat 1.12 (o código atual suporta até 1.14);
  versões muito antigas do app podem não abrir o projeto.
