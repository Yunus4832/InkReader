#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")/.."
sdk=${ANDROID_HOME:-$HOME/Android/Sdk}
if [[ ! -f build/pdf.jar || ! -f build/local/yunus/ink/R.java ]]; then
  ./build.sh
fi
classes=$(mktemp -d build/check.XXXXXXXX)
trap 'rm -r -- "$classes"' EXIT
cp="$sdk/platforms/android-36/android.jar:build/pdf.jar"
javac --release 11 -encoding UTF-8 -cp "$cp" -d "$classes" \
  src/*.java build/local/yunus/ink/R.java tests/*.java
for suite in RegressionTest CollapseTest; do
  java -cp "$classes:$cp" "local.yunus.ink.$suite"
done
