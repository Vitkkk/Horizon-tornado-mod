# CAL Born — Pocket Edition 0.1 · Relatório de testes

Pacote testado: `dist/CAL-Born-Pocket-0.1.catrobat`
SHA-256 `c07cc012c45253eab7b9ec26ba92f55a0a8563bbefdc55f5523e43d558a4f841` (308.523 bytes).
Todos os números abaixo vêm dos arquivos em `tests/results/`.

## O que foi e o que NÃO foi testado

| Ambiente | Usado? | Observação |
|---|---|---|
| Treino/avaliação em PyTorch (CPU) | sim | |
| Referência numérica do modelo implantado (Python, `deploy_reference.py`) | sim | lê os mesmos textos de pesos do `.catrobat` |
| **Código oficial do Catroid** (checkout de `github.com/Catrobat/Catroid`, commit `9035dc7`, 26/10/2026) **na JVM** | **sim** | carregamento por `ProjectManager.loadProject` (XStream + migrações), blocos/fórmulas/ações oficiais, broadcasts, clones, listas |
| App Pocket Code em celular | **não** | nenhum aparelho disponível |
| Emulador Android | **não** | o contêiner não tem `/dev/kvm`; emulação sem aceleração foi descartada |

Na JVM o palco do Pocket Code foi substituído por uma lista de sprites (um `StageListener`
mockado só para criar/remover clones) e o laço de teste chama `look.act()` de cada sprite —
o mesmo que `Stage.act()` faz. Sem OpenGL, ficam de fora: renderização dos textos e imagens,
o teclado do bloco "Perguntar", toques reais nos botões e o sensor `TIMER` (devolve 0).
Duas adaptações do **ambiente de teste** (não do projeto): instalar o kXML2 (o parser XmlPull que
o Android já traz e que falta no `android.jar` de stubs) e registrar um `Context` falso para o
`CatroidApplication`. Testes simulados **não** são apresentados como testes no Pocket Code.

---

## 1. Treinamento

| | |
|---|---|
| Parâmetros treináveis | **33.728** |
| Amostras treino / validação | 6.140 / 323 (246.917 tokens de treino) |
| Passos / tempo | 24.000 / 332 s (CPU, 4 threads) |
| Val loss final (pesos float "sombra") | 0,3746 |
| **Val loss com a quantização implantada (QAT)** | **0,3853** |
| Train loss final (média móvel) | 0,331 |

Evolução da val loss: 5,663 (passo 0) → 0,481 (4k) → 0,428 (8k) → 0,397 (12k) → 0,384 (16k) → 0,385 (24k).
Experimentos de arquitetura (12k passos): CLA+ReLU 0,397 · sem CLA 0,403 · CLA+GELU 0,381 · CLA+FFN128 0,363.

## 2. Pesos originais × exportados × executados (`tests/test_deploy_vs_float.py`)

| Métrica (13.023 tokens de validação, teacher forcing) | Valor |
|---|---|
| Val loss PyTorch com quantização simulada | 0,385328 |
| **Val loss do modelo implantado** (textos do `.catrobat`, aritmética dos blocos) | **0,385330** |
| Concordância do argmax implantado × PyTorch quantizado | **99,98 %** |
| Maior diferença de logit implantado × PyTorch quantizado | 0,031 (efeito dos códigos de ativação com resolução 10⁻⁴) |
| Geração gulosa idêntica (43 prompts) | **43/43** |
| (referência) concordância com os pesos float sem quantização | 95,8 % |

## 3. Integridade e compatibilidade do pacote (`tests/test_catrobat_package.py`) — **OK**

Checado contra o código-fonte oficial: `code.xml` na raiz do ZIP e bem formado; versão de
linguagem 1.12 ≤ 1.14 suportada; **todos** os tipos de bloco (23) e script (4) têm alias no
`XstreamSerializer`; categorias de fórmula ∈ `Brick.BrickField`; funções/operadores/sensores ∈
enums oficiais; **1.304 referências XStream resolvem** para elementos anteriores do mesmo tipo;
nenhuma variável/lista indefinida em fórmulas; todas as imagens dos looks presentes; nenhum
`rand()` com literais inteiros.

O formato de referência foi obtido **serializando blocos com o próprio XStream do Catroid**
(`tests/catroid_jvm/CalBornXmlDumpTest.java`), e o pacote foi **carregado com sucesso pelo
caminho oficial** `ProjectManager.loadProject` (136 scripts, 1.539 blocos contados pelo Catroid,
20 objetos, 315 variáveis globais, lista de vocabulário com 256 itens, incluindo o token `" "`).

## 4. Núcleos matemáticos (`tests/test_kernels.py`) — **OK**

| Núcleo | Resultado |
|---|---|
| Produto escalar `ln(Π power(e_k, c_k))` com MULT BigDecimal DECIMAL128 emulado × `np.dot` | erro relativo máx. 2,1·10⁻¹³ |
| Softmax estável × direta | 1,1·10⁻¹⁶; com scores +800 a direta vira NaN, a estável não |
| GELU `h/(1+exp(−2u))` × GELU-tanh do PyTorch | 8,9·10⁻¹⁶ |
| Top-k por inserção atômica em texto (mesmas fórmulas) × ordenação | idêntico em 300 sequências |
| Códigos de 7 dígitos | ida e volta ≤ 5·10⁻⁵ (meia resolução), sempre 7 dígitos |
| Tokenizer | normalização e ida/volta corretas (inclui acentos, maiúsculas, emoji descartado) |

## 5. Execução no interpretador oficial do Catroid (JVM)

### 5.1 Correspondência token a token (`tests/compare_jvm_vs_reference.py`, temp = 0)

12 prompts, contexto limpo antes de cada um, máx. 32 tokens:

| Prompt | Resposta gerada pelos BLOCOS | = referência? |
|---|---|---|
| oi, tudo bem? | estou bem, obrigado! e você? | sim |
| Qual é o seu nome? | eu sou o cal born, uma pequena rede neural que conversa em português | sim |
| qual é a capital da frança? | a capital da frança é paris. | sim |
| que som faz o gato? | o gato mia. | sim |
| o que é um planeta? | um planeta é um corpo grande que gira em torno de uma estrela. | sim |
| quanto é 2 mais 3? | 2 mais 3 é 3. *(erro do modelo, reproduzido fielmente)* | sim |
| me diga a capital do brasil *(inédito)* | a capital do brasil é brasília! | sim |
| me diga a capital da alemanha *(inédito)* | a capital da alemanha é berlim. | sim |
| capital da itália? *(inédito)* | a capital da itália é roma. | sim |
| qual é a cor da neve? | a neve é branca. | sim |
| Olá CAL, quem é você? *(livre)* | eu sou o cal born, uma pequena rede neural que conversa em português | sim |
| você precisa de internet? | não, eu funciono sem internet. | sim |

**Tokenização feita pelos blocos = tokenizer Python: 12/12. Geração = referência: 12/12.**
O vetor residual final (x1…x32) lido das variáveis do Catroid difere da referência em no
máximo **4,4·10⁻¹⁶** — os mesmos códigos em todas as etapas.

### 5.2 Outros cenários

| Cenário | Resultado |
|---|---|
| Temperatura 0,7 (top-k 8) | "oi, tudo bem?" → *estou bem, obrigado! e você?*; "conte uma piada" → *o que o zero disse para o oito? que cinto bonito!*; "qual é a capital da frança?" → *a capital da frança é paris.* (`u` fracionário, Σp ≈ 1) |
| Botão **Parar** (`stop=1` após 2.500 chamadas) | status "geração interrompida." após 4 tokens |
| Conversa multi-turno sem limpar (4 turnos, máx. 40) | turnos 2–4 reiniciaram o contexto ao exceder 64 posições; até 51 clones ativos |
| Quebra de linha do chat | "cal: eu sou o cal born, uma pequena rede" / "neural que conversa em português." |
| Carregamento do modelo (script inicial) | 375 chamadas `act`; status "carregando pesos i/11…" → "modelo carregado…" |

### 5.3 Custo de execução medido

| Medida | Valor |
|---|---|
| Chamadas `stage.act` por token do prompt (prefill: embedding→LN→K/V) | **64** |
| Chamadas `stage.act` por token gerado (2 camadas + vocabulário + amostragem) | **435** |
| Tempo na JVM de desktop por token gerado | ~98 ms |
| Heap: antes / após carregar / após iniciar | 15 / 47 / 48 MB |
| Heap por clone de posição (KV cache), regressão em 16 pontos | **0,50 MB** |
| Heap estimado com o contexto cheio (64 posições) | ~80 MB (≈ 65 MB acima da JVM vazia) |

**Estimativa para celular (não medida):** o Pocket Code chama `stage.act` até 50×/quadro, com
~8 ms de ações por quadro, e redesenha os textos a cada quadro. Com o código ART alguns vezes
mais lento que o HotSpot de desktop, esperamos ~0,5–2 tokens/s em aparelhos intermediários.

## 6. Problemas encontrados pelos testes e corrigidos

1. **QAT × exportação:** a QAT quantizava os pesos antes de dobrar o γ da LayerNorm; a exportação
   quantiza depois. Perda implantada 0,385 vs 0,375 esperada → QAT refeita com pesos dobrados →
   perdas idênticas.
2. **`SetVariableBrick` converte texto numérico em número** (descoberto no interpretador oficial):
   textos só de dígitos (saídas das projeções, top-k, buffer de tokens) viravam `Double` e até
   "Infinity". Todos agora começam com `#`.
3. **Caractere "2" guardado em variável vira 2.0** e sumia na normalização → `letter()` usado
   direto na fórmula.
4. **`rand(0, 1)` com literais inteiros devolve só 0 ou 1** no Catroid → literais `0.0`/`1.0`
   (e verificação automática no teste de pacote).
5. Teste JVM: o mock do Mockito retinha clones apagados (crescimento falso de memória) → `stubOnly()`.

## 7. Limitações remanescentes

* Nenhuma execução em aparelho real ou emulador; interface conferida só por prévia composta.
* Prompts inéditos retirados do treino (31): 9 respostas exatamente corretas (ex.: capitais do
  Brasil, Itália, Alemanha, Chile, Egito; "deserto"; "oposto de quente") e 2 com início correto;
  o restante erra fatos ou degenera (modelo de 33,7 mil parâmetros). Aritmética é fraca.
* Memória cresce ~0,5 MB por posição de contexto (o Catroid copia os scripts ao clonar).
