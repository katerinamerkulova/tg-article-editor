"""Установка секрета на VM. Запускается через connect.command."""
import http.client
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

def main():
    token = sys.stdin.read(256).strip()
    if not re.fullmatch(r'\d+:[\w-]{20,}', token, re.ASCII):
        sys.exit('Проверь формат токена.')
    def api(method):
        conn = http.client.HTTPSConnection('api.telegram.org', timeout=15)
        try:
            conn.request('GET', '/bot' + token + '/' + method)
            return json.loads(conn.getresponse().read())['result']
        finally:
            conn.close()
    bot = api('getMe')
    if api('getWebhookInfo')['url']:
        sys.exit('У бота уже есть webhook. Нужен отдельный бот редактора.')
    dest = Path('/etc/channel-editor/token')
    dest.parent.mkdir(mode=0o700, exist_ok=True)
    if dest.exists() and dest.read_text().split(':')[0] != str(bot['id']):
        sys.exit('Уже настроен другой бот. Замена отменена.')
    with tempfile.NamedTemporaryFile(dir=dest.parent, delete=False, mode='w') as f:
        f.write(token)
    os.replace(f.name, dest)
    drop = Path('/etc/systemd/system/channel-editor.service.d')
    drop.mkdir(exist_ok=True)
    (drop / 'credentials.conf').write_text('[Service]\nLoadCredential=token:/etc/channel-editor/token\n')
    subprocess.run(['systemctl','daemon-reload'], check=True)
    subprocess.run(['systemctl','restart' ,'channel-editor'], check=True)
    print('Настроен @' + bot['username'] + '. Отправь ему /start для получения кода редактора.')

if __name__ == '__main__':
    try:
        main()
    except Exception:
        sys.exit('Не удалось проверить токен или запустить сервис. Проверь токен и соединение.')
