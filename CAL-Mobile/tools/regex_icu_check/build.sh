#!/usr/bin/env bash
# Compila o verificador de regex com o ICU do sistema (Debian/Ubuntu: pacote libicu74 ou outro).
set -euo pipefail
cd "$(dirname "$0")"
LIB=$( (ls /usr/lib/*/libicui18n.so.* /usr/lib/libicui18n.so.* 2>/dev/null || true) | grep -E "so\.[0-9]+$" | head -1)
[ -n "$LIB" ] || { echo "ICU não encontrado" >&2; exit 1; }
VER=${LIB##*.so.}
cc -O2 -DICU_V="$VER" -o icu_regex_check icu_regex_check.c -l:libicui18n.so."$VER" -l:libicuuc.so."$VER"
echo "$PWD/icu_regex_check (ICU $VER)"
