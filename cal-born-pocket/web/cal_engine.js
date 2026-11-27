/* CAL Born — Pocket Edition 0.1 :: motor de inferência em JavaScript.
   Porta fiel de deploy_reference.py: mesmos textos de pesos do .catrobat, mesmas
   operações dos blocos (códigos de 7 dígitos, KV cache compartilhado entre camadas,
   softmax estável, top-k ordenado, tokenizer guloso por maior prefixo). */
var CalEngine = (function () {
  var GA = 1.5957691216057308, GB = 0.0713548162726008;
  function parseMatrix(m) {
    var R = m.rows, K = m.K, L = m.rowlen, d = m.data;
    var s2 = new Float64Array(R), b2 = new Float64Array(R), c = new Float64Array(R * K);
    for (var r = 0; r < R; r++) {
      var o = r * L;
      s2[r] = parseFloat(d.substr(o, 12));
      b2[r] = parseFloat(d.substr(o + 12, 10));
      for (var k = 0; k < K; k++) c[r * K + k] = (d.charCodeAt(o + 22 + 2 * k) - 48) * 10 + (d.charCodeAt(o + 23 + 2 * k) - 48);
    }
    return { R: R, K: K, s2: s2, b2: b2, c: c };
  }
  function parseEmb(m, dm) {
    var R = m.rows, L = m.rowlen, d = m.data, E = new Float64Array(R * dm);
    for (var r = 0; r < R; r++) {
      var o = r * L, s = parseFloat(d.substr(o, 12));
      for (var k = 0; k < dm; k++) E[r * dm + k] = s * ((d.charCodeAt(o + 12 + 2 * k) - 48) * 10 + (d.charCodeAt(o + 13 + 2 * k) - 48) - 49);
    }
    return E;
  }
  function dec(code) { return (code - 5000000) / 10000; }

  function Engine(W) {
    var cfg = W.config;
    this.W = W; this.d = cfg.d_model; this.L = cfg.n_layers; this.H = cfg.n_heads;
    this.dh = this.d / this.H; this.ctx = cfg.ctx; this.V = cfg.vocab_size;
    this.alpha = W.alpha; this.eps = W.ln_eps; this.nParams = W.n_params;
    this.M = {};
    for (var k in W.matrices) this.M[k] = parseMatrix(W.matrices[k]);
    this.EMB = parseEmb(W.EMB, this.d); this.POS = parseEmb(W.POS, this.d);
    this.vocab = W.vocab; this.maxLen = W.max_token_len;
    this.index = {};
    for (var i = 3; i < this.vocab.length; i++) this.index[this.vocab[i]] = i;
    var alpha = " abcdefghijklmnopqrstuvwxyzáàâãéêíóôõúüç0123456789.,!?:;-'\"()%";
    this.allowed = {}; this.upper = {};
    for (var j = 0; j < alpha.length; j++) {
      var ch = alpha[j]; this.allowed[ch] = 1;
      var up = ch.toUpperCase(); if (up !== ch && up.length === 1) this.upper[up] = ch;
    }
    this.reset();
  }
  var P = Engine.prototype;
  P.reset = function () { this.KE = []; this.Vc = []; };
  P.T = function () { return this.KE.length; };
  P.normalize = function (t) {
    var out = "";
    for (var i = 0; i < t.length; i++) {
      var ch = t[i];
      if (this.upper[ch]) ch = this.upper[ch];
      if (ch === "\n" || ch === "\t") ch = " ";
      if (this.allowed[ch]) out += ch;
    }
    return out;
  };
  P.encode = function (text) {
    var t = this.normalize(text), ids = [], i = 0;
    while (i < t.length) {
      var L = Math.min(this.maxLen, t.length - i), found = false;
      for (; L > 0; L--) {
        var id = this.index[t.substr(i, L)];
        if (id !== undefined) { ids.push(id); i += L; found = true; break; }
      }
      if (!found) i++;
    }
    return ids;
  };
  P.decode = function (ids) { var s = ""; for (var i = 0; i < ids.length; i++) if (ids[i] > 2) s += this.vocab[ids[i]]; return s; };
  // log(e) com e = exp(r(x - mu)), exatamente como os blocos guardam e_k
  P.lnE = function (x) {
    var d = this.d, mu = 0, sq = 0, k;
    for (k = 0; k < d; k++) mu += x[k];
    mu /= d;
    for (k = 0; k < d; k++) sq += x[k] * x[k];
    var r = this.alpha.ln / Math.sqrt(sq / d - mu * mu + this.eps), le = new Float64Array(d);
    for (k = 0; k < d; k++) le[k] = Math.log(Math.exp(r * (x[k] - mu)));
    return le;
  };
  P.codes = function (M, le, H, r0, r1) {
    var K = M.K, out = new Float64Array(r1 - r0);
    for (var r = r0; r < r1; r++) {
      var acc = 0, o = r * K;
      for (var k = 0; k < K; k++) acc += M.c[o + k] * le[k];
      out[r - r0] = Math.floor(M.s2[r] * (acc - H) + M.b2[r] + 0.5);
    }
    return out;
  };
  /* processa o token tid na posição T; full=false só calcula K/V (prefill) */
  P.step = function (tid, full) {
    var d = this.d, T = this.T(), x = new Float64Array(d), k, j, h;
    for (k = 0; k < d; k++) x[k] = this.EMB[tid * d + k] + this.POS[T * d + k];
    var le = this.lnE(x), c;
    if (!full) {
      c = this.codes(this.M.Mqkv0, le, 0, d, 3 * d);
      var ke = new Float64Array(d), vv = new Float64Array(d);
      for (k = 0; k < d; k++) { ke[k] = Math.exp(dec(c[k])); vv[k] = dec(c[d + k]); }
      this.KE.push(ke); this.Vc.push(vv);
      return null;
    }
    for (var li = 0; li < this.L; li++) {
      var q = new Float64Array(d);
      if (li === 0) {
        c = this.codes(this.M.Mqkv0, le, 0, 0, 3 * d);
        var ke0 = new Float64Array(d), v0 = new Float64Array(d);
        for (k = 0; k < d; k++) { q[k] = dec(c[k]); ke0[k] = Math.exp(dec(c[d + k])); v0[k] = dec(c[2 * d + k]); }
        this.KE.push(ke0); this.Vc.push(v0);
      } else {
        c = this.codes(this.M["Mq" + li], le, 0, 0, d);
        for (k = 0; k < d; k++) q[k] = dec(c[k]);
      }
      var n = this.KE.length, o = new Float64Array(d), s = new Float64Array(n);
      for (h = 0; h < this.H; h++) {
        var a = h * this.dh, b = a + this.dh, m = -Infinity, t;
        for (t = 0; t < n; t++) {
          var acc = 0, KEt = this.KE[t];
          for (j = a; j < b; j++) acc += Math.log(KEt[j]) * q[j];
          s[t] = acc; if (acc > m) m = acc;
        }
        var Z = 0;
        for (t = 0; t < n; t++) {
          var w = Math.exp(s[t] - m); Z += w;
          var Vt = this.Vc[t];
          for (j = a; j < b; j++) o[j] += w * Vt[j];
        }
        for (j = a; j < b; j++) o[j] /= Z;
      }
      var ea = new Float64Array(d), Ha = 0;
      for (k = 0; k < d; k++) { ea[k] = Math.log(Math.exp(this.alpha.ao * o[k])); Ha += ea[k]; }
      c = this.codes(this.M["Mo" + li], ea, 49 * Ha, 0, d);
      for (k = 0; k < d; k++) x[k] += dec(c[k]);
      le = this.lnE(x);
      var F = this.M["Mf1" + li].R;
      c = this.codes(this.M["Mf1" + li], le, 0, 0, F);
      var ef = new Float64Array(F), Hf = 0;
      for (k = 0; k < F; k++) {
        var hv = dec(c[k]), g = hv / (1 + Math.exp(-GA * hv - GB * hv * hv * hv));
        ef[k] = Math.log(Math.exp(this.alpha.ff * g)); Hf += ef[k];
      }
      c = this.codes(this.M["Mf2" + li], ef, 49 * Hf, 0, d);
      for (k = 0; k < d; k++) x[k] += dec(c[k]);
      if (li + 1 < this.L) le = this.lnE(x);
    }
    le = this.lnE(x);
    return this.codes(this.M.Mh, le, 0, 0, this.V);
  };
  /* top-k como no Pocket Code: ignora <U>, <C>; ordem decrescente de código */
  P.topk = function (hc, k) {
    var ids = [];
    for (var i = 2; i < hc.length; i++) ids.push(i);
    ids.sort(function (a, b) { return hc[b] - hc[a] || a - b; });
    return ids.slice(0, k).map(function (i) { return { id: i, code: hc[i] }; });
  };
  /* probabilidades do modelo (softmax sobre todo o vocabulário, temperatura 1) */
  P.probs = function (hc) {
    var m = -Infinity, i, Z = 0, p = new Float64Array(hc.length);
    for (i = 2; i < hc.length; i++) if (hc[i] > m) m = hc[i];
    for (i = 2; i < hc.length; i++) { p[i] = Math.exp((hc[i] - m) / 10000); Z += p[i]; }
    for (i = 2; i < hc.length; i++) p[i] /= Z;
    return p;
  };
  P.sample = function (top, temperature, u) {
    if (temperature <= 0.05) return { id: top[0].id, weights: top.map(function (t, j) { return j === 0 ? 1 : 0; }) };
    var c0 = top[0].code, w = top.map(function (t) { return Math.exp((t.code - c0) / (10000 * temperature)); });
    var S = 0, j; for (j = 0; j < w.length; j++) S += w[j];
    var x = u * S, acc = 0;
    for (j = 0; j < w.length; j++) { acc += w[j]; if (x < acc) break; }
    if (j >= w.length) j = w.length - 1;
    return { id: top[j].id, weights: w.map(function (v) { return v / S; }) };
  };
  return Engine;
})();
if (typeof module !== "undefined") module.exports = CalEngine;
