"""Проверка тестовой отправки без Telegram и настоящих ключей."""
import sys
import json
from pathlib import Path
from email.parser import BytesParser
from email.policy import default
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools"))
import try_bot as bot


def update(uid, kind="private", nonce="test"):
    return {"message": {"chat": {"id": uid, "type": kind}, "from": {"id": uid, "is_bot": False},
                        "text": "/start " + nonce}}


assert bot.recipient([update(1), update(2, "channel"), update(3, nonce="wrong")], "test", 9) == 1
assert bot.recipient([update(1), update(2)], "test", 9) is None
assert bot.recipient([update(-4), update(3, "group")], "test", 9) is None
raw, mime = bot.multipart(123)
msg = BytesParser(policy=default).parsebytes(("Content-Type: " + mime + "\r\n\r\n").encode() + raw)
fields = {p.get_param("name", header="content-disposition"): p.get_payload(decode=True) for p in msg.iter_parts()}
assert fields["chat_id"] == b"123" and fields["picture"].startswith(b"\xff\xd8")
article = json.loads(fields["rich_message"])
assert article["media"][0] == {"id": "coast", "media": {"type": "photo", "media": "attach://picture"}}
assert all(x in article["html"] for x in ("<h1>", "<h2>", "<blockquote>", "<b>", "<a href=", "tg://photo?id=coast"))
for answer in ("нет", "ДА"):
    with patch.object(bot.sys.stdin, "isatty", return_value=True), patch.object(bot.getpass, "getpass", return_value="9:fake"), \
            patch.object(bot.webbrowser, "open"), patch.object(bot.secrets, "token_urlsafe", return_value="test"), \
            patch("builtins.input", side_effect=["", answer]), patch.object(bot, "call", side_effect=[
                {"username": "test", "id": 9}, {}, [update(1)], {"chat": {"id": 1}, "rich_message": {"blocks": [{}]}, "message_id": 1}
            ]) as api, patch("builtins.print"):
        bot.main()
        assert [c.args[1] for c in api.call_args_list] == ["getMe", "getWebhookInfo", "getUpdates"] + (["sendRichMessage"] if answer == "ДА" else [])
print("Bot pilot offline OK")
