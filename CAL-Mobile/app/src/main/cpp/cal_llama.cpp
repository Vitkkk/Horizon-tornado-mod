// CAL Mobile — ponte JNI para o llama.cpp.
//
// Baseado no exemplo oficial llama.cpp/examples/llama.android/lib/src/main/cpp/ai_chat.cpp
// (mesmas chamadas: llama_model_load_from_file, llama_init_from_model, common_batch,
// llama_process, common_sampler_*, common_chat_templates_*), reorganizado para:
//   * sessões por handle (o Kotlin controla a conversa e o histórico);
//   * prompt formatado pelo template Jinja embutido no GGUF (enable_thinking configurável);
//   * reuso do prefixo comum do KV cache entre turnos (só o trecho novo é processado);
//   * parâmetros de amostragem configuráveis (temperatura, top-k, top-p, min-p, repetição);
//   * nenhuma rotação silenciosa de contexto: ao lotar, a geração para e o Kotlin informa.
// Compila para Android (NDK) e para o host (testes JVM em Linux).

#include <jni.h>
#include <algorithm>
#include <atomic>
#include <cstdio>
#include <exception>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>
#include <unistd.h>

#include "chat.h"
#include "common.h"
#include "llama.h"
#include "sampling.h"

#ifdef __ANDROID__
#include <android/log.h>
#define CAL_TAG "CAL-native"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, CAL_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, CAL_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, CAL_TAG, __VA_ARGS__)
#else
#define LOGI(...) do { fprintf(stderr, "[CAL I] " __VA_ARGS__); fputc('\n', stderr); } while (0)
#define LOGW(...) do { fprintf(stderr, "[CAL W] " __VA_ARGS__); fputc('\n', stderr); } while (0)
#define LOGE(...) do { fprintf(stderr, "[CAL E] " __VA_ARGS__); fputc('\n', stderr); } while (0)
#endif

namespace {

enum StopReason { STOP_NONE = 0, STOP_EOG = 1, STOP_CTX_FULL = 2, STOP_ERROR = 3 };

std::mutex g_err_mutex;
std::string g_last_error;
std::atomic<bool> g_backend_ready{false};

void set_error(const std::string &e) {
    std::lock_guard<std::mutex> lk(g_err_mutex);
    g_last_error = e;
    LOGE("%s", e.c_str());
}

void log_callback(ggml_log_level level, const char *text, void * /*user*/) {
#ifdef __ANDROID__
    int prio = ANDROID_LOG_DEBUG;
    if (level == GGML_LOG_LEVEL_ERROR) prio = ANDROID_LOG_ERROR;
    else if (level == GGML_LOG_LEVEL_WARN) prio = ANDROID_LOG_WARN;
    else if (level == GGML_LOG_LEVEL_INFO) prio = ANDROID_LOG_INFO;
    __android_log_write(prio, "llama.cpp", text);
#else
    if (level == GGML_LOG_LEVEL_ERROR || level == GGML_LOG_LEVEL_WARN) fputs(text, stderr);
#endif
}

struct Session {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    common_batch batch;
    common_chat_templates_ptr templates;
    common_sampler *sampler = nullptr;
    common_params_sampling sparams;
    std::vector<llama_token> cached;   // tokens presentes no KV cache (seq 0), na ordem
    int n_ctx = 0;
    int n_batch = 512;
    int n_prompt = 0;
    int n_reused = 0;
    int stop_reason = STOP_NONE;
    std::string pending;               // bytes UTF-8 incompletos
    std::vector<llama_token> tail;     // últimos tokens gerados (depuração do fim da resposta)
};

constexpr size_t TAIL_MAX = 24;

void remember(Session *s, llama_token tok) {
    s->tail.push_back(tok);
    if (s->tail.size() > TAIL_MAX) s->tail.erase(s->tail.begin());
}

bool is_control(const llama_vocab *vocab, llama_token tok) {
    return (llama_vocab_get_attr(vocab, tok) & LLAMA_TOKEN_ATTR_CONTROL) != 0;
}

std::string jstr(JNIEnv *env, jstring s) {
    if (!s) return {};
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

// NewStringUTF exige "modified UTF-8"; montamos a String a partir de bytes UTF-8 padrão.
jstring to_jstring(JNIEnv *env, const std::string &utf8) {
    jbyteArray bytes = env->NewByteArray((jsize) utf8.size());
    env->SetByteArrayRegion(bytes, 0, (jsize) utf8.size(), (const jbyte *) utf8.data());
    jclass str_cls = env->FindClass("java/lang/String");
    jmethodID ctor = env->GetMethodID(str_cls, "<init>", "([BLjava/lang/String;)V");
    jstring enc = env->NewStringUTF("UTF-8");
    auto *res = (jstring) env->NewObject(str_cls, ctor, bytes, enc);
    env->DeleteLocalRef(bytes);
    env->DeleteLocalRef(enc);
    env->DeleteLocalRef(str_cls);
    return res;
}

// Quantos bytes do fim de s formam um caractere UTF-8 ainda incompleto.
size_t incomplete_utf8_tail(const std::string &s) {
    size_t n = s.size();
    for (size_t back = 1; back <= 4 && back <= n; back++) {
        unsigned char c = (unsigned char) s[n - back];
        if ((c & 0xC0) == 0x80) continue;        // byte de continuação
        size_t need = (c & 0x80) == 0 ? 1 : (c & 0xE0) == 0xC0 ? 2 : (c & 0xF0) == 0xE0 ? 3 : (c & 0xF8) == 0xF0 ? 4 : 1;
        return need > back ? back : 0;
    }
    return 0;
}

std::string json_escape(const std::string &s) {
    std::ostringstream o;
    for (unsigned char c : s) {
        switch (c) {
            case '"': o << "\\\""; break;
            case '\\': o << "\\\\"; break;
            case '\n': o << "\\n"; break;
            case '\r': o << "\\r"; break;
            case '\t': o << "\\t"; break;
            default:
                if (c < 0x20) { char b[8]; snprintf(b, sizeof b, "\\u%04x", c); o << b; }
                else o << c;
        }
    }
    return o.str();
}

std::string meta(const llama_model *m, const char *key) {
    char buf[512];
    int32_t n = llama_model_meta_val_str(m, key, buf, sizeof buf);
    return n >= 0 ? std::string(buf) : std::string();
}

void rebuild_sampler(Session *s) {
    if (s->sampler) common_sampler_free(s->sampler);
    s->sampler = common_sampler_init(s->model, s->sparams);
}

int decode_range(Session *s, const std::vector<llama_token> &toks, size_t from, bool want_last_logit) {
    for (size_t i = from; i < toks.size(); i += (size_t) s->n_batch) {
        size_t end = std::min(toks.size(), i + (size_t) s->n_batch);
        s->batch.clear();
        for (size_t j = i; j < end; j++) {
            bool out = want_last_logit && j == toks.size() - 1;
            s->batch.add(toks[j], (llama_pos) j, 0, out);
        }
        int rc = llama_process(s->ctx, LLAMA_PROCESS_TYPE_DECODE, s->batch.get());
        if (rc != 0) return rc;
    }
    return 0;
}

}  // namespace

#define JNI_FN(name) Java_lab_cal_mobile_inference_LlamaNative_##name

extern "C" {

JNIEXPORT void JNICALL JNI_FN(backendInit)(JNIEnv *env, jclass, jstring jlibdir) {
    if (g_backend_ready.exchange(true)) return;
    llama_log_set(log_callback, nullptr);
    std::string dir = jstr(env, jlibdir);
    if (!dir.empty()) {
        LOGI("carregando backends de %s", dir.c_str());
        ggml_backend_load_all_from_path(dir.c_str());
    } else {
        ggml_backend_load_all();
    }
    llama_backend_init();
}

JNIEXPORT jstring JNICALL JNI_FN(systemInfo)(JNIEnv *env, jclass) {
    return to_jstring(env, llama_print_system_info());
}

JNIEXPORT jstring JNICALL JNI_FN(lastError)(JNIEnv *env, jclass) {
    std::lock_guard<std::mutex> lk(g_err_mutex);
    return to_jstring(env, g_last_error);
}

JNIEXPORT jlong JNICALL JNI_FN(loadModel)(JNIEnv *env, jclass, jstring jpath, jboolean use_mmap) {
    std::string path = jstr(env, jpath);
    if (access(path.c_str(), R_OK) != 0) {
        set_error("arquivo de modelo inacessível: " + path);
        return 0;
    }
    llama_model_params mp = llama_model_default_params();
    mp.load_mode = use_mmap ? LLAMA_LOAD_MODE_MMAP : LLAMA_LOAD_MODE_NONE;
    llama_model *model = nullptr;
    try {
        model = llama_model_load_from_file(path.c_str(), mp);
    } catch (const std::exception &e) {
        set_error(std::string("exceção ao carregar: ") + e.what());
        return 0;
    }
    if (!model) {
        set_error("llama.cpp recusou o arquivo (GGUF inválido, corrompido ou arquitetura não suportada)");
        return 0;
    }
    return (jlong) model;
}

JNIEXPORT void JNICALL JNI_FN(freeModel)(JNIEnv *, jclass, jlong handle) {
    if (handle) llama_model_free((llama_model *) handle);
}

JNIEXPORT jstring JNICALL JNI_FN(modelInfoJson)(JNIEnv *env, jclass, jlong handle) {
    auto *m = (llama_model *) handle;
    if (!m) return to_jstring(env, "{}");
    char desc[256];
    llama_model_desc(m, desc, sizeof desc);
    const llama_vocab *vocab = llama_model_get_vocab(m);
    const char *tmpl = llama_model_chat_template(m, nullptr);
    std::ostringstream o;
    o << "{\"desc\":\"" << json_escape(desc) << "\""
      << ",\"architecture\":\"" << json_escape(meta(m, "general.architecture")) << "\""
      << ",\"name\":\"" << json_escape(meta(m, "general.name")) << "\""
      << ",\"file_type\":\"" << json_escape(meta(m, "general.file_type")) << "\""
      << ",\"n_params\":" << llama_model_n_params(m)
      << ",\"size_bytes\":" << llama_model_size(m)
      << ",\"n_ctx_train\":" << llama_model_n_ctx_train(m)
      << ",\"n_layer\":" << llama_model_n_layer(m)
      << ",\"n_embd\":" << llama_model_n_embd(m)
      << ",\"n_head\":" << llama_model_n_head(m)
      << ",\"n_head_kv\":" << llama_model_n_head_kv(m)
      << ",\"n_vocab\":" << llama_vocab_n_tokens(vocab)
      << ",\"has_chat_template\":" << (tmpl ? "true" : "false")
      << "}";
    return to_jstring(env, o.str());
}

JNIEXPORT jintArray JNICALL JNI_FN(tokenize)(JNIEnv *env, jclass, jlong handle, jstring jtext,
                                             jboolean add_special, jboolean parse_special) {
    auto *m = (llama_model *) handle;
    std::vector<llama_token> toks;
    if (m) toks = common_tokenize(llama_model_get_vocab(m), jstr(env, jtext), add_special, parse_special);
    jintArray arr = env->NewIntArray((jsize) toks.size());
    if (!toks.empty()) env->SetIntArrayRegion(arr, 0, (jsize) toks.size(), (const jint *) toks.data());
    return arr;
}

JNIEXPORT jlong JNICALL JNI_FN(createSession)(JNIEnv *, jclass, jlong handle, jint n_ctx, jint n_threads, jint n_batch) {
    auto *m = (llama_model *) handle;
    if (!m) { set_error("modelo não carregado"); return 0; }
    auto *s = new Session();
    s->model = m;
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = (uint32_t) n_ctx;
    cp.n_batch = (uint32_t) n_batch;
    cp.n_ubatch = (uint32_t) n_batch;
    int threads = n_threads > 0 ? n_threads : std::max(2, std::min(4, (int) sysconf(_SC_NPROCESSORS_ONLN) - 2));
    cp.n_threads = threads;
    cp.n_threads_batch = threads;
    s->ctx = llama_init_from_model(m, cp);
    if (!s->ctx) {
        set_error("falha ao criar o contexto (memória insuficiente para n_ctx=" + std::to_string(n_ctx) + "?)");
        delete s;
        return 0;
    }
    s->n_ctx = (int) llama_n_ctx(s->ctx);
    s->n_batch = n_batch;
    s->batch = common_batch(s->ctx);
    try {
        s->templates = common_chat_templates_init(m, "");
    } catch (const std::exception &e) {
        LOGW("template de chat indisponível: %s", e.what());
    }
    s->sparams.temp = 0.7f;
    rebuild_sampler(s);
    LOGI("sessão criada: n_ctx=%d threads=%d", s->n_ctx, threads);
    return (jlong) s;
}

JNIEXPORT void JNICALL JNI_FN(freeSession)(JNIEnv *, jclass, jlong h) {
    auto *s = (Session *) h;
    if (!s) return;
    if (s->sampler) common_sampler_free(s->sampler);
    s->templates.reset();
    s->batch = common_batch();
    if (s->ctx) llama_free(s->ctx);
    delete s;
}

JNIEXPORT void JNICALL JNI_FN(setSampling)(JNIEnv *, jclass, jlong h, jfloat temp, jint top_k, jfloat top_p,
                                           jfloat min_p, jfloat repeat_penalty, jint repeat_last_n, jint seed) {
    auto *s = (Session *) h;
    if (!s) return;
    s->sparams = common_params_sampling();
    s->sparams.temp = temp;
    s->sparams.top_k = top_k;
    s->sparams.top_p = top_p;
    s->sparams.min_p = min_p;
    s->sparams.penalty_repeat = repeat_penalty;
    s->sparams.penalty_last_n = repeat_last_n;
    if (seed >= 0) s->sparams.seed = (uint32_t) seed;
    rebuild_sampler(s);
}

// roles[i]/contents[i] -> prompt formatado pelo template do próprio GGUF (Jinja).
JNIEXPORT jstring JNICALL JNI_FN(formatChat)(JNIEnv *env, jclass, jlong h, jobjectArray jroles, jobjectArray jcontents,
                                            jboolean add_generation_prompt, jboolean enable_thinking) {
    auto *s = (Session *) h;
    if (!s) return nullptr;
    common_chat_templates_inputs in;
    jsize n = env->GetArrayLength(jroles);
    for (jsize i = 0; i < n; i++) {
        common_chat_msg msg;
        auto r = (jstring) env->GetObjectArrayElement(jroles, i);
        auto c = (jstring) env->GetObjectArrayElement(jcontents, i);
        msg.role = jstr(env, r);
        msg.content = jstr(env, c);
        env->DeleteLocalRef(r);
        env->DeleteLocalRef(c);
        in.messages.push_back(msg);
    }
    in.add_generation_prompt = add_generation_prompt;
    in.enable_thinking = enable_thinking;
    if (!s->templates) {
        set_error("modelo sem template de chat");
        return nullptr;
    }
    for (bool jinja : {true, false}) {
        try {
            in.use_jinja = jinja;
            auto params = common_chat_templates_apply(s->templates.get(), in);
            return to_jstring(env, params.prompt.str());
        } catch (const std::exception &e) {
            LOGW("template (jinja=%d) falhou: %s", (int) jinja, e.what());
            set_error(std::string("template de chat falhou: ") + e.what());
        }
    }
    return nullptr;
}

// Processa o prompt completo reaproveitando o prefixo já presente no KV cache.
// Retorna o nº de tokens do prompt (>0) ou um código negativo de erro.
JNIEXPORT jint JNICALL JNI_FN(prefill)(JNIEnv *env, jclass, jlong h, jstring jprompt) {
    auto *s = (Session *) h;
    if (!s) return -1;
    s->stop_reason = STOP_NONE;
    s->pending.clear();
    std::vector<llama_token> toks = common_tokenize(s->ctx, jstr(env, jprompt), true, true);
    if (toks.empty()) { set_error("prompt vazio"); return -1; }
    if ((int) toks.size() >= s->n_ctx) {
        set_error("prompt com " + std::to_string(toks.size()) + " tokens não cabe no contexto de " + std::to_string(s->n_ctx));
        return -2;
    }
    size_t common_n = 0;
    while (common_n < s->cached.size() && common_n < toks.size() && s->cached[common_n] == toks[common_n]) common_n++;
    if (common_n == toks.size()) common_n--;   // precisamos dos logits do último token
    llama_memory_t mem = llama_get_memory(s->ctx);
    if (!llama_memory_seq_rm(mem, 0, (llama_pos) common_n, -1)) {
        llama_memory_clear(mem, false);
        common_n = 0;
    }
    s->cached.assign(toks.begin(), toks.begin() + (long) common_n);
    int rc = decode_range(s, toks, common_n, true);
    if (rc != 0) {
        set_error("llama_process falhou no prompt (código " + std::to_string(rc) + ")");
        llama_memory_clear(mem, false);
        s->cached.clear();
        return -3;
    }
    s->cached = toks;
    s->n_prompt = (int) toks.size();
    s->n_reused = (int) common_n;
    common_sampler_reset(s->sampler);
    s->tail.clear();
    // Histórico da penalidade de repetição: só texto. Os tokens de controle do template
    // (<|im_start|>, <|im_end|> ...) ficam de fora; senão o próprio token de fim de turno,
    // presente no prompt, era penalizado e o modelo seguia escrevendo até o limite.
    const llama_vocab *vocab = llama_model_get_vocab(s->model);
    size_t hist = std::min(toks.size(), (size_t) std::max(0, s->sparams.penalty_last_n));
    for (size_t i = toks.size() - hist; i < toks.size(); i++) {
        if (!is_control(vocab, toks[i])) common_sampler_accept(s->sampler, toks[i], false);
    }
    return (jint) toks.size();
}

// Próximo pedaço de texto; null quando a geração termina (ver stopReason()).
JNIEXPORT jstring JNICALL JNI_FN(nextToken)(JNIEnv *env, jclass, jlong h) {
    auto *s = (Session *) h;
    if (!s) return nullptr;
    if ((int) s->cached.size() >= s->n_ctx) {
        s->stop_reason = STOP_CTX_FULL;
        return nullptr;
    }
    llama_token tok;
    try {
        tok = common_sampler_sample(s->sampler, s->ctx, -1);
    } catch (const std::exception &e) {
        set_error(std::string("falha na amostragem: ") + e.what());
        s->stop_reason = STOP_ERROR;
        return nullptr;
    }
    remember(s, tok);
    // Fim do turno: qualquer token EOG (<|im_end|>, <|endoftext|> ...) ou qualquer outro token de
    // controle (ex.: <|im_start|> abrindo um turno novo). Tokens de controle nunca são texto da
    // resposta (seriam exibidos vazios), então parar neles não perde nada.
    const llama_vocab *vocab = llama_model_get_vocab(s->model);
    if (llama_vocab_is_eog(vocab, tok) || is_control(vocab, tok)) {
        s->stop_reason = STOP_EOG;
        return nullptr;
    }
    common_sampler_accept(s->sampler, tok, true);
    s->batch.clear();
    s->batch.add(tok, (llama_pos) s->cached.size(), 0, true);
    if (llama_process(s->ctx, LLAMA_PROCESS_TYPE_DECODE, s->batch.get()) != 0) {
        set_error("llama_process falhou durante a geração");
        s->stop_reason = STOP_ERROR;
        return nullptr;
    }
    s->cached.push_back(tok);
    s->pending += common_token_to_piece(s->ctx, tok, false);
    size_t tail = incomplete_utf8_tail(s->pending);
    std::string ready = s->pending.substr(0, s->pending.size() - tail);
    s->pending.erase(0, s->pending.size() - tail);
    return to_jstring(env, ready);
}

// Últimos tokens da geração mais recente, com os especiais visíveis: "texto⟨151645 <|im_end|>⟩".
JNIEXPORT jstring JNICALL JNI_FN(debugTail)(JNIEnv *env, jclass, jlong h) {
    auto *s = (Session *) h;
    if (!s) return to_jstring(env, "");
    const llama_vocab *vocab = llama_model_get_vocab(s->model);
    std::string out;
    for (llama_token t : s->tail) {
        std::string piece = common_token_to_piece(s->ctx, t, true);
        if (is_control(vocab, t) || llama_vocab_is_eog(vocab, t)) out += "⟨" + std::to_string(t) + " " + piece + "⟩";
        else out += piece;
    }
    // não devolve UTF-8 cortado (o início da janela pode cair no meio de um caractere)
    size_t start = 0;
    while (start < out.size() && (((unsigned char) out[start]) & 0xC0) == 0x80) start++;
    out = out.substr(start);
    out.resize(out.size() - incomplete_utf8_tail(out));
    return to_jstring(env, out);
}

JNIEXPORT jint JNICALL JNI_FN(stopReason)(JNIEnv *, jclass, jlong h) {
    auto *s = (Session *) h;
    return s ? s->stop_reason : STOP_ERROR;
}

JNIEXPORT jint JNICALL JNI_FN(tokensInContext)(JNIEnv *, jclass, jlong h) {
    auto *s = (Session *) h;
    return s ? (jint) s->cached.size() : 0;
}

JNIEXPORT jint JNICALL JNI_FN(reusedTokens)(JNIEnv *, jclass, jlong h) {
    auto *s = (Session *) h;
    return s ? s->n_reused : 0;
}

JNIEXPORT jint JNICALL JNI_FN(contextSize)(JNIEnv *, jclass, jlong h) {
    auto *s = (Session *) h;
    return s ? s->n_ctx : 0;
}

JNIEXPORT void JNICALL JNI_FN(clearCache)(JNIEnv *, jclass, jlong h) {
    auto *s = (Session *) h;
    if (!s) return;
    llama_memory_clear(llama_get_memory(s->ctx), false);
    s->cached.clear();
}

}  // extern "C"
