"""Разовая проверка статьи в личном чате с отдельным тестовым ботом."""
import getpass
import http.client
import json
import re
import secrets
import sys
import webbrowser
from pathlib import Path
from urllib.parse import quote

HERE = Path(__file__).resolve().parent


def article():
    page = (HERE.parent / "docs/story.html").read_text(encoding="utf-8")
    body = page[page.index("<h1>"):page.rindex("<small>")].strip()
    body, count = re.subn(r'<img src="coast.svg"[^>]*>', '<img src="tg://photo?id=coast"/>', body)
    if count != 1:
        raise ValueError("Проверь иллюстрацию примера")
    body = body.replace("/wiki/Маяк", "/wiki/" + quote("Маяк"))
    body = body.replace("двадцать минут.", "<b>двадцать минут.</b>")
    return dict(html=body, media=[dict(id="coast", media=dict(type="photo", media="attach://picture"))])


def multipart(chat):
    if type(chat) is not int or chat <= 0:
        raise ValueError("Только личный чат")
    boundary = secrets.token_hex(24)
    data = bytearray()
    fields = {"chat_id": str(chat).encode(), "rich_message": json.dumps(article(), ensure_ascii=False).encode(),
              "disable_notification": b"true", "picture": (HERE / "coast.jpg").read_bytes()}
    for name, value in fields.items():
        header = f'--{boundary}\r\nContent-Disposition: form-data; name="{name}"'
        if name == "picture":
            header += '; filename="coast.jpg"\r\nContent-Type: image/jpeg'
        data.extend((header + "\r\n\r\n").encode() + value + b"\r\n")
    data.extend(f"--{boundary}--\r\n".encode())
    return bytes(data), "multipart/form-data; boundary=" + boundary


def call(token, method, payload=(b"{}", "application/json")):
    # Не следуем перенаправлениям и не печатаем URL, токен или содержимое обновлений.
    conn = http.client.HTTPSConnection("api.telegram.org", timeout=30)
    try:
        conn.request("POST", "/bot" + token + "/" + method, payload[0], {"Content-Type": payload[1]})
        response = conn.getresponse()
        result = json.loads(response.read())
        if not result.get("ok"):
            reason = str(result.get("description", "")).replace(token, "[скрыто]")
            raise RuntimeError(f"{method}, HTTP {response.status}. {reason[:180]}")
        return result["result"]
    finally:
        conn.close()


def recipient(updates, nonce, bot_id):
    found = set()
    for update in updates:
        msg = update.get("message", {})
        user, chat = msg.get("from", {}), msg.get("chat", {})
        if (msg.get("text") == "/start " + nonce and chat.get("type") == "private"
                and not user.get("is_bot", True) and user.get("id") == chat.get("id")
                and chat.get("id", 0) > 0 and chat["id"] != bot_id):
            found.add(chat["id"])
    return next(iter(found)) if len(found) == 1 else None


def main():
    if not sys.stdin.isatty():
        raise RuntimeError("Запусти в Терминале на Mac.")
    token = getpass.getpass("Токен отдельного бота из BotFather (ввод скрыт): ").strip()
    if not re.fullmatch(r"[0-9]+:[A-Za-z0-9_-]+", token):
        raise RuntimeError("Проверь формат токена.")
    bot = call(token, "getMe")
    if call(token, "getWebhookInfo").get("url"):
        raise RuntimeError("Бот уже подключён к серверу. Используй отдельного тестового бота.")
    nonce = secrets.token_urlsafe(18)
    url = f"https://t.me/{bot['username']}?start={nonce}"
    print("Открой ссылку в своём Telegram и нажми «Запустить». Ссылку никому не пересылай.\n" + url)
    webbrowser.open(url)
    while True:
        input("После запуска бота нажми Enter. Для выхода Ctrl+C. ")
        # Без offset и allowed_updates. Не подтверждаем чужие события и не меняем настройки.
        chat = recipient(call(token, "getUpdates"), nonce, bot["id"])
        if chat:
            break
        print("Не вижу уникальный /start. Открой ссылку выше в личном чате с новым ботом.")
    print(f"От @{bot['username']} в личный чат {chat} уйдёт одна демостатья «До маяка пешком» с иллюстрацией. В каналы ничего не отправится.")
    if input("Если это твой чат, введи ДА для отправки: ").strip() != "ДА":
        print("Отменено.")
        return
    message = call(token, "sendRichMessage", multipart(chat))
    blocks = message.get("rich_message", {}).get("blocks", [])
    if message.get("chat", {}).get("id") != chat or not blocks:
        raise RuntimeError("Telegram ответил, но формат статьи не подтверждён. Проверь чат.")
    print(f"Telegram подтвердил статью. Блоков: {len(blocks)}. Сообщение №{message['message_id']}.")
    print("Проверь фото, цитату и ссылку. При пересылке в свой пустой тестовый канал проверь возможность скрыть автора и изменить текст до публикации.")


if __name__ == "__main__":
    try:
        main()
    except (KeyboardInterrupt, EOFError):
        sys.exit("Остановлено. Если отправка уже началась, проверь чат.")
    except RuntimeError as error:
        sys.exit(str(error))
    except Exception as error:
        sys.exit(f"Ошибка {type(error).__name__}. Проверь соединение и чат. Повторной отправки не было.")
