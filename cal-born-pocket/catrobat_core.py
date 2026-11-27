"""
CAL Born — Pocket Edition 0.1 :: núcleo do gerador Catrobat.

Modela um projeto Pocket Code (programa -> cena -> objetos -> scripts -> blocos ->
fórmulas) e o serializa no MESMO formato XML que o XStream do Catroid produz
(verificado contra a saída de `XstreamSerializer.getInstance().getXstream().toXML`
do código oficial — veja tests/catroid_jvm/CalBornXmlDumpTest.java).

Somente tipos de bloco, categorias de fórmula, tipos de elemento e nomes de
função que existem no Catroid são usados. As referências XStream (atributo
`reference="../../brick[2]/userVariable"`) são calculadas exatamente como o
XStream faz (caminhos XPath relativos, índice [n] omitido quando n = 1), para
que variáveis, listas, objetos e looks sejam o MESMO objeto Java ao carregar.
"""
import uuid
from xml.sax.saxutils import escape

# ----------------------------------------------------------------------------
# Fórmulas
# ----------------------------------------------------------------------------
FUNCTIONS = {
    "SIN", "COS", "TAN", "LN", "LOG", "SQRT", "RAND", "ROUND", "ABS", "PI", "MOD", "ARCSIN",
    "ARCCOS", "ARCTAN", "ARCTAN2", "EXP", "POWER", "FLOOR", "CEIL", "MAX", "MIN", "TRUE",
    "FALSE", "LENGTH", "LETTER", "SUBTEXT", "JOIN", "JOIN3", "REGEX", "LIST_ITEM", "CONTAINS",
    "INDEX_OF_ITEM", "NUMBER_OF_ITEMS", "IF_THEN_ELSE", "FLATTEN",
}
OPERATORS = {"LOGICAL_AND", "LOGICAL_OR", "EQUAL", "NOT_EQUAL", "SMALLER_OR_EQUAL",
             "GREATER_OR_EQUAL", "SMALLER_THAN", "GREATER_THAN", "PLUS", "MINUS", "MULT",
             "DIVIDE", "POW", "LOGICAL_NOT"}
SENSORS = {"TIMER"}


def fmt_num(x):
    """Formata número como o editor do Catroid guardaria (sem notação científica)."""
    if isinstance(x, int) or (isinstance(x, float) and x.is_integer() and abs(x) < 1e15):
        return str(int(x))
    s = repr(float(x))
    if "e" in s or "E" in s:
        s = f"{x:.17f}".rstrip("0")
        if s.endswith("."):
            s += "0"
    return s


class F:
    """Nó de fórmula (FormulaElement). type in NUMBER, STRING, USER_VARIABLE, USER_LIST,
    FUNCTION, OPERATOR, SENSOR."""
    __slots__ = ("type", "value", "left", "right", "extra")

    def __init__(self, type_, value, left=None, right=None, extra=None):
        self.type = type_
        self.value = value
        self.left = left
        self.right = right
        self.extra = list(extra or [])

    # açúcar sintático -------------------------------------------------------
    def __add__(self, o): return op("PLUS", self, lift(o))
    def __radd__(self, o): return op("PLUS", lift(o), self)
    def __sub__(self, o): return op("MINUS", self, lift(o))
    def __rsub__(self, o): return op("MINUS", lift(o), self)
    def __mul__(self, o): return op("MULT", self, lift(o))
    def __rmul__(self, o): return op("MULT", lift(o), self)
    def __truediv__(self, o): return op("DIVIDE", self, lift(o))
    def __rtruediv__(self, o): return op("DIVIDE", lift(o), self)
    def __neg__(self): return F("OPERATOR", "MINUS", None, self)

    def count(self):
        n = 1
        for c in (self.left, self.right, *self.extra):
            if c is not None:
                n += c.count()
        return n

    def names(self, kind):
        out = set()
        if self.type == kind:
            out.add(self.value)
        for c in (self.left, self.right, *self.extra):
            if c is not None:
                out |= c.names(kind)
        return out


def lift(x):
    if isinstance(x, F):
        return x
    if isinstance(x, str):
        return s(x)
    return num(x)


def num(x):
    return F("NUMBER", fmt_num(x))


def s(text):
    return F("STRING", text)


def var(name):
    return F("USER_VARIABLE", name)


def lst(name):
    return F("USER_LIST", name)


def sensor(name):
    assert name in SENSORS
    return F("SENSOR", name)


def fn(name, a=None, b=None, *extra):
    assert name in FUNCTIONS, name
    return F("FUNCTION", name, lift(a) if a is not None else None,
             lift(b) if b is not None else None, [lift(e) for e in extra])


def op(name, a, b):
    assert name in OPERATORS, name
    return F("OPERATOR", name, a, b)


# atalhos de funções
def subtext(a, b, t): return fn("SUBTEXT", a, b, t)
def letter(i, t): return fn("LETTER", i, t)
def join(a, b): return fn("JOIN", a, b)
def join3(a, b, c): return fn("JOIN3", a, b, c)
def length(t): return fn("LENGTH", t)
def exp(x): return fn("EXP", x)
def ln(x): return fn("LN", x)
def power(a, b): return fn("POWER", a, b)
def fmax(a, b): return fn("MAX", a, b)
def fmin(a, b): return fn("MIN", a, b)
def fround(x): return fn("ROUND", x)
def sqrt(x): return fn("SQRT", x)
def ite(c, a, b): return fn("IF_THEN_ELSE", c, a, b)
def item(i, l): return fn("LIST_ITEM", i, lst(l) if isinstance(l, str) else l)
def index_of(x, l): return fn("INDEX_OF_ITEM", x, lst(l) if isinstance(l, str) else l)
def n_items(l): return fn("NUMBER_OF_ITEMS", lst(l) if isinstance(l, str) else l)
def rand(a, b): return fn("RAND", a, b)
def gt(a, b): return op("GREATER_THAN", lift(a), lift(b))
def ge(a, b): return op("GREATER_OR_EQUAL", lift(a), lift(b))
def lt(a, b): return op("SMALLER_THAN", lift(a), lift(b))
def le(a, b): return op("SMALLER_OR_EQUAL", lift(a), lift(b))
def eq(a, b): return op("EQUAL", lift(a), lift(b))
def land(a, b): return op("LOGICAL_AND", lift(a), lift(b))
def lor(a, b): return op("LOGICAL_OR", lift(a), lift(b))


def product(terms):
    """Árvore de MULT balanceada."""
    terms = list(terms)
    while len(terms) > 1:
        nxt = []
        for i in range(0, len(terms) - 1, 2):
            nxt.append(op("MULT", terms[i], terms[i + 1]))
        if len(terms) % 2:
            nxt.append(terms[-1])
        terms = nxt
    return terms[0]


def total(terms):
    terms = list(terms)
    while len(terms) > 1:
        nxt = []
        for i in range(0, len(terms) - 1, 2):
            nxt.append(op("PLUS", terms[i], terms[i + 1]))
        if len(terms) % 2:
            nxt.append(terms[-1])
        terms = nxt
    return terms[0]


# ----------------------------------------------------------------------------
# Dados de usuário, looks, blocos e scripts
# ----------------------------------------------------------------------------
class UserVariable:
    def __init__(self, name):
        self.name = name
        self.key = str(uuid.uuid5(uuid.NAMESPACE_URL, "calborn-var-" + name))


class UserList:
    def __init__(self, name):
        self.name = name
        self.key = str(uuid.uuid5(uuid.NAMESPACE_URL, "calborn-list-" + name))


class Look:
    def __init__(self, name, filename):
        self.name = name
        self.filename = filename


class Brick:
    """type = nome da classe do bloco Catroid. formulas = [(categoria, F)]."""
    _counter = 0

    def __init__(self, type_, formulas=(), **fields):
        self.type = type_
        self.formulas = list(formulas)
        self.fields = fields
        Brick._counter += 1
        self.id = str(uuid.uuid5(uuid.NAMESPACE_URL, f"calborn-brick-{Brick._counter}"))


class Script:
    _counter = 0

    def __init__(self, type_, bricks=None, message=None):
        self.type = type_
        self.bricks = bricks if bricks is not None else []
        self.message = message
        Script._counter += 1
        self.id = str(uuid.uuid5(uuid.NAMESPACE_URL, f"calborn-script-{Script._counter}"))

    def add(self, *bricks):
        self.bricks.extend(bricks)
        return self


class Sprite:
    def __init__(self, name):
        self.name = name
        self.looks = []
        self.scripts = []
        self.vars = []     # UserVariable locais
        self.lists = []

    def script(self, type_, message=None):
        sc = Script(type_, message=message)
        self.scripts.append(sc)
        return sc


# ----------------------------------------------------------------------------
# Construtores de blocos (apenas classes reais do Catroid)
# ----------------------------------------------------------------------------
def SetVariable(v, f): return Brick("SetVariableBrick", [("VARIABLE", lift(f))], userVariable=v)
def ChangeVariable(v, f): return Brick("ChangeVariableBrick", [("VARIABLE_CHANGE", lift(f))], userVariable=v)
def AddItem(l, f): return Brick("AddItemToUserListBrick", [("LIST_ADD_ITEM", lift(f))], userList=l)
def ReplaceItem(l, idx, f):
    return Brick("ReplaceItemInUserListBrick", [("REPLACE_ITEM_IN_USERLIST_VALUE", lift(f)),
                                               ("REPLACE_ITEM_IN_USERLIST_INDEX", lift(idx))], userList=l)
def DeleteItem(l, idx): return Brick("DeleteItemOfUserListBrick", [("LIST_DELETE_ITEM", lift(idx))], userList=l)
def ClearList(l): return Brick("ClearUserListBrick", [], userList=l)
def Repeat(n, body): return Brick("RepeatBrick", [("TIMES_TO_REPEAT", lift(n))], loopBricks=list(body))
def RepeatUntil(c, body): return Brick("RepeatUntilBrick", [("REPEAT_UNTIL_CONDITION", lift(c))], loopBricks=list(body))
def Forever(body): return Brick("ForeverBrick", [], loopBricks=list(body))
def If(c, then, other=()):
    return Brick("IfLogicBeginBrick", [("IF_CONDITION", lift(c))], elseBranchBricks=list(other),
                 ifBranchBricks=list(then))
def IfThen(c, then): return Brick("IfThenLogicBeginBrick", [("IF_CONDITION", lift(c))], ifBranchBricks=list(then))
def Broadcast(msg): return Brick("BroadcastBrick", [], broadcastMessage=msg)
def BroadcastWait(msg): return Brick("BroadcastWaitBrick", [], broadcastMessage=msg)
def Wait(sec): return Brick("WaitBrick", [("TIME_TO_WAIT_IN_SECONDS", lift(sec))])
def WaitUntil(c): return Brick("WaitUntilBrick", [("IF_CONDITION", lift(c))])
def Clone(sprite): return Brick("CloneBrick", [], objectToClone=sprite)
def DeleteThisClone(): return Brick("DeleteThisCloneBrick", [])
def Ask(question, v): return Brick("AskBrick", [("ASK_QUESTION", lift(question))], userVariable=v)
def ShowText(v, x, y, size, color, align=0):
    return Brick("ShowTextColorSizeAlignmentBrick",
                 [("X_POSITION", lift(x)), ("COLOR", lift(color)), ("Y_POSITION", lift(y)),
                  ("SIZE", lift(size))], userVariable=v, alignmentSelection=align)
def HideText(v): return Brick("HideTextBrick", [], userVariable=v)
def Note(text): return Brick("NoteBrick", [("NOTE", s(text))])
def SetLook(look): return Brick("SetLookBrick", [], look=look)
def PlaceAt(x, y): return Brick("PlaceAtBrick", [("X_POSITION", lift(x)), ("Y_POSITION", lift(y))])
def SetSize(p): return Brick("SetSizeToBrick", [("SIZE", lift(p))])
def SetTransparency(p): return Brick("SetTransparencyBrick", [("TRANSPARENCY", lift(p))])
def Show(): return Brick("ShowBrick", [])
def Hide(): return Brick("HideBrick", [])
def StopScript(sel=0): return Brick("StopScriptBrick", [], spinnerSelection=sel)


# ----------------------------------------------------------------------------
# Serialização XML (formato XStream do Catroid)
# ----------------------------------------------------------------------------
class _El:
    __slots__ = ("tag", "attrs", "children", "text", "ref_obj")

    def __init__(self, tag, attrs=None, text=None, ref_obj=None):
        self.tag = tag
        self.attrs = attrs or []
        self.children = []
        self.text = text
        self.ref_obj = ref_obj   # objeto referenciável (var/lista/sprite/look)

    def add(self, el):
        self.children.append(el)
        return el

    def leaf(self, tag, text):
        return self.add(_El(tag, text=text))


class Project:
    def __init__(self, name, width=720, height=1280, language_version="1.12",
                 description="", notes=""):
        self.name = name
        self.width = width
        self.height = height
        self.language_version = language_version
        self.description = description
        self.notes = notes
        self.sprites = []
        self.global_vars = []
        self.global_lists = []
        self._vars = {}
        self._lists = {}

    def sprite(self, name):
        sp = Sprite(name)
        self.sprites.append(sp)
        return sp

    def gvar(self, name):
        if name not in self._vars:
            v = UserVariable(name)
            self._vars[name] = v
            self.global_vars.append(v)
        return self._vars[name]

    def glist(self, name):
        if name not in self._lists:
            l = UserList(name)
            self._lists[name] = l
            self.global_lists.append(l)
        return self._lists[name]

    # -------------------------------------------------------------- árvore
    def _formula_el(self, tag, f, attrs=None):
        el = _El(tag, attrs)
        ac = el.add(_El("additionalChildren"))
        for c in f.extra:
            ac.add(self._formula_el("org.catrobat.catroid.formulaeditor.FormulaElement", c))
        if f.left is not None:
            el.add(self._formula_el("leftChild", f.left))
        if f.right is not None:
            el.add(self._formula_el("rightChild", f.right))
        el.leaf("type", f.type)
        el.leaf("value", f.value)
        return el

    def _var_el(self, v, tag="userVariable"):
        el = _El(tag, [("type", "UserVariable"), ("serialization", "custom")], ref_obj=v)
        inner = el.add(_El("userVariable"))
        d = inner.add(_El("default"))
        d.leaf("initialIndex", "-1")
        d.leaf("deviceValueKey", v.key)
        d.leaf("name", v.name)
        return el

    def _list_el(self, l, tag="userList"):
        el = _El(tag, ref_obj=l)
        el.leaf("deviceListKey", l.key)
        el.leaf("initialIndex", "-1")
        el.leaf("name", l.name)
        return el

    def _brick_el(self, b):
        el = _El("brick", [("type", b.type)])
        el.leaf("brickId", b.id)
        el.leaf("commentedOut", "false")
        if b.type not in ("BroadcastBrick", "BroadcastWaitBrick", "CloneBrick", "DeleteThisCloneBrick",
                          "HideTextBrick", "SetLookBrick", "ShowBrick", "HideBrick", "StopScriptBrick",
                          "ForeverBrick") or b.formulas:
            fl = el.add(_El("formulaList"))
            for cat, f in b.formulas:
                fl.add(self._formula_el("formula", f, [("category", cat)]))
        fd = b.fields
        if "elseBranchBricks" in fd:
            eb = el.add(_El("elseBranchBricks"))
            for c in fd["elseBranchBricks"]:
                eb.add(self._brick_el(c))
        if "ifBranchBricks" in fd:
            ib = el.add(_El("ifBranchBricks"))
            for c in fd["ifBranchBricks"]:
                ib.add(self._brick_el(c))
        if "loopBricks" in fd:
            lb = el.add(_El("loopBricks"))
            for c in fd["loopBricks"]:
                lb.add(self._brick_el(c))
        if "broadcastMessage" in fd:
            el.leaf("broadcastMessage", fd["broadcastMessage"])
        if "objectToClone" in fd:
            el.add(_El("objectToClone", ref_obj=fd["objectToClone"]))
        if "look" in fd:
            el.add(_El("look", ref_obj=fd["look"]))
        if "userVariable" in fd:
            el.add(self._var_el(fd["userVariable"]))
        if "userList" in fd:
            el.add(self._list_el(fd["userList"]))
        if "alignmentSelection" in fd:
            el.leaf("alignmentSelection", str(fd["alignmentSelection"]))
        if "spinnerSelection" in fd:
            el.leaf("spinnerSelection", str(fd["spinnerSelection"]))
        return el

    def _look_el(self, lk):
        el = _El("look", [("fileName", lk.filename), ("name", lk.name)], ref_obj=lk)
        el.leaf("isWebRequest", "false")
        el.leaf("valid", "true")
        return el

    def build_tree(self):
        root = _El("program")
        h = root.add(_El("header"))
        hdr = [
            ("applicationBuildName", ""), ("applicationBuildNumber", "0"),
            ("applicationBuildType", "release"), ("applicationName", "Pocket Code"),
            ("applicationVersion", "1.1.2"), ("catrobatLanguageVersion", self.language_version),
            ("dateTimeUpload", ""), ("description", self.description),
            ("deviceName", "CAL Born generator"), ("isCastProject", "false"),
            ("landscapeMode", "false"), ("listeningLanguageTag", ""), ("mediaLicense", ""),
            ("notesAndCredits", self.notes), ("platform", "Android"), ("platformVersion", "30"),
            ("programLicense", ""), ("programName", self.name), ("remixOf", ""),
            ("scenesEnabled", "true"), ("screenHeight", str(self.height)), ("screenMode", "STRETCH"),
            ("screenWidth", str(self.width)), ("tags", ""), ("url", ""), ("userHandle", ""),
        ]
        for k, v in hdr:
            h.leaf(k, v)
        root.add(_El("settings"))
        scenes = root.add(_El("scenes"))
        scene = scenes.add(_El("scene"))
        scene.leaf("name", "Cena 1")
        ol = scene.add(_El("objectList"))
        for sp in self.sprites:
            o = ol.add(_El("object", [("type", "Sprite"), ("name", sp.name)], ref_obj=sp))
            ll = o.add(_El("lookList"))
            for lk in sp.looks:
                ll.add(self._look_el(lk))
            o.add(_El("soundList"))
            sl = o.add(_El("scriptList"))
            for sc in sp.scripts:
                se = sl.add(_El("script", [("type", sc.type), ("posX", "0.0"), ("posY", "0.0")]))
                bl = se.add(_El("brickList"))
                for b in sc.bricks:
                    bl.add(self._brick_el(b))
                se.leaf("commentedOut", "false")
                se.leaf("scriptId", sc.id)
                if sc.type == "BroadcastScript":
                    se.leaf("receivedMessage", sc.message)
            o.add(_El("nfcTagList"))
            uv = o.add(_El("userVariables"))
            for v in sp.vars:
                uv.add(self._var_el(v))
            ul = o.add(_El("userLists"))
            for l in sp.lists:
                ul.add(self._list_el(l))
            o.add(_El("userDefinedBrickList"))
        pv = root.add(_El("programVariableList"))
        for v in self.global_vars:
            pv.add(self._var_el(v))
        pl = root.add(_El("programListOfLists"))
        for l in self.global_lists:
            pl.add(self._list_el(l))
        root.add(_El("programMultiplayerVariableList"))
        return root

    # -------------------------------------------------------------- texto
    def to_xml(self):
        root = self.build_tree()
        first = {}          # id(obj) -> caminho absoluto (lista de segmentos)
        out = ['<?xml version="1.0" encoding="UTF-8" standalone="yes" ?>\n']

        def seg_list(el, parent_counts):
            n = parent_counts.get(el.tag, 0) + 1
            parent_counts[el.tag] = n
            return el.tag if n == 1 else f"{el.tag}[{n}]"

        def rel(cur, target):
            i = 0
            while i < len(cur) and i < len(target) and cur[i] == target[i]:
                i += 1
            ups = [".."] * (len(cur) - i)
            return "/".join(ups + target[i:])

        def emit(el, path, depth):
            ind = "  " * depth
            # objeto já serializado -> referência
            if el.ref_obj is not None and id(el.ref_obj) in first:
                attrs = ' reference="%s"' % rel(path, first[id(el.ref_obj)])
                out.append(f"{ind}<{el.tag}{attrs}/>\n")
                return
            if el.ref_obj is not None:
                if el.tag in ("objectToClone", "look") and not el.children and not el.attrs:
                    raise ValueError(f"referência para objeto ainda não serializado: {el.tag}")
                first[id(el.ref_obj)] = list(path)
            attrs = "".join(' %s="%s"' % (k, escape(v, {'"': "&quot;"})) for k, v in el.attrs)
            if el.text is not None:
                out.append(f"{ind}<{el.tag}{attrs}>{escape(el.text)}</{el.tag}>\n")
            elif not el.children:
                out.append(f"{ind}<{el.tag}{attrs}/>\n")
            else:
                out.append(f"{ind}<{el.tag}{attrs}>\n")
                counts = {}
                for c in el.children:
                    emit(c, path + [seg_list(c, counts)], depth + 1)
                out.append(f"{ind}</{el.tag}>\n")

        emit(root, ["program"], 0)
        return "".join(out)

    # -------------------------------------------------------------- estatísticas
    def stats(self):
        nodes = bricks = 0

        def walk(bs):
            nonlocal nodes, bricks
            for b in bs:
                bricks += 1
                for _, f in b.formulas:
                    nodes += f.count()
                for k in ("loopBricks", "ifBranchBricks", "elseBranchBricks"):
                    if k in b.fields:
                        walk(b.fields[k])

        per_sprite = {}
        for sp in self.sprites:
            n0 = nodes
            for sc in sp.scripts:
                walk(sc.bricks)
            per_sprite[sp.name] = nodes - n0
        return {"formula_nodes": nodes, "bricks": bricks, "sprites": len(self.sprites),
                "global_vars": len(self.global_vars), "global_lists": len(self.global_lists),
                "nodes_per_sprite": per_sprite}
