#!/bin/bash
# Настройка отдельного бота редактора на VM без токена в аргументах и истории.
set -euo pipefail
set +x
read -rs -p 'Токен отдельного бота редактора из BotFather (ввод скрыт): ' token
echo
printf '%s' "$token" | ssh -T gcp-vm 'sudo -n python3 /opt/channel-editor/configure.py'
unset token
