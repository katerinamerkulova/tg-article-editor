#!/bin/bash
# Установка на VM из каталога relay.
set -eu
install -d -m755 /opt/channel-editor
install -m644 server.py configure.py /opt/channel-editor/
install -m644 channel-editor.service /etc/systemd/system/
install -m644 editor.caddy /etc/caddy/channel-editor.caddy
line='import /etc/caddy/channel-editor.caddy'
if ! grep -Fxq "$line" /etc/caddy/Caddyfile; then
  printf '\n%s\n' "$line" >> /etc/caddy/Caddyfile
fi
caddy validate --config /etc/caddy/Caddyfile >/dev/null
systemctl daemon-reload
systemctl enable channel-editor
systemctl restart channel-editor
systemctl reload caddy
