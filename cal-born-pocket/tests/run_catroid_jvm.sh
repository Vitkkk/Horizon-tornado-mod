#!/usr/bin/env bash
# Executa o CAL-Born-Pocket-0.1.catrobat com o código OFICIAL do Catroid (Pocket Code) na JVM.
#
# Pré-requisitos: checkout de https://github.com/Catrobat/Catroid em $CATROID, Android SDK
# (platform 35) em $ANDROID_HOME e JDK 21. O teste adiciona apenas uma dependência de TESTE
# (kXML2, o parser XmlPull que o Android já traz embutido) — o app não é modificado.
#
# uso: tests/run_catroid_jvm.sh <dir_de_trabalho> <prompts.txt> [maxr] [clear=1] [stop_after=0] [temp=0]
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
WORK="$1"; PROMPTS="$2"; MAXR="${3:-24}"; CLEAR="${4:-1}"; STOP="${5:-0}"; TEMP="${6:-0}"
: "${CATROID:?defina CATROID=<checkout do Catroid>}"
: "${ANDROID_HOME:?defina ANDROID_HOME}"
rm -rf "$WORK/project"; mkdir -p "$WORK/project"
(cd "$WORK/project" && unzip -q "$HERE/dist/CAL-Born-Pocket-0.1.catrobat")
cp "$PROMPTS" "$WORK/prompts.txt"
T="$CATROID/catroid/src/test/java/org/catrobat/catroid/test/calborn"
mkdir -p "$T"; cp "$HERE"/tests/catroid_jvm/*.java "$T/"
grep -q "net.sf.kxml:kxml2" "$CATROID/catroid/build.gradle" || \
  sed -i "s|    testImplementation 'junit:junit:4.13.2'|    testImplementation 'junit:junit:4.13.2'\n    testImplementation 'net.sf.kxml:kxml2:2.3.0'|" "$CATROID/catroid/build.gradle"
cd "$CATROID"
INIT=()
[ -n "${GRADLE_INIT:-}" ] && INIT=(--init-script "$GRADLE_INIT")
CALBORN_DIR="$WORK" CALBORN_MAXR="$MAXR" CALBORN_CLEAR="$CLEAR" CALBORN_STOP_AFTER="$STOP" CALBORN_TEMP="$TEMP" \
  ./gradlew --no-daemon "${INIT[@]}" -q :catroid:testCatroidDebugUnitTest --rerun \
  --tests "org.catrobat.catroid.test.calborn.CalBornRunTest"
echo "resultado: $WORK/jvm_results.json"
