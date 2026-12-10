"""Передача статьи только в привязанный личный чат. Текст и фото живут в памяти."""
import hashlib
import html
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import sqlite3
import struct
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit

LIMIT = 24 * 1024 * 1024
DB = 'links.sqlite'
TOKEN = ''
USERNAME = ''
last_poll = 0
sending = threading.BoundedSemaphore(1)
tags = {'bold':'b', 'italic':'i', 'mono':'code', 'strike':'s', 'underline':'u'}


def check(ok):
    if not ok:
        raise ValueError()


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()


def init():
    with sqlite3.connect(DB) as db:
        db.executescript('''
        CREATE TABLE IF NOT EXISTS links(key TEXT PRIMARY KEY, kind TEXT, chat INTEGER, expires INTEGER);
        CREATE INDEX IF NOT EXISTS by_chat ON links(chat);
        CREATE TABLE IF NOT EXISTS seen(key TEXT PRIMARY KEY, expires INTEGER, chat INTEGER);
        CREATE TABLE IF NOT EXISTS cursor(id INTEGER PRIMARY KEY, value INTEGER);
        ''')


def issue(chat):
    check(type(chat) is int and chat > 0)
    code = secrets.token_hex(7)
    with sqlite3.connect(DB) as db:
        db.execute("DELETE FROM links WHERE chat=? AND kind='code'", (chat,))
        db.execute("INSERT INTO links VALUES (?,'code',?,?)", (digest(code), chat, int(time.time())+300))
    return code


def pair(code):
    key = secrets.token_urlsafe(32)
    with sqlite3.connect(DB) as db:
        db.execute('BEGIN IMMEDIATE')
        row = db.execute("SELECT chat FROM links WHERE key=? AND kind='code' AND expires>?",
                         (digest(code), time.time())).fetchone()
        if not row:
            raise PermissionError()
        db.execute('DELETE FROM links WHERE key=?', (digest(code),))
        db.execute("INSERT INTO links VALUES (?,'session',?,?)", (digest(key), row[0], int(time.time())+90*86400))
    return dict(key=key, chat=str(row[0]), bot=USERNAME)


def session(key, revoke=False):
    with sqlite3.connect(DB) as db:
        row = db.execute("SELECT chat FROM links WHERE key=? AND kind='session' AND expires>?",
                         (digest(key), time.time())).fetchone()
        if not row:
            raise PermissionError()
        if revoke:
            db.execute('DELETE FROM links WHERE key=?', (digest(key),))
        return row[0]


def reserve(chat, request):
    check(re.fullmatch('[a-f0-9-]{36}', request))
    now = int(time.time())
    with sqlite3.connect(DB) as db:
        db.execute('BEGIN IMMEDIATE')
        if db.execute('SELECT count(*) FROM seen WHERE chat=? AND expires>?', (chat, now+86400-60)).fetchone()[0] >= 6:
            raise BlockingIOError()
        db.execute('INSERT INTO seen VALUES (?,?,?)', (digest(str(chat)+request), now+86400, chat))


def telegram(method, body, mime='application/json'):
    c = http.client.HTTPSConnection('api.telegram.org', timeout=65)
    try:
        data = [json.dumps(body).encode()] if isinstance(body, dict) else body
        c.putrequest('POST', '/bot'+TOKEN+'/'+method)
        c.putheader('Content-Type', mime)
        c.putheader('Content-Length', str(sum(map(len, data))))
        c.endheaders()
        for chunk in data:
            c.send(chunk)
        result = json.loads(c.getresponse().read())
        if not result.get('ok'):
            raise RuntimeError(result.get('error_code', 0))
        return result['result']
    finally:
        c.close()


def command(msg):
    chat = msg.get('chat', {})
    user = msg.get('from', {})
    cid = chat.get('id')
    if (chat.get('type') != 'private' or user.get('id') != cid or user.get('is_bot', True)
            or not isinstance(cid, int) or cid <= 0):
        return
    text = msg.get('text','').split('@')[0].split(' ')[0].strip()
    if text == '/stop':
        with sqlite3.connect(DB) as db:
            db.execute('DELETE FROM links WHERE chat=?', (cid,))
        reply = 'Все устройства отключены. Уже полученные статьи остаются в чате.'
    elif text in ('/start','/code') and time.time()-msg.get('date',0) < 300:
        code = issue(cid)
        reply = (f'Ваш ID {cid}. Сверьте его перед отправкой статьи.\nКод для «Редактора для ТГ» на 5 минут. Нажми на код, скопируй его и вставь в приложении. '
                 'Никому его не пересылай.\n\n<code>'+code+'</code>\n\nНовый код /code · Отключить все устройства /stop')
    else:
        return
    telegram('sendMessage', dict(chat_id=cid, text=reply, parse_mode='HTML'))


def poll():
    global last_poll, USERNAME
    while True:
        try:
            if not USERNAME:
                USERNAME = telegram('getMe', {})['username']
            with sqlite3.connect(DB) as db:
                db.execute('DELETE FROM links WHERE expires<=?', (time.time(),))
                db.execute('DELETE FROM seen WHERE expires<=?', (time.time(),))
                row = db.execute('SELECT value FROM cursor WHERE id=1').fetchone()
            updates = telegram('getUpdates', dict(offset=row[0] if row else 0, timeout=20, allowed_updates=['message']))
            last_poll = time.monotonic()
            for update in updates:
                with sqlite3.connect(DB) as db:
                    db.execute('INSERT OR REPLACE INTO cursor VALUES (1,?)', (update['update_id']+1,))
                try:
                    command(update.get('message', {}))
                except Exception:
                    print('Command delivery failed', flush=True)
        except Exception:
            time.sleep(5)


def formatted(text, spans):
    # Смещения Android относятся к UTF-16. Не разрезаем суррогатные пары.
    offsets = {0:0}
    n = 0
    for i, char in enumerate(text):
        n += 2 if ord(char)>65535 else 1
        offsets[n] = i+1
    ranges = []
    for s in spans:
        a, b = offsets[s['start']], offsets[s['end']]
        check(a < b)
        kind = s['type']
        if kind.startswith('url:'):
            u = urlsplit(kind[4:])
            check(u.scheme in ('https','http') and u.hostname and not u.username and len(kind)<2053)
        else:
            check(kind in tags or kind in ('quote','subheading'))
        ranges.append((a,b,kind))
    pos = 0
    for line in re.split(r'\r\n|\r|\n', text):
        end = pos+len(line)
        active = [(max(a,pos),min(b,end),k) for a,b,k in ranges if a<end and b>pos]
        bounds = sorted({pos,end} | {x for a,b,k in active for x in (a,b)})
        parts = []
        for left,right in zip(bounds,bounds[1:]):
            value = html.escape(text[left:right], quote=False)
            styles = {k for a,b,k in active if a<=left and right<=b}
            for k,tag in tags.items():
                if k in styles:
                    value = '<'+tag+'>'+value+'</'+tag+'>'
            links = [k[4:] for k in styles if k.startswith('url:')]
            check(len(links)<=1)
            if links:
                value = '<a href="'+html.escape(links[0],quote=True)+'">'+value+'</a>'
            parts.append(value)
        kinds = {k for a,b,k in active}
        tag = 'h2' if 'subheading' in kinds else 'blockquote' if 'quote' in kinds else 'p'
        yield '<'+tag+'>'+(''.join(parts) or ' ')+'</'+tag+'>'
        pos = end + (2 if text.startswith('\r\n',end) else 1)


def read_exact(stream, size):
    data = stream.read(size)
    check(len(data)==size)
    return data


def decode(stream, length):
    def frame(limit):
        nonlocal length
        check(length>=4)
        size = struct.unpack('>I',read_exact(stream,4))[0]
        check(0<size<=min(limit,length-4))
        length -= 4+size
        return read_exact(stream,size)
    blocks = json.loads(frame(512*1024))['blocks']
    check(0<len(blocks)<=500)
    pages, media, files = [], [], {}
    chars = 0
    for block in blocks:
        if block['type']=='photo':
            check(len(files)<50)
            name = 'p'+str(len(files))
            photo = frame(10_000_000)
            check(photo.startswith(b'\xff\xd8\xff') and photo.endswith(b'\xff\xd9'))
            files[name] = photo
            media.append(dict(id=name,media=dict(type='photo',media='attach://'+name)))
            pages.append('<img src="tg://photo?id='+name+'"/>')
        else:
            check(block['type']=='text')
            text = block['text']
            chars += len(text)
            styles = block.get('styles',[])
            check(chars<=32768 and len(styles)<=500)
            if block.get('heading'):
                pages.append('<h1>'+html.escape(text,quote=False)+'</h1>')
            else:
                pages.extend(formatted(text,styles))
        check(len(pages)<=500)
    check(length==0)
    rich = dict(html='\n'.join(pages))
    if media:
        rich['media'] = media
    return rich, files


def deliver(chat, rich, files):
    boundary = secrets.token_hex(24)
    data = []
    fields = dict(chat_id=str(chat).encode(),rich_message=json.dumps(rich,ensure_ascii=False).encode(),
                  disable_notification=b'true', **files)
    for name,value in fields.items():
        header = f'--{boundary}\r\nContent-Disposition: form-data; name="{name}"'
        if name in files:
            header += '; filename="image.jpg"\r\nContent-Type: image/jpeg'
        data.extend([(header+'\r\n\r\n').encode(),value,b'\r\n'])
    data.append(('--'+boundary+'--\r\n').encode())
    result = telegram('sendRichMessage',data,'multipart/form-data; boundary='+boundary)
    if result.get('chat',{}).get('id')!=chat or not result.get('rich_message',{}).get('blocks'):
        raise RuntimeError(0)
    return dict(sent=True)


class Handler(BaseHTTPRequestHandler):
    def log_message(self,*args):
        pass

    def reply(self,status,body):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Length",str(len(data)))
        self.send_header('Content-Type','application/json')
        self.send_header('Cache-Control','no-store')
        self.end_headers()
        self.wfile.write(data)
        # Дочитать уже отправленные байты, чтобы ранний отказ не сбрасывал TCP.
        if self.command == 'POST' and status >= 400:
            self.connection.settimeout(0.2)
            try:
                remaining = min(LIMIT, int(self.headers.get('Content-Length','0')))
                while remaining > 0:
                    chunk = self.rfile.read1(min(65536,remaining))
                    if not chunk:
                        break
                    remaining -= len(chunk)
            except (OSError,ValueError):
                pass

    def do_GET(self):
        if self.path!='/status':
            return self.reply(404,{})
        ready = bool(USERNAME and last_poll and time.monotonic()-last_poll<90)
        self.reply(200,dict(ready=ready,bot=USERNAME if ready else ''))

    def do_POST(self):
        self.connection.settimeout(60)
        try:
            length = int(self.headers['Content-Length'])
            check(0<=length<=LIMIT)
            if self.path=='/pair':
                check(length<=128 and USERNAME)
                code = read_exact(self.rfile,length).decode().strip().lower()
                return self.reply(200,pair(code))
            key = self.headers.get('Authorization','')
            if not key.startswith('Bearer '):
                raise PermissionError()
            chat = session(key[7:], self.path=='/unlink')
            if self.path=='/unlink':
                return self.reply(200,dict(ok=True))
            if self.path!='/send':
                return self.reply(404,{})
            if not sending.acquire(False):
                raise BlockingIOError()
            try:
                rich,files = decode(self.rfile,length)
                check(session(key[7:])==chat)
                reserve(chat,self.headers.get('X-Request-Id',''))
                try:
                    result = deliver(chat,rich,files)
                except RuntimeError as e:
                    code = e.args[0]
                    return self.reply({400:422,403:403,429:429}.get(code,502),{})
                except Exception:
                    return self.reply(502,{})
                self.reply(200,result)
            finally:
                sending.release()
        except PermissionError:
            self.reply(401,{})
        except sqlite3.IntegrityError:
            self.reply(409,{})
        except BlockingIOError:
            self.reply(429,{})
        except Exception:
            self.reply(400,{})


if __name__=='__main__':
    init()
    path = Path(os.getenv('CREDENTIALS_DIRECTORY','/nonexistent'))/'token'
    if path.is_file():
        TOKEN = path.read_text().strip()
        threading.Thread(target=poll,daemon=True).start()
    ThreadingHTTPServer(('127.0.0.1',8953),Handler).serve_forever()
