#!/bin/bash
# Запуск на Mac. Реквизиты вводятся без отображения и не сохраняются в репозитории.
set -eu
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-$HOME/.local/jdk}"
export PATH="$JAVA_HOME/bin:$PATH"
export TDLIB_DIR="${TDLIB_DIR:-$PWD/../../.worktrees/tdlib-official-android-build/official-jsonjava}"
if [[ -x "$HOME/.local/gradle/gradle-8.9/bin/gradle" ]]; then
  export GRADLE="$HOME/.local/gradle/gradle-8.9/bin/gradle"
fi
echo 'Используй только ключи этого приложения. Их можно извлечь из APK.'
read -rs -p 'App api_id: ' EDITOR_TG_ID
echo
read -rs -p 'App api_hash: ' EDITOR_TG_HASH
echo
[[ -n "$EDITOR_TG_ID" && -n "$EDITOR_TG_HASH" ]] || exit 1
export EDITOR_TG_ID EDITOR_TG_HASH
./build-apk.sh
echo "Готово: $PWD/app/build/outputs/apk/release/editor.apk"
