#!/usr/bin/env python3
"""
CAL Born — Pocket Edition 0.1 :: gerador do dataset conversacional em português.

O dataset é sintético e determinístico (semente fixa). Ele combina:
  * diálogos de conversa (saudações, identidade, agradecimentos, despedidas);
  * conhecimentos básicos (capitais, cores, animais, corpo, dias, meses,
    estações, contrários, profissões, frutas, ciência elementar, contas pequenas);
  * estruturas linguísticas variadas (perguntas com o quê/onde/quando/por quê,
    frases descritivas, pequenas histórias, gostos e preferências).

Cada amostra usa os marcadores especiais do modelo:
    <U> = início da fala do usuário
    <C> = início da resposta do CAL
    <E> = fim da resposta
Uma amostra pode conter vários turnos.

Uma parte das combinações (pares pergunta/entidade) é retirada do treino e
gravada em `heldout_prompts.txt`; esses prompts NUNCA aparecem no treino e
servem para testar generalização com prompts inéditos.

Saída:
  dataset_train.txt, dataset_val.txt, heldout_prompts.txt, dataset_stats.json
"""
import json
import os
import random

SEED = 20261127
HERE = os.path.dirname(os.path.abspath(__file__))

U, C, E = "<U>", "<C>", "<E>"


def turn(user, cal):
    return f"{U}{user}{C}{cal}{E}"


# ----------------------------------------------------------------------------
# Conhecimento base (verdadeiro e simples)
# ----------------------------------------------------------------------------
# (nome, forma com preposição "de", capital)
PAISES = [
    ("brasil", "do brasil", "brasília"), ("portugal", "de portugal", "lisboa"),
    ("frança", "da frança", "paris"), ("espanha", "da espanha", "madri"),
    ("itália", "da itália", "roma"), ("alemanha", "da alemanha", "berlim"),
    ("inglaterra", "da inglaterra", "londres"), ("japão", "do japão", "tóquio"),
    ("china", "da china", "pequim"), ("argentina", "da argentina", "buenos aires"),
    ("chile", "do chile", "santiago"), ("peru", "do peru", "lima"),
    ("méxico", "do méxico", "cidade do méxico"), ("canadá", "do canadá", "ottawa"),
    ("rússia", "da rússia", "moscou"), ("egito", "do egito", "cairo"),
    ("angola", "de angola", "luanda"), ("moçambique", "de moçambique", "maputo"),
    ("uruguai", "do uruguai", "montevidéu"), ("paraguai", "do paraguai", "assunção"),
    ("colômbia", "da colômbia", "bogotá"), ("venezuela", "da venezuela", "caracas"),
    ("grécia", "da grécia", "atenas"), ("índia", "da índia", "nova délhi"),
    ("austrália", "da austrália", "camberra"), ("cuba", "de cuba", "havana"),
    ("irlanda", "da irlanda", "dublin"), ("suécia", "da suécia", "estocolmo"),
    ("noruega", "da noruega", "oslo"), ("bolívia", "da bolívia", "la paz"),
]

# (coisa com artigo, cor)
CORES = [
    ("o céu", "azul"), ("a grama", "verde"), ("o sol", "amarelo"),
    ("a neve", "branca"), ("o carvão", "preto"), ("o sangue", "vermelho"),
    ("a banana madura", "amarela"), ("o tomate maduro", "vermelho"),
    ("a folha", "verde"), ("o leite", "branco"), ("a laranja", "laranja"),
    ("a noite", "escura"), ("o mar", "azul"), ("a uva", "roxa"),
    ("a berinjela", "roxa"), ("a cenoura", "laranja"), ("o limão", "verde"),
    ("a nuvem", "branca"), ("o morango", "vermelho"), ("o chocolate", "marrom"),
]

# (animal com artigo, som/verbo, classe, onde vive)
ANIMAIS = [
    ("o cachorro", "late", "mamífero", "em casa"),
    ("o gato", "mia", "mamífero", "em casa"),
    ("a vaca", "muge", "mamífero", "no campo"),
    ("o cavalo", "relincha", "mamífero", "no campo"),
    ("o leão", "ruge", "mamífero", "na savana"),
    ("o pato", "grasna", "ave", "no lago"),
    ("o galo", "canta", "ave", "no sítio"),
    ("a ovelha", "bale", "mamífero", "no campo"),
    ("o sapo", "coaxa", "anfíbio", "perto da água"),
    ("a abelha", "zumbe", "inseto", "na colmeia"),
    ("o porco", "grunhe", "mamífero", "no chiqueiro"),
    ("o lobo", "uiva", "mamífero", "na floresta"),
    ("a cobra", "sibila", "réptil", "no mato"),
    ("o passarinho", "pia", "ave", "na árvore"),
    ("o elefante", "barre", "mamífero", "na savana"),
    ("o macaco", "guincha", "mamífero", "na floresta"),
]

CLASSES = [
    ("o tubarão", "um peixe"), ("a baleia", "um mamífero"),
    ("o golfinho", "um mamífero"), ("a galinha", "uma ave"),
    ("o jacaré", "um réptil"), ("a tartaruga", "um réptil"),
    ("a formiga", "um inseto"), ("a borboleta", "um inseto"),
    ("o morcego", "um mamífero"), ("o pinguim", "uma ave"),
    ("a sardinha", "um peixe"), ("o sapo", "um anfíbio"),
    ("a águia", "uma ave"), ("o cachorro", "um mamífero"),
    ("o lagarto", "um réptil"), ("a mosca", "um inseto"),
]

DIAS = ["domingo", "segunda", "terça", "quarta", "quinta", "sexta", "sábado"]
MESES = ["janeiro", "fevereiro", "março", "abril", "maio", "junho", "julho",
         "agosto", "setembro", "outubro", "novembro", "dezembro"]
ESTACOES = [("o verão", "quente"), ("o inverno", "frio"),
            ("a primavera", "florida"), ("o outono", "de folhas caindo")]

CONTRARIOS = [
    ("quente", "frio"), ("alto", "baixo"), ("grande", "pequeno"),
    ("claro", "escuro"), ("rápido", "devagar"), ("feliz", "triste"),
    ("cheio", "vazio"), ("novo", "velho"), ("forte", "fraco"),
    ("dia", "noite"), ("sim", "não"), ("certo", "errado"),
    ("aberto", "fechado"), ("perto", "longe"), ("dentro", "fora"),
    ("subir", "descer"), ("ganhar", "perder"), ("começo", "fim"),
    ("limpo", "sujo"), ("doce", "salgado"), ("cedo", "tarde"),
    ("molhado", "seco"), ("rico", "pobre"), ("gordo", "magro"),
]

PROFISSOES = [
    ("o médico", "cuida da saúde das pessoas"),
    ("o professor", "ensina os alunos"),
    ("o bombeiro", "apaga incêndios"),
    ("o padeiro", "faz pão"),
    ("o cozinheiro", "prepara a comida"),
    ("o pedreiro", "constrói casas"),
    ("o piloto", "pilota aviões"),
    ("o dentista", "cuida dos dentes"),
    ("o carteiro", "entrega cartas"),
    ("o agricultor", "planta e colhe alimentos"),
    ("o programador", "escreve programas de computador"),
    ("o motorista", "dirige veículos"),
    ("o veterinário", "cuida dos animais"),
    ("o jardineiro", "cuida das plantas"),
    ("o cientista", "estuda e faz experimentos"),
    ("o músico", "toca e compõe músicas"),
]

CORPO = [
    ("os olhos", "enxergar"), ("os ouvidos", "ouvir"), ("o nariz", "sentir cheiros"),
    ("a boca", "falar e comer"), ("as mãos", "pegar as coisas"),
    ("os pés", "andar"), ("o coração", "bombear o sangue"),
    ("os pulmões", "respirar"), ("os dentes", "mastigar"),
    ("o cérebro", "pensar"), ("a língua", "sentir o sabor"),
    ("as pernas", "correr e andar"),
]

DEFINICOES = [
    ("um planeta", "um corpo grande que gira em torno de uma estrela"),
    ("o sol", "uma estrela que ilumina e aquece a terra"),
    ("a lua", "o satélite natural da terra"),
    ("a água", "um líquido essencial para a vida"),
    ("uma árvore", "uma planta grande com tronco, galhos e folhas"),
    ("um computador", "uma máquina que processa informações"),
    ("um livro", "um conjunto de páginas com textos para ler"),
    ("a chuva", "água que cai das nuvens"),
    ("um rio", "um curso de água que corre até o mar ou outro rio"),
    ("uma montanha", "uma grande elevação de terra"),
    ("a música", "a arte de combinar sons"),
    ("uma escola", "um lugar onde as pessoas aprendem"),
    ("um hospital", "um lugar onde os doentes são tratados"),
    ("o vento", "o ar em movimento"),
    ("uma ilha", "uma porção de terra cercada de água"),
    ("um deserto", "uma região muito seca com pouca chuva"),
    ("a fotossíntese", "o processo em que as plantas produzem alimento com a luz do sol"),
    ("um robô", "uma máquina que pode fazer tarefas sozinha"),
    ("a matemática", "a ciência dos números e das formas"),
    ("um modelo de linguagem", "um programa que aprende a prever a próxima palavra de um texto"),
    ("uma rede neural", "um modelo matemático inspirado nos neurônios que aprende com exemplos"),
    ("o pocket code", "um aplicativo para criar programas com blocos no celular"),
]

FATOS = [
    ("a terra gira em torno do sol", "sim, a terra gira em torno do sol e leva um ano para dar uma volta."),
    ("a água ferve a cem graus", "sim, ao nível do mar a água ferve a cem graus."),
    ("o gelo é água congelada", "sim, o gelo é água no estado sólido."),
    ("o peixe vive na água", "sim, os peixes vivem na água e respiram pelas brânquias."),
    ("as plantas precisam de luz", "sim, as plantas precisam de luz para fazer a fotossíntese."),
    ("a lua tem luz própria", "não, a lua reflete a luz do sol."),
    ("o sol é um planeta", "não, o sol é uma estrela."),
    ("a baleia é um peixe", "não, a baleia é um mamífero."),
    ("o morcego é uma ave", "não, o morcego é um mamífero que voa."),
    ("a semana tem sete dias", "sim, a semana tem sete dias."),
    ("o ano tem doze meses", "sim, o ano tem doze meses."),
    ("o fogo é frio", "não, o fogo é quente."),
]

NUMEROS = ["zero", "um", "dois", "três", "quatro", "cinco", "seis", "sete",
           "oito", "nove", "dez", "onze", "doze", "treze", "quatorze", "quinze",
           "dezesseis", "dezessete", "dezoito", "dezenove", "vinte"]

FRUTAS = ["maçã", "banana", "laranja", "uva", "manga", "abacaxi", "morango",
          "melancia", "pera", "goiaba", "mamão", "caju", "limão", "abacate"]
GOSTOS = ["ler livros", "ouvir música", "jogar bola", "desenhar", "cozinhar",
          "dançar", "nadar", "programar", "viajar", "andar de bicicleta",
          "assistir filmes", "estudar ciências", "cantar", "plantar flores"]
NOMES = ["ana", "pedro", "maria", "joão", "lucas", "julia", "rafael", "beatriz",
         "gabriel", "sofia", "mateus", "laura", "daniel", "clara", "tiago", "luana"]
LUGARES = ["na praia", "no parque", "na escola", "na cidade", "no campo",
           "na biblioteca", "na floresta", "no mercado", "em casa", "na montanha"]
CLIMAS = [("ensolarado", "o sol brilha forte no céu"), ("chuvoso", "cai muita chuva"),
          ("nublado", "o céu fica cheio de nuvens"), ("frio", "as pessoas usam casaco"),
          ("quente", "faz muito calor"), ("ventoso", "o vento balança as árvores")]


def cap(s):
    return s[:1].upper() + s[1:]


# ----------------------------------------------------------------------------
# Geradores por categoria. Cada um devolve lista de (prompt, resposta).
# ----------------------------------------------------------------------------
def conversa(r):
    pares = []
    saud_u = ["oi", "olá", "oi, tudo bem?", "olá, tudo bem?", "e aí", "bom dia",
              "boa tarde", "boa noite", "oi cal", "olá cal", "tudo bem?",
              "como você está?", "como vai?", "oi, como vai você?"]
    saud_c = {
        "bom dia": ["bom dia! como posso ajudar?", "bom dia! tudo bem com você?"],
        "boa tarde": ["boa tarde! em que posso ajudar?", "boa tarde! como vai?"],
        "boa noite": ["boa noite! como posso ajudar?", "boa noite! tudo bem?"],
    }
    geral = ["olá! como posso ajudar?", "oi! tudo bem com você?",
             "olá! estou aqui para conversar.", "oi! em que posso ajudar hoje?",
             "tudo ótimo! e com você?", "estou bem, obrigado! e você?",
             "vou bem! como posso ajudar?"]
    for u in saud_u:
        for c in saud_c.get(u, geral):
            pares.append((u, c))
    ident_u = ["qual é o seu nome?", "qual o seu nome?", "como você se chama?",
               "quem é você?", "você é quem?", "o que é você?", "você é um robô?",
               "você é uma pessoa?", "me fale sobre você", "o que você é?"]
    ident_c = ["eu sou o cal born, um pequeno modelo de linguagem.",
               "meu nome é cal born. sou uma rede neural pequena.",
               "sou o cal born, um modelo de linguagem que roda no pocket code.",
               "eu sou o cal born, uma pequena rede neural que conversa em português.",
               "não sou uma pessoa. sou o cal born, um modelo de linguagem."]
    for u in ident_u:
        for c in ident_c:
            pares.append((u, c))
    onde_u = ["onde você roda?", "onde você funciona?", "como você funciona?",
              "você precisa de internet?", "você usa a internet?", "você é grande?",
              "quantos parâmetros você tem?", "você é inteligente?"]
    onde_c = {
        "onde você roda?": ["eu rodo dentro do pocket code, no celular."],
        "onde você funciona?": ["eu funciono dentro do pocket code, sem internet."],
        "como você funciona?": ["sou um transformer pequeno. leio os tokens e prevejo o próximo.",
                                "uso atenção e camadas neurais para prever o próximo token."],
        "você precisa de internet?": ["não, eu funciono sem internet.", "não preciso de internet."],
        "você usa a internet?": ["não, tudo roda no próprio celular."],
        "você é grande?": ["não, eu sou um modelo bem pequeno.", "sou pequeno, mas tento ajudar."],
        "quantos parâmetros você tem?": ["tenho poucos parâmetros, algumas dezenas de milhares."],
        "você é inteligente?": ["sou um modelo pequeno. sei um pouco de muitas coisas simples."],
    }
    for u in onde_u:
        for c in onde_c[u]:
            pares.append((u, c))
    obg_u = ["obrigado", "obrigada", "muito obrigado", "valeu", "obrigado pela ajuda"]
    obg_c = ["de nada!", "por nada! estou aqui para ajudar.", "disponha!", "de nada, foi um prazer."]
    for u in obg_u:
        for c in obg_c:
            pares.append((u, c))
    tchau_u = ["tchau", "até logo", "até mais", "adeus", "até amanhã", "falou"]
    tchau_c = ["tchau! até a próxima.", "até logo!", "até mais! foi bom conversar.", "tchau, volte sempre!"]
    for u in tchau_u:
        for c in tchau_c:
            pares.append((u, c))
    sent_u = ["estou feliz", "estou triste", "estou cansado", "estou com fome", "estou com sono",
              "estou com frio", "estou com calor", "estou entediado"]
    sent_c = {
        "estou feliz": ["que bom! fico feliz por você.", "que ótimo! aproveite o dia."],
        "estou triste": ["sinto muito. quer conversar sobre isso?", "que pena. espero que melhore logo."],
        "estou cansado": ["descanse um pouco. o descanso é importante.", "que tal uma pausa?"],
        "estou com fome": ["que tal comer uma fruta?", "hora de fazer um lanche!"],
        "estou com sono": ["talvez seja hora de dormir.", "uma boa noite de sono ajuda muito."],
        "estou com frio": ["pegue um casaco para se aquecer.", "um chá quente pode ajudar."],
        "estou com calor": ["beba bastante água.", "procure um lugar fresco."],
        "estou entediado": ["que tal ler um livro ou desenhar?", "podemos conversar um pouco!"],
    }
    for u in sent_u:
        for c in sent_c[u]:
            pares.append((u, c))
    ajuda_u = ["o que você sabe fazer?", "como você pode me ajudar?", "o que você faz?",
               "me ajuda?", "pode me ajudar?"]
    ajuda_c = ["posso conversar e responder perguntas simples.",
               "sei falar sobre animais, cores, países, números e mais.",
               "claro! pergunte algo simples e eu tento responder."]
    for u in ajuda_u:
        for c in ajuda_c:
            pares.append((u, c))
    piada_u = ["conte uma piada", "me conte uma piada", "sabe uma piada?"]
    piada_c = ["por que o livro de matemática ficou triste? porque tinha muitos problemas.",
               "o que o zero disse para o oito? que cinto bonito!",
               "por que a vaca foi para o espaço? para ver a via láctea."]
    for u in piada_u:
        for c in piada_c:
            pares.append((u, c))
    return pares


def capitais(r, hold):
    pares, held = [], []
    perg = ["qual é a capital {d}?", "qual a capital {d}?", "me diga a capital {d}",
            "você sabe a capital {d}?", "capital {d}?"]
    resp = ["a capital {d} é {c}.", "{c} é a capital {d}.", "a capital {d} é {c}!"]
    for nome, d, c in PAISES:
        for i, p in enumerate(perg):
            prompt = p.format(d=d)
            if (nome, i) in hold:
                held.append((prompt, resp[0].format(d=d, c=c)))
                continue
            for rr in resp:
                pares.append((prompt, rr.format(d=d, c=c)))
        pares.append((f"onde fica {c}?", f"{c} fica {'no' if d.startswith('do') else 'na' if d.startswith('da') else 'em'} {nome}."))
    return pares, held


def cores(r, hold):
    pares, held = [], []
    perg = ["qual é a cor {d}?", "de que cor é {a}?", "qual a cor {d}?", "{a} é de que cor?"]
    for coisa, cor in CORES:
        art, nome = coisa.split(" ", 1)
        d = ("do " if art == "o" else "da ") + nome
        for i, p in enumerate(perg):
            prompt = p.format(d=d, a=coisa)
            ans = f"{coisa} é {cor}."
            if (coisa, i) in hold:
                held.append((prompt, ans))
                continue
            pares.append((prompt, ans))
            pares.append((prompt, f"{cap(coisa)} é {cor}!".lower()))
    return pares, held


def animais(r, hold):
    pares, held = [], []
    for animal, som, classe, onde in ANIMAIS:
        art, nome = animal.split(" ", 1)
        d = ("do " if art == "o" else "da ") + nome
        qs = [(f"que som faz {animal}?", f"{animal} {som}."),
              (f"o que {animal} faz?", f"{animal} {som}."),
              (f"onde vive {animal}?", f"{animal} vive {onde}."),
              (f"{animal} é um mamífero?",
               f"sim, {animal} é um mamífero." if classe == "mamífero" else f"não, {animal} é {'uma' if classe in ('ave',) else 'um'} {classe}."),
              (f"o que é {animal}?", f"{animal} é {'uma' if classe == 'ave' else 'um'} {classe}."),
              (f"fale sobre {animal}", f"{animal} é {'uma' if classe == 'ave' else 'um'} {classe}. ele {som} e vive {onde}." if art == "o"
               else f"{animal} é {'uma' if classe == 'ave' else 'um'} {classe}. ela {som} e vive {onde}.")]
        for i, (q, a) in enumerate(qs):
            if (animal, i) in hold:
                held.append((q, a))
                continue
            pares.append((q, a))
    for animal, cl in CLASSES:
        pares.append((f"{animal} é o quê?", f"{animal} é {cl}."))
        pares.append((f"que tipo de animal é {animal}?", f"{animal} é {cl}."))
    return pares, held


def tempo(r):
    pares = []
    for i, d in enumerate(DIAS):
        prox = DIAS[(i + 1) % 7]
        ant = DIAS[(i - 1) % 7]
        pares.append((f"que dia vem depois de {d}?", f"depois de {d} vem {prox}."))
        pares.append((f"qual dia vem depois de {d}?", f"depois de {d} vem {prox}."))
        pares.append((f"que dia vem antes de {d}?", f"antes de {d} vem {ant}."))
        pares.append((f"se hoje é {d}, amanhã é que dia?", f"se hoje é {d}, amanhã é {prox}."))
        pares.append((f"se hoje é {d}, ontem foi que dia?", f"se hoje é {d}, ontem foi {ant}."))
    for i, m in enumerate(MESES):
        prox = MESES[(i + 1) % 12]
        pares.append((f"que mês vem depois de {m}?", f"depois de {m} vem {prox}."))
        pares.append((f"qual é o mês depois de {m}?", f"o mês depois de {m} é {prox}."))
        pares.append((f"{m} é o mês número quanto?", f"{m} é o mês {NUMEROS[i + 1]} do ano."))
    pares.append(("quantos dias tem a semana?", "a semana tem sete dias."))
    pares.append(("quantos meses tem o ano?", "o ano tem doze meses."))
    pares.append(("quais são os dias da semana?", "domingo, segunda, terça, quarta, quinta, sexta e sábado."))
    pares.append(("quais são as estações do ano?", "verão, outono, inverno e primavera."))
    for est, desc in ESTACOES:
        pares.append((f"como é {est}?", f"{est} é {desc}."))
    for clima, coisa in CLIMAS:
        pares.append((f"como está o tempo?", f"hoje o dia está {clima}."))
        pares.append((f"o dia está {clima}?", f"sim, o dia está {clima}."))
    return pares


def contrarios(r, hold):
    pares, held = [], []
    perg = ["qual é o contrário de {a}?", "o contrário de {a} é?", "qual o oposto de {a}?"]
    for a, b in CONTRARIOS:
        for x, y in ((a, b), (b, a)):
            for i, p in enumerate(perg):
                q = p.format(a=x)
                ans = f"o contrário de {x} é {y}."
                if (x, i) in hold:
                    held.append((q, ans))
                    continue
                pares.append((q, ans))
    return pares, held


def profissoes(r):
    pares = []
    for prof, faz in PROFISSOES:
        pares.append((f"o que faz {prof}?", f"{prof} {faz}."))
        pares.append((f"o que {prof} faz?", f"{prof} {faz}."))
        pares.append((f"quem {faz}?", f"{prof} {faz}."))
    return pares


def corpo(r):
    pares = []
    for parte, f in CORPO:
        pares.append((f"para que servem {parte}?" if parte.split()[0] in ("os", "as") else f"para que serve {parte}?",
                      f"{parte} {'servem' if parte.split()[0] in ('os', 'as') else 'serve'} para {f}."))
        pares.append((f"com o que a gente pode {f}?", f"usamos {parte} para {f}."))
    return pares


def definicoes(r, hold):
    pares, held = [], []
    perg = ["o que é {t}?", "o que significa {t}?", "me explique o que é {t}", "você sabe o que é {t}?"]
    for termo, defi in DEFINICOES:
        for i, p in enumerate(perg):
            q = p.format(t=termo)
            ans = f"{termo} é {defi}."
            if (termo, i) in hold:
                held.append((q, ans))
                continue
            pares.append((q, ans))
    for f, a in FATOS:
        pares.append((f"é verdade que {f}?", a))
        pares.append((f"{f}?", a))
    return pares, held


def contas(r, hold):
    pares, held = [], []
    for a in range(0, 11):
        for b in range(0, 11):
            if a + b <= 20:
                q = f"quanto é {a} mais {b}?"
                ans = f"{a} mais {b} é {a + b}."
                if (a, b, "+") in hold:
                    held.append((q, ans))
                else:
                    pares.append((q, ans))
                    pares.append((f"quanto é {NUMEROS[a]} mais {NUMEROS[b]}?",
                                  f"{NUMEROS[a]} mais {NUMEROS[b]} é {NUMEROS[a + b]}."))
            if a >= b:
                q = f"quanto é {a} menos {b}?"
                ans = f"{a} menos {b} é {a - b}."
                if (a, b, "-") in hold:
                    held.append((q, ans))
                else:
                    pares.append((q, ans))
    for n in range(0, 20):
        pares.append((f"que número vem depois do {n}?", f"depois do {n} vem o {n + 1}."))
        pares.append((f"como se escreve {n} por extenso?", f"{n} se escreve {NUMEROS[n]}."))
    for n in range(1, 11):
        pares.append((f"quanto é o dobro de {n}?", f"o dobro de {n} é {2 * n}."))
    return pares, held


def gostos(r):
    pares = []
    for f in FRUTAS:
        pares.append((f"você gosta de {f}?", r.choice([f"sim, {f} é uma fruta gostosa.",
                                                       f"eu não como, mas {f} parece gostosa.",
                                                       f"{f} é uma ótima fruta!"])))
        pares.append((f"eu gosto de {f}", r.choice([f"que legal! {f} é muito saudável.",
                                                    f"{f} é deliciosa!", f"ótima escolha, {f} faz bem."])))
    for g in GOSTOS:
        pares.append((f"eu gosto de {g}", r.choice([f"que legal! {g} é muito divertido.",
                                                    f"que bom! eu também acho bom {g}.",
                                                    f"{g} é uma ótima atividade."])))
        pares.append((f"você gosta de {g}?", r.choice([f"eu gosto de conversar, mas {g} parece divertido.",
                                                       f"sim! {g} parece muito legal."])))
    pares.append(("qual é a sua cor favorita?", "eu gosto de roxo e lilás."))
    pares.append(("qual sua cor preferida?", "minha cor preferida é roxo."))
    pares.append(("qual é a sua comida favorita?", "eu não como, mas dizem que pizza é ótima."))
    pares.append(("qual é o seu animal favorito?", "eu gosto muito de gatos."))
    return pares


def historias(r, n):
    """Pequenas frases e histórias com estrutura variada (texto corrido)."""
    pares = []
    for _ in range(n):
        nome = r.choice(NOMES)
        lugar = r.choice(LUGARES)
        g = r.choice(GOSTOS)
        f = r.choice(FRUTAS)
        animal = r.choice(ANIMAIS)
        clima = r.choice(CLIMAS)
        pron = "ela" if nome.endswith("a") else "ele"
        tipo = r.randrange(6)
        if tipo == 0:
            q = f"conte uma história sobre {nome}"
            a = f"{nome} foi {lugar} num dia {clima[0]}. lá {pron} gostou de {g} e depois comeu um pouco de {f}."
        elif tipo == 1:
            q = f"o que {nome} fez hoje?"
            a = f"hoje {nome} acordou cedo, foi {lugar} e passou a tarde {g.replace('ar ', 'ando ', 1) if False else 'feliz'}."
        elif tipo == 2:
            q = f"crie uma frase com {animal[0].split(' ', 1)[1]}"
            a = f"{animal[0]} {animal[1]} {animal[3]} enquanto {nome} observa."
        elif tipo == 3:
            q = f"onde está {nome}?"
            a = f"{nome} está {lugar}."
        elif tipo == 4:
            q = f"do que {nome} gosta?"
            a = f"{nome} gosta de {g}."
        else:
            q = f"descreva um dia {clima[0]}"
            a = f"num dia {clima[0]} {clima[1]}."
        pares.append((q, a))
    return pares


def multi_turno(r, base, n):
    """Encadeia 2-3 turnos de pares existentes, simulando uma conversa contínua."""
    amostras = []
    for _ in range(n):
        k = r.choice((2, 2, 3))
        ts = [r.choice(base) for _ in range(k)]
        amostras.append("".join(turn(u, c) for u, c in ts))
    return amostras


def main():
    r = random.Random(SEED)
    # Combinações retiradas do treino (prompts inéditos para teste).
    hold = set()
    for nome, _, _ in PAISES[::5]:
        hold.add((nome, 2))          # "me diga a capital X" para alguns países
    hold.add(("itália", 4))
    for coisa, _ in CORES[::6]:
        hold.add((coisa, 3))
    for animal in ANIMAIS[::4]:
        hold.add((animal[0], 5))     # "fale sobre <animal>"
    for a, _ in CONTRARIOS[::7]:
        hold.add((a, 2))
    for termo, _ in DEFINICOES[::5]:
        hold.add((termo, 2))
    for a, b in [(3, 4), (5, 2), (7, 1), (2, 6), (8, 3)]:
        hold.add((a, b, "+"))
    for a, b in [(9, 4), (6, 3)]:
        hold.add((a, b, "-"))

    pares = []
    held = []
    pares += conversa(r)
    for fn in (capitais, cores, animais, contrarios, definicoes, contas):
        p, h = fn(r, hold)
        pares += p
        held += h
    pares += tempo(r) + profissoes(r) + corpo(r) + gostos(r)
    pares += historias(r, 1500)

    # Conversa e identidade aparecem com mais frequência (são a "persona").
    persona = conversa(r)
    samples = [turn(u, c) for u, c in pares]
    samples += [turn(u, c) for u, c in persona] * 3
    samples += multi_turno(r, pares + persona, 2500)
    r.shuffle(samples)

    n_val = max(200, len(samples) // 20)
    val, train = samples[:n_val], samples[n_val:]
    with open(os.path.join(HERE, "dataset_train.txt"), "w", encoding="utf-8") as f:
        f.write("\n".join(train) + "\n")
    with open(os.path.join(HERE, "dataset_val.txt"), "w", encoding="utf-8") as f:
        f.write("\n".join(val) + "\n")
    with open(os.path.join(HERE, "heldout_prompts.txt"), "w", encoding="utf-8") as f:
        for q, a in held:
            f.write(f"{q}\t{a}\n")
    stats = {
        "seed": SEED,
        "train_samples": len(train), "val_samples": len(val),
        "train_chars": sum(len(s) for s in train), "val_chars": sum(len(s) for s in val),
        "unique_pairs": len(set(pares)), "heldout_prompts": len(held),
    }
    with open(os.path.join(HERE, "dataset_stats.json"), "w", encoding="utf-8") as f:
        json.dump(stats, f, ensure_ascii=False, indent=2)
    print(json.dumps(stats, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
