"""Проверка привязки, формата статьи и защиты от дублей без обращения к Telegram."""
import http.client
import json
import struct
import sys
import tempfile
import threading
import time
import uuid
from email.parser import BytesParser
from email.policy import default
from pathlib import Path

root = Path(__file__).resolve().parents[1]
sys.path.insert(0,str(root/'relay'))
import server as s

sent = []
def fake(method,data,mime=None):
    sent.append((method,data,mime))
    return {'chat':{'id':17},'rich_message':{'blocks':[{}]}}

def post(path,data=b'',key='',rid=''):
    c = http.client.HTTPConnection('127.0.0.1',httpd.server_port,timeout=5)
    c.request('POST',path,data,{'Authorization':'Bearer '+key,'X-Request-Id':rid})
    r = c.getresponse()
    return r.status,json.loads(r.read())

def frame(data):
    return struct.pack('>I',len(data))+data

def command(text,kind='private'):
    s.command(dict(chat=dict(type=kind,id=17),text=text,date=time.time(),**{'from':dict(id=17,is_bot=False)}))

with tempfile.TemporaryDirectory() as tmp:
    s.DB = tmp+'/db'
    s.init()
    s.telegram = fake
    s.USERNAME = 'demo'
    httpd = s.ThreadingHTTPServer(('127.0.0.1',0),s.Handler)
    threading.Thread(target=httpd.serve_forever,daemon=True).start()
    command('/start','group')
    assert not sent
    command('/start')
    code = sent.pop()[1]['text'].split('<code>')[1].split('</code>')[0].encode()
    status,link = post('/pair',code)
    assert status==200 and link['chat']=='17'
    assert post('/pair',code)[0]==401
    key = link['key']
    jpg = (root/'tools/coast.jpg').read_bytes()
    blocks = [dict(type='text',heading=True,text='A & B'),dict(type='photo'),
              dict(type='text',text='☀🌊 текст\nцитата',styles=[
                  dict(type='bold',start=1,end=3),dict(type='url:https://example.org',start=4,end=9),
                  dict(type='quote',start=10,end=16)])]
    payload = frame(json.dumps(dict(blocks=blocks,chat_id=99)).encode())+frame(jpg)
    rid = str(uuid.uuid4())
    assert post('/send',payload,'bad',rid)[0]==401
    assert post('/send',payload[:-1],key,rid)[0]==400
    assert post('/send',payload,key,rid)==(200,{'sent':True})
    assert post('/send',payload,key,rid)[0]==409
    assert len(sent)==1
    method,parts,mime = sent.pop()
    assert method=='sendRichMessage'
    msg = BytesParser(policy=default).parsebytes(('Content-Type: '+mime+'\r\n\r\n').encode()+b''.join(parts))
    fields = {p.get_param('name',header='content-disposition'):p.get_payload(decode=True) for p in msg.iter_parts()}
    rich = json.loads(fields['rich_message'])
    assert fields['chat_id']==b'17' and fields['p0']==jpg
    assert rich['media'][0]['media']['media']=='attach://p0'
    assert all(t in rich['html'] for t in ['A &amp; B','tg://photo?id=p0','<b>🌊</b>','<blockquote>','href="https://example.org"'])
    assert post('/unlink',key=key)[0]==200
    assert post('/send',payload,key,str(uuid.uuid4()))[0]==401
    key = s.pair(s.issue(17))['key']
    command('/stop')
    assert post('/send',payload,key,str(uuid.uuid4()))[0]==401
    httpd.shutdown()
    httpd.server_close()
print('Relay offline OK')
