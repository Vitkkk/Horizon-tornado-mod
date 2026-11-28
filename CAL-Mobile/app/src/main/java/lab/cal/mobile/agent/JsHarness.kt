package lab.cal.mobile.agent

import lab.cal.mobile.util.Json
import lab.cal.mobile.util.bool
import lab.cal.mobile.util.list
import lab.cal.mobile.util.num
import lab.cal.mobile.util.str

data class TestResult(val name: String, val ok: Boolean, val error: String? = null)

/** Resultado de uma execução do código gerado. */
data class RunResult(
    val tests: List<TestResult> = emptyList(),
    val assertions: Int = 0,             // asserções que passaram fora de test()
    val logs: List<String> = emptyList(),
    val error: String? = null,           // erro de sintaxe ou exceção não tratada
    val timedOut: Boolean = false,
    val durationMs: Long = 0,
    val unavailable: String? = null,     // sandbox indisponível: o código não foi executado
) {
    val passed: Int get() = tests.count { it.ok }
    val failed: Int get() = tests.count { !it.ok }
    val hasChecks: Boolean get() = tests.isNotEmpty() || assertions > 0
    val ok: Boolean get() = unavailable == null && !timedOut && error == null && failed == 0

    companion object {
        fun unavailable(why: String) = RunResult(unavailable = why)
    }
}

/**
 * Envolve o código do modelo num programa JavaScript que não depende de Node nem de navegador:
 * oferece test(), assertEqual(), assert(), console.* e um require('assert') mínimo, captura erros
 * (inclusive de sintaxe, via new Function) e devolve um JSON como valor da expressão.
 * O mesmo programa roda na JavaScriptSandbox do Android e no Node dos testes.
 */
object JsHarness {
    fun wrap(code: String): String = """
(function () {
  var __logs = [], __tests = [], __error = null, __asserts = 0;
  function __fmt(v) {
    if (typeof v === 'string') return v;
    if (typeof v === 'function') return '[função]';
    if (v === undefined) return 'undefined';
    try { var s = JSON.stringify(v); return s === undefined ? String(v) : s; } catch (e) { return String(v); }
  }
  function __msg(e) { return (e && e.name && e.name !== 'Error' ? e.name + ': ' : '') + String(e && e.message !== undefined ? e.message : e); }
  function __eq(a, b) {
    if (a !== a && b !== b) return true;
    if (a === b) return true;
    try { return JSON.stringify(a) === JSON.stringify(b) && typeof a === typeof b; } catch (e) { return false; }
  }
  function __log() { if (__logs.length < 200) __logs.push(Array.prototype.map.call(arguments, __fmt).join(' ')); }
  var console = { log: __log, info: __log, warn: __log, error: __log, debug: __log,
    assert: function (c) {
      var rest = Array.prototype.slice.call(arguments, 1).map(__fmt).join(' ');
      __tests.push(c ? { name: 'console.assert ' + (__tests.length + 1), ok: true }
                     : { name: 'console.assert ' + (__tests.length + 1), ok: false, error: rest || 'console.assert falhou' });
    } };
  function assert(c, m) { if (!c) throw new Error(m || 'asserção falhou'); __asserts++; }
  function assertEqual(a, b, m) {
    if (!__eq(a, b)) throw new Error((m ? m + ': ' : '') + 'esperado ' + __fmt(b) + ', obtido ' + __fmt(a));
    __asserts++;
  }
  function assertThrows(fn, m) {
    var threw = false; try { fn(); } catch (e) { threw = true; }
    if (!threw) throw new Error(m || 'era esperado um erro');
    __asserts++;
  }
  var nodeAssert = function (c, m) { assert(c, m); };
  nodeAssert.ok = assert;
  nodeAssert.equal = function (a, b, m) { if (a != b) throw new Error((m ? m + ': ' : '') + 'esperado ' + __fmt(b) + ', obtido ' + __fmt(a)); __asserts++; };
  nodeAssert.strictEqual = assertEqual;
  nodeAssert.deepEqual = assertEqual;
  nodeAssert.deepStrictEqual = assertEqual;
  nodeAssert.notStrictEqual = function (a, b, m) { if (__eq(a, b)) throw new Error(m || 'valores não deviam ser iguais: ' + __fmt(a)); __asserts++; };
  nodeAssert.throws = assertThrows;
  function require(name) {
    if (name === 'assert' || name === 'node:assert' || name === 'assert/strict' || name === 'node:assert/strict') return nodeAssert;
    throw new Error("require('" + name + "') não existe aqui: o ambiente é JavaScript puro, sem Node.js");
  }
  function test(name, fn) {
    var before = __asserts;
    try { fn(); __tests.push({ name: String(name), ok: true }); }
    catch (e) { __tests.push({ name: String(name), ok: false, error: __msg(e) }); }
    __asserts = before;
  }
  var module = { exports: {} };
  // auxiliares como globais (não como parâmetros): o código pode fazer "const assert = require('assert')"
  // ou declarar a própria função test sem erro de identificador duplicado
  var __g = (typeof globalThis !== 'undefined') ? globalThis : this;
  __g.console = console; __g.test = test; __g.it = test; __g.describe = function (n, f) { f(); };
  __g.assert = nodeAssert; __g.assertEqual = assertEqual; __g.assertThrows = assertThrows; __g.require = require;
  __g.module = module; __g.exports = module.exports;
  try {
    var __fn = new Function('process', 'window', 'document', ${Json.quote(code)});
    __fn(undefined, undefined, undefined);
  } catch (e) {
    __error = __msg(e);
  }
  return JSON.stringify({ logs: __logs, tests: __tests, asserts: __asserts, error: __error });
})()
""".trimStart()

    fun parse(json: String, durationMs: Long): RunResult {
        val o = runCatching { Json.parse(json) }.getOrElse {
            return RunResult(error = "saída inesperada da execução: ${json.take(200)}", durationMs = durationMs)
        }
        return RunResult(
            tests = o.list("tests").map { t -> TestResult(t.str("name") ?: "?", t.bool("ok") == true, t.str("error")) },
            assertions = o.num("asserts")?.toInt() ?: 0,
            logs = o.list("logs").mapNotNull { it as? String },
            error = o.str("error"),
            durationMs = durationMs,
        )
    }
}
