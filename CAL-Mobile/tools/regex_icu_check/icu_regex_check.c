/*
 * Compila e executa expressões regulares com o ICU, o mesmo motor que o java.util.regex do Android
 * usa por baixo. Serve para pegar regex que funcionam na JVM (testes) mas quebram no celular.
 *
 * Entrada (stdin), uma por linha, separada por TAB:  flags  padrão  [texto  esperado(0|1)]
 *   flags: "i" (sem diferenciar maiúsculas) ou "-"
 * Saída: uma linha por entrada (OK / ERRO-COMPILACAO / DIVERGE) e código de saída != 0 se houver falha.
 *
 * Os cabeçalhos do ICU não são necessários: as funções são declaradas aqui com o sufixo de versão.
 * Compilar:  cc -O2 -o icu_regex_check icu_regex_check.c -l:libicui18n.so.74 -l:libicuuc.so.74
 */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifndef ICU_V
#define ICU_V 74
#endif
#define CAT2(a, b) a##b
#define CAT(a, b) CAT2(a, b)
#define V(name) CAT(name##_, ICU_V)

typedef uint16_t UChar;
typedef int UErrorCode;
typedef int8_t UBool;
typedef struct URegularExpression URegularExpression;
typedef struct { int32_t line, offset; UChar pre[16], post[16]; } UParseError;

URegularExpression *V(uregex_open)(const UChar *, int32_t, uint32_t, UParseError *, UErrorCode *);
void V(uregex_close)(URegularExpression *);
void V(uregex_setText)(URegularExpression *, const UChar *, int32_t, UErrorCode *);
UBool V(uregex_find)(URegularExpression *, int32_t, UErrorCode *);
UChar *V(u_strFromUTF8)(UChar *, int32_t, int32_t *, const char *, int32_t, UErrorCode *);
const char *V(u_errorName)(UErrorCode);

#define UREGEX_CASE_INSENSITIVE 2

static UChar *utf16(const char *s, int32_t *len) {
    UErrorCode st = 0;
    int32_t n = 0;
    V(u_strFromUTF8)(NULL, 0, &n, s, -1, &st);
    st = 0;
    UChar *buf = calloc((size_t) n + 1, sizeof(UChar));
    V(u_strFromUTF8)(buf, n + 1, len, s, -1, &st);
    return buf;
}

int main(void) {
    char line[65536];
    int fails = 0, total = 0;
    while (fgets(line, sizeof line, stdin)) {
        line[strcspn(line, "\r\n")] = 0;
        if (!*line) continue;
        char *f[4] = {0};
        int k = 0;
        for (char *p = line; k < 4; k++) {
            f[k] = p;
            char *t = strchr(p, '\t');
            if (!t) break;
            *t = 0;
            p = t + 1;
        }
        total++;
        uint32_t flags = (f[0] && strchr(f[0], 'i')) ? UREGEX_CASE_INSENSITIVE : 0;
        int32_t plen = 0;
        UChar *pat = utf16(f[1], &plen);
        UErrorCode st = 0;
        UParseError pe;
        URegularExpression *re = V(uregex_open)(pat, plen, flags, &pe, &st);
        if (st > 0) {
            printf("ERRO-COMPILACAO\t%s (posição %d)\t%s\n", V(u_errorName)(st), pe.offset, f[1]);
            fails++;
        } else if (f[2] && f[3]) {
            int32_t tlen = 0;
            UChar *txt = utf16(f[2], &tlen);
            V(uregex_setText)(re, txt, tlen, &st);
            int found = V(uregex_find)(re, 0, &st) ? 1 : 0;
            int want = atoi(f[3]);
            if (found != want) { printf("DIVERGE\tesperado %d, ICU deu %d\t%s\t%s\n", want, found, f[1], f[2]); fails++; }
            else printf("OK\t%d\t%.60s\n", found, f[2]);
            free(txt);
        } else {
            printf("OK\tcompila\t%.80s\n", f[1]);
        }
        if (re) V(uregex_close)(re);
        free(pat);
    }
    printf("TOTAL %d, FALHAS %d\n", total, fails);
    return fails ? 1 : 0;
}
