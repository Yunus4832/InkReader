#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")"

sdk=${ANDROID_HOME:-$HOME/Android/Sdk}
export PATH="$sdk/build-tools/36.1.0:$PATH"
jar="$sdk/platforms/android-36/android.jar"
mkdir -p build
# 仅传入本次编译的 class，避免删除或改名的类继续进入 APK。
classes=$(mktemp -d build/classes.XXXXXXXX)
trap 'rm -r -- "$classes"' EXIT

# 只打包 PDFBox 的 Java 类，用于读取 PDF 大纲。
if ! test -f build/pdf.aar; then
  curl -fsSL https://repo.maven.apache.org/maven2/com/tom-roush/pdfbox-android/2.0.27.0/pdfbox-android-2.0.27.0.aar \
    -o build/pdf.aar
fi
echo "30277f879cfd571db2a137582c95516a0d4ea6778e945519bc58ca93d57d88c7  build/pdf.aar" | sha256sum -c -
unzip -p build/pdf.aar classes.jar >build/pdf.jar

# 先链接资源，生成 Java 编译需要的 R.java。
aapt2 compile --dir res -o build/resources.zip
aapt2 link -A assets -I "$jar" --manifest AndroidManifest.xml \
  -o build/base.apk build/resources.zip --java build

javac --release 11 -encoding UTF-8 -cp "$jar:build/pdf.jar" \
  -d "$classes" src/*.java build/local/yunus/ink/R.java
d8 --lib "$jar" --min-api 28 --output build \
  build/pdf.jar "$classes"/local/yunus/ink/*.class
(
  cd build
  zip -q base.apk classes.dex
)

# 先对齐再签名。复用同一把调试密钥，才能覆盖安装并保留书架和阅读进度。
zipalign -f 4 build/base.apk build/aligned.apk
if ! test -f debug.jks; then
  keytool -genkeypair -keystore debug.jks -storepass android \
    -alias debug -keyalg RSA -dname CN=InkDebug -validity 3650
fi
apksigner sign --ks debug.jks --ks-pass pass:android \
  --out Ink.apk build/aligned.apk
apksigner verify Ink.apk
