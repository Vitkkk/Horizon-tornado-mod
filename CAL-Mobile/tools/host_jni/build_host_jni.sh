#!/usr/bin/env bash
# Compila o MESMO app/src/main/cpp/cal_llama.cpp do app para o Linux do host, contra o MESMO
# llama.cpp fixado em third_party/llama.cpp. Serve para os testes JVM com inferência real
# (NativeInferenceHostTest e AcceptanceFlowHostTest). Não substitui o teste no aparelho.
#
# Uso:  tools/host_jni/build_host_jni.sh [pasta_de_saida]
# Saída: <pasta>/libcal_llama.so  (+ llama-simple e llama-quantize em <pasta>/llama/bin)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
LLAMA="$ROOT/third_party/llama.cpp"
OUT="${1:-$ROOT/build/host-jni}"
[ -f "$LLAMA/CMakeLists.txt" ] || { echo "rode: git submodule update --init CAL-Mobile/third_party/llama.cpp" >&2; exit 1; }
JDK="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}"
[ -f "$JDK/include/jni.h" ] || { echo "jni.h não encontrado: defina JAVA_HOME para um JDK 17+" >&2; exit 1; }

cmake -S "$LLAMA" -B "$OUT/llama" -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=ON \
  -DLLAMA_BUILD_COMMON=ON -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=ON -DLLAMA_BUILD_TOOLS=ON \
  -DLLAMA_BUILD_SERVER=OFF -DLLAMA_OPENSSL=OFF
cmake --build "$OUT/llama" -j"$(nproc)" --target llama llama-common llama-simple llama-quantize

g++ -std=c++17 -O2 -fPIC -shared -o "$OUT/libcal_llama.so" "$ROOT/app/src/main/cpp/cal_llama.cpp" \
  -I"$LLAMA/include" -I"$LLAMA/common" -I"$LLAMA/ggml/include" -I"$LLAMA/ggml/src" -I"$LLAMA" \
  -I"$JDK/include" -I"$JDK/include/linux" \
  -L"$OUT/llama/bin" -lllama -lllama-common -lggml -lggml-base -Wl,-rpath,"$OUT/llama/bin"

echo "pronto. Para os testes:"
echo "  export CAL_HOST_JNI=$OUT/libcal_llama.so"
