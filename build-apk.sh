#!/bin/bash
# Локальная подпись одним ключом для последующих обновлений.
set -eu
umask 077
cd "$(dirname "$0")"
keys="$HOME/.android/tg-article-editor"
mkdir -p "$keys"
sdk=${ANDROID_HOME:-$HOME/Library/Android/sdk}
bt="$sdk/build-tools/34.0.0"
if [[ ! -e "$keys/release.p12" && ! -e "$keys/password" ]]; then
  openssl rand -hex 32 > "$keys/password"
  keytool -genkeypair -alias editor -keystore "$keys/release.p12" -storetype PKCS12 -storepass:file "$keys/password" -keypass:file "$keys/password" -keyalg RSA -keysize 3072 -validity 12000 -dname "CN=Article Editor for TG"
fi
"${GRADLE:-./gradlew}" --no-configuration-cache --no-build-cache assembleRelease "-PofficialTdlibDir=${TDLIB_DIR:?Set TDLIB_DIR}"
out=app/build/outputs/apk/release
"$bt/zipalign" -p -f 4 "$out/app-release-unsigned.apk" "$out/aligned.apk"
"$bt/apksigner" sign --ks "$keys/release.p12" --ks-pass "file:$keys/password" --out "$out/editor.apk" "$out/aligned.apk"
"$bt/apksigner" verify --verbose "$out/editor.apk"
unzip -Z1 "$out/editor.apk" | grep 'lib/.*/libtdjsonjava.so'
