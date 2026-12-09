#!/bin/bash
# После сборки release. ANDROID_SERIAL должен указывать на тестовый эмулятор.
set -eu
cd "$(dirname "$0")/.."
sdk=${ANDROID_HOME:-$HOME/Library/Android/sdk}
adb="$sdk/platform-tools/adb"
: "${ANDROID_SERIAL:?Укажи тестовый эмулятор}"
tmp=$(mktemp -d)
stdlib=$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotlin-stdlib" -name kotlin-stdlib-1.9.24.jar | head -1)
android="$sdk/platforms/android-34/android.jar"
javac --release 8 -cp "$android:$stdlib:app/build/tmp/kotlin-classes/release" -d "$tmp" tests/ArticleTest.java
"$sdk/build-tools/34.0.0/d8" --min-api 26 --lib "$android" --classpath "$stdlib" --classpath app/build/tmp/kotlin-classes/release --output "$tmp/check.jar" "$tmp/org/channeleditor/ArticleTest.class"
"$adb" push "$tmp/check.jar" /data/local/tmp/editor-check.jar
"$adb" push app/build/outputs/apk/release/editor.apk /data/local/tmp/editor-check.apk
"$adb" shell 'chmod 444 /data/local/tmp/editor-check.{jar,apk}; CLASSPATH=/data/local/tmp/editor-check.jar:/data/local/tmp/editor-check.apk app_process /system/bin org.channeleditor.ArticleTest'
