"""HTTPS is terminated by the game host's reverse proxy. No public backend port."""
import base64
import hashlib
import hmac
import json
import os
import re
import secrets
import sqlite3
import threading
import time
import uuid
from collections import defaultdict, deque
from datetime import date, datetime, timedelta
from pathlib import Path
from urllib.parse import urlsplit
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

import qrcode
from flask import Flask, Response, abort, g, jsonify, request, send_from_directory
from werkzeug.exceptions import HTTPException
from werkzeug.security import check_password_hash, generate_password_hash
from reports import warning, excel, android_zone

PREFIX = '/monitor'
HOST = 'https://felgon.ru'
COOKIE = '__Secure-sw_admin'
PASSWORD_METHOD = 'pbkdf2:sha256:1000000'
DAY = 86400000
MSK = ZoneInfo('Europe/Moscow')
STATIC = Path(__file__).parent / 'static'
DDL = """
CREATE TABLE IF NOT EXISTS sims(
 id INTEGER PRIMARY KEY, operator TEXT NOT NULL, location TEXT NOT NULL, label TEXT NOT NULL,
 created INTEGER NOT NULL, paired INTEGER, revoked INTEGER,
 invite TEXT UNIQUE, expires INTEGER, token TEXT UNIQUE, config TEXT, last_seen INTEGER
);
CREATE TABLE IF NOT EXISTS results(
 sim INTEGER NOT NULL REFERENCES sims(id), id TEXT NOT NULL, started INTEGER NOT NULL,
 planned INTEGER NOT NULL, received INTEGER NOT NULL, payload TEXT NOT NULL,
 PRIMARY KEY(sim,id)
);
CREATE INDEX IF NOT EXISTS at_time ON results(started);
CREATE INDEX IF NOT EXISTS by_plan ON results(sim,planned);
CREATE TABLE IF NOT EXISTS shots(
 sim INTEGER NOT NULL, id TEXT NOT NULL, expires INTEGER NOT NULL, image BLOB NOT NULL,
 PRIMARY KEY(sim,id), FOREIGN KEY(sim,id) REFERENCES results(sim,id)
);
CREATE INDEX IF NOT EXISTS expiry ON shots(expires);
CREATE TABLE IF NOT EXISTS sessions(
 token TEXT PRIMARY KEY, expires INTEGER NOT NULL, generation TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS sharing(
 id INTEGER PRIMARY KEY CHECK(id=1), nonce TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS accounts(
 username TEXT PRIMARY KEY NOT NULL CHECK(username IN ('owner','work')),
 password_hash TEXT NOT NULL
);
"""

def now():
    return int(time.time() * 1000)

def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()

def validate(condition):
    if not condition:
        abort(400)

def field(data, name, size, optional=False):
    value = data.get(name, '' if optional else None)
    validate(isinstance(value, str) and len(value) <= size)
    value = value.strip()
    validate(optional or bool(value))
    validate(all(ord(c) >= 32 for c in value))
    return value

def password_value(data):
    value = data.get('password')
    validate(isinstance(value, str) and 0 < len(value) <= 128 and
             not re.search(r'[\x00-\x1f\ud800-\udfff]', value))
    return value

def number(data, key, lo, hi):
    val = data.get(key)
    validate(type(val) is int and lo <= val <= hi)
    return val

def flag(data, key):
    validate(type(data.get(key)) is bool)
    return data[key]

def zone(data):
    key = field(data, 'zone', 100)
    try:
        android_zone(key)
    except (ValueError, ZoneInfoNotFoundError):
        abort(400)
    return key

def site(value):
    validate(isinstance(value, str) and 0 < len(value) <= 4096 and not any(ord(c)<33 for c in value))
    try:
        url = urlsplit(value)
        validate(url.scheme in ('https', 'http') and url.hostname and url.username is None)
        validate(url.port is None or url.port > 0)
    except ValueError:
        abort(400)
    return value

def config_data(d):
    days = d.get('days')
    validate(isinstance(days, list) and len(days) == 7)
    for times in days:
        validate(isinstance(times, list) and len(times) <= 1440)
        validate(all(type(t) is int and 0 <= t < 1440 for t in times))
    sites = d.get('sites')
    validate(isinstance(sites, list) and len(sites) <= 500)
    return dict(zone=zone(d), enabled=flag(d, 'enabled'), shots=flag(d, 'shots'),
                days=[sorted(set(v)) for v in days], sites=[site(s) for s in sites],
                revision=number(d, 'revision', 1, 2**63-1))

def result_data(d):
    key = field(d, 'id', 36)
    try:
        validate(str(uuid.UUID(key)) == key)
    except ValueError:
        abort(400)
    validate(d.get('route') in ('mobile', 'skipped'))
    r = dict(id=key, site=site(d.get('site')), zone=zone(d), route=d['route'],
             planned=number(d, 'planned', 0, 4102444800000),
             started=number(d, 'started', 946684800000, 4102444800000),
             code=number(d, 'code', 0, 599), ok=flag(d, 'ok'),
             duration=number(d, 'duration', 0, DAY), detail=field(d, 'detail', 1024, True),
             note=field(d, 'note', 8192, True))
    validate(not r['ok'] or (r['route']=='mobile' and 200 <= r['code'] < 300))
    validate(r['route'] != 'skipped' or r['code'] == 0)
    jpeg = d.get('jpeg') or ''
    validate(isinstance(jpeg, str) and len(jpeg) <= 1200000)
    try:
        image = base64.b64decode(jpeg, validate=True)
    except ValueError:
        abort(400)
    validate(not image or (r['ok'] and image.startswith(b'\xff\xd8\xff') and image.endswith(b'\xff\xd9')))
    return r, image

def new_invite():
    code = ''.join(secrets.choice('ABCDEFGHJKLMNPQRSTUVWXYZ23456789') for _ in range(12))
    link = HOST + PREFIX + '/#pair=' + code
    qr = qrcode.QRCode(border=4, error_correction=qrcode.constants.ERROR_CORRECT_M)
    qr.add_data(link)
    grid = qr.get_matrix()
    bits = ''.join(f'M{x} {y}h1v1h-1z' for y,row in enumerate(grid)
                   for x,dark in enumerate(row) if dark)
    n = len(grid)
    svg = (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {n} {n}" shape-rendering="crispEdges">'
           f'<rect width="100%" height="100%" fill="white"/><path d="{bits}"/></svg>')
    return dict(code=code, link=link, expires=now()+15*60000,
                qr='data:image/svg+xml;base64,'+base64.b64encode(svg.encode()).decode())

def create_app(directory, key_hash):
    if not re.fullmatch('[a-f0-9]{64}', key_hash):
        raise ValueError('Set the SHA-256 digest of the private access link')
    app = Flask(__name__, static_folder=None)
    app.config['MAX_CONTENT_LENGTH'] = 1_600_000
    Path(directory).mkdir(parents=True, exist_ok=True)
    database = str(Path(directory) / 'monitor.db')
    def connect():
        conn = sqlite3.connect(database, timeout=10)
        conn.row_factory = sqlite3.Row
        conn.execute('PRAGMA foreign_keys=ON')
        conn.execute('PRAGMA secure_delete=ON')
        return conn
    db = connect()
    db.execute('PRAGMA journal_mode=WAL')
    db.executescript(DDL)
    db.close()

    def team_key(db):
        # A reusable link that the owner can copy again. Neither the link nor
        # the owner's login key needs to be stored in this table.
        row = db.execute('SELECT nonce FROM sharing WHERE id=1').fetchone()
        if not row:
            return None
        msg = ('sitewatch/team/' + row['nonce']).encode()
        mac = hmac.digest(bytes.fromhex(key_hash), msg, 'sha256')
        return base64.urlsafe_b64encode(mac).decode().rstrip('=')

    def team_generation(key):
        return 'team:' + digest(key) if key else ''

    def working_link(db, rotate=False):
        key = team_key(db)
        if rotate or key is None:
            db.execute('INSERT OR REPLACE INTO sharing(id,nonce) VALUES(1,?)',
                       (secrets.token_urlsafe(32),))
            db.execute("DELETE FROM sessions WHERE generation LIKE 'team:%'")
            key = team_key(db)
        return key

    def clean():
        stamp = now()
        db = connect()
        try:
            with db:
                db.execute('DELETE FROM shots WHERE expires<=?', (stamp,))
                db.execute('DELETE FROM sessions WHERE expires<=? OR generation NOT IN (?,?)',
                           (stamp,key_hash,team_generation(team_key(db))))
                db.execute('UPDATE sims SET invite=NULL WHERE expires<=? AND invite IS NOT NULL',(stamp,))
        finally:
            db.close()
    app.cleanup = clean
    clean()
    attempts = defaultdict(deque)
    lock = threading.Lock()
    password_slots = threading.BoundedSemaphore(2)

    @app.before_request
    def before():
        if request.method == 'POST':
            if not request.is_json or request.headers.get('Origin',HOST) != HOST:
                abort(403)
            if request.endpoint in ('login','pair','change_password'):
                if request.content_length and request.content_length > 4096:
                    abort(413)
                ip = request.headers.get('X-Real-IP',request.remote_addr)
                with lock:
                    window = attempts[(ip,request.endpoint)]
                    while window and time.monotonic()-window[0] > 60:
                        window.popleft()
                    if len(window)>=25:
                        abort(429)
                    window.append(time.monotonic())
                    if len(attempts)>5000:
                        attempts.pop(next(iter(attempts)))
        if request.endpoint in ('shell','asset','redirect_root',None):
            return
        g.db = connect()
        if request.method == 'POST':
            g.data = request.get_json()
            validate(isinstance(g.data, dict))
        if request.endpoint in ('login','pair'):
            return
        if request.endpoint in ('config','result','unpair'):
            auth = request.headers.get('Authorization','')
            if not auth.startswith('Bearer '):
                abort(401)
            g.db.execute('BEGIN IMMEDIATE')
            g.sim = g.db.execute('SELECT * FROM sims WHERE token=? AND revoked IS NULL',
                                 (digest(auth[7:]),)).fetchone()
            if not g.sim:
                abort(401)
        else:
            if request.method == 'POST':
                g.db.execute('BEGIN IMMEDIATE')
            g.session = digest(request.cookies.get(COOKIE,''))
            row = g.db.execute('SELECT generation FROM sessions WHERE token=? AND expires>?',
                               (g.session,now())).fetchone()
            if not row:
                abort(401)
            if row['generation'] == key_hash:
                g.role = 'owner'
            elif row['generation'].startswith('team:') and row['generation'] == team_generation(team_key(g.db)):
                g.role = 'team'
                # Deny any future administrative actions by default. An existing
                # invitation cannot be replaced by a colleague, even before pairing.
                if request.endpoint not in ('board','shot','export','logout') and not (
                        request.endpoint == 'invite' and request.method == 'POST' and 'sim' not in g.data):
                    abort(403)
            else:
                abort(401)

    @app.teardown_request
    def close(_):
        if 'db' in g:
            g.db.close()

    @app.after_request
    def protect(resp):
        resp.headers.update({
            'Cache-Control':'private, no-store', 'Referrer-Policy':'no-referrer',
            'X-Frame-Options':'DENY', 'X-Content-Type-Options':'nosniff',
            'X-Robots-Tag':'noindex, nofollow',
            'Content-Security-Policy':"default-src 'none'; script-src 'self'; style-src 'self'; "
                "img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"
        })
        return resp

    @app.errorhandler(HTTPException)
    def failed(err):
        return jsonify(error=err.code),err.code

    @app.get(PREFIX)
    def redirect_root():
        return app.redirect(PREFIX+'/',308)

    @app.get(PREFIX+'/')
    def shell():
        return send_from_directory(STATIC,'index.html')

    @app.get(PREFIX+'/<name>')
    def asset(name):
        if name not in ('main.js','style.css'):
            abort(404)
        return send_from_directory(STATIC,name)

    @app.post(PREFIX+'/api/login')
    def login():
        fields = set(g.data)
        validate(fields in ({'key'}, {'team'}, {'username','password'}))
        account = None
        if 'username' in fields:
            username = field(g.data,'username',64).lower()
            password = password_value(g.data)
            # Use a real hash even for an unknown username. Leave SQLite free
            # for uploads while checking the password.
            account = g.db.execute('SELECT * FROM accounts ORDER BY username=? DESC LIMIT 1',
                                   (username,)).fetchone()
            if not password_slots.acquire(blocking=False):
                abort(429)
            try:
                if (not account or not check_password_hash(account['password_hash'], password)
                        or account['username'] != username):
                    abort(401)
            finally:
                password_slots.release()
        session = secrets.token_urlsafe(32)
        with g.db:
            g.db.execute('BEGIN IMMEDIATE')
            if account is not None:
                # A password reset during verification must win the race.
                if not g.db.execute('SELECT 1 FROM accounts WHERE username=? AND password_hash=?',
                                    (username,account['password_hash'])).fetchone():
                    abort(401)
                generation = key_hash if username == 'owner' else team_generation(working_link(g.db))
            elif 'team' in fields:
                value = field(g.data,'team',160)
                expected = team_key(g.db)
                if not expected or not hmac.compare_digest(digest(value),digest(expected)):
                    abort(401)
                generation = team_generation(expected)
            else:
                key = field(g.data,'key',160)
                if not hmac.compare_digest(digest(key),key_hash):
                    abort(401)
                # Keep the original format for existing owner sessions.
                generation = key_hash
            previous = request.cookies.get(COOKIE)
            if previous:
                g.db.execute('DELETE FROM sessions WHERE token=?',(digest(previous),))
            g.db.execute('INSERT INTO sessions VALUES (?,?,?)',
                         (digest(session),now()+30*DAY,generation))
        resp = jsonify(ok=True)
        resp.set_cookie(COOKIE,session,secure=True,httponly=True,samesite='Strict',
                        path=PREFIX+'/',max_age=30*86400)
        return resp

    @app.post(PREFIX+'/api/password')
    def change_password():
        # Only the owner can reach this endpoint. The working account has
        # exactly the same permissions for password and link sessions.
        username = field(g.data,'username',64)
        validate(username in ('owner','work'))
        password = password_value(g.data)
        validate(len(password) >= 12 and bool(password.strip()))
        initialize = flag(g.data,'initialize') if 'initialize' in g.data else False
        with g.db:
            if initialize and g.db.execute('SELECT 1 FROM accounts WHERE username=?',
                                           (username,)).fetchone():
                abort(409)
            encoded = generate_password_hash(password,method=PASSWORD_METHOD)
            g.db.execute('INSERT OR REPLACE INTO accounts(username,password_hash) VALUES(?,?)',
                         (username,encoded))
            if not initialize:
                if username == 'owner':
                    g.db.execute('DELETE FROM sessions WHERE generation=? AND token<>?',
                                 (key_hash,g.session))
                else:
                    g.db.execute("DELETE FROM sessions WHERE generation LIKE 'team:%'")
        return jsonify(ok=True)

    @app.post(PREFIX+'/api/team')
    def share():
        rotate = flag(g.data,'rotate') if 'rotate' in g.data else False
        with g.db:
            key = working_link(g.db,rotate)
        return jsonify(link=HOST+PREFIX+'/#team='+key)

    @app.post(PREFIX+'/api/logout')
    def logout():
        with g.db:
            g.db.execute('DELETE FROM sessions WHERE token=?',(g.session,))
        resp = jsonify(ok=True)
        resp.delete_cookie(COOKIE,path=PREFIX+'/',secure=True,httponly=True,samesite='Strict')
        return resp

    @app.post(PREFIX+'/api/invite')
    def invite():
        inv = new_invite()
        args = (digest(inv['code']),inv['expires'])
        with g.db:
            if 'sim' in g.data:
                sid = number(g.data,'sim',1,2**53)
                cursor = g.db.execute('UPDATE sims SET invite=?,expires=? WHERE id=? AND token IS NULL AND revoked IS NULL',
                                      (*args,sid))
                if not cursor.rowcount:
                    abort(409)
            else:
                op = field(g.data,'operator',60)
                location = field(g.data,'location',100)
                label = field(g.data,'label',80,True)
                sid = g.db.execute('INSERT INTO sims(operator,location,label,created,invite,expires) VALUES (?,?,?,?,?,?)',
                                   (op,location,label,now(),*args)).lastrowid
        return jsonify(sim=sid,**inv)

    def revoke(sid):
        with g.db:
            g.db.execute('UPDATE sims SET token=NULL,invite=NULL,revoked=? WHERE id=?',(now(),sid))
        return jsonify(ok=True)

    @app.post(PREFIX+'/api/revoke')
    def revocation():
        return revoke(number(g.data,'sim',1,2**53))

    @app.post(PREFIX+'/api/unpair')
    def unpair():
        return revoke(g.sim['id'])

    @app.post(PREFIX+'/api/pair')
    def pair():
        code = field(g.data,'code',24).upper().replace('-','').replace(' ','')
        token = secrets.token_urlsafe(32)
        with g.db:
            g.db.execute('BEGIN IMMEDIATE')
            sim = g.db.execute('SELECT * FROM sims WHERE invite=? AND expires>? AND revoked IS NULL',
                               (digest(code),now())).fetchone()
            if not sim:
                abort(401)
            g.db.execute('UPDATE sims SET invite=NULL,token=?,paired=?,last_seen=? WHERE id=?',
                         (digest(token),now(),now(),sim['id']))
        return jsonify(token=token,operator=sim['operator'],location=sim['location'],label=sim['label'])

    @app.post(PREFIX+'/api/config')
    def config():
        c = config_data(g.data)
        prev = json.loads(g.sim['config'] or '{}')
        if c['revision'] > prev.get('revision',0):
            changed = any(prev.get(k)!=c[k] for k in ('zone','enabled','sites','days'))
            c['received'] = now() if changed else prev['received']
            with g.db:
                g.db.execute('UPDATE sims SET config=?,last_seen=? WHERE id=?',
                             (json.dumps(c),now(),g.sim['id']))
        return jsonify(ok=True)

    @app.post(PREFIX+'/api/result')
    def result():
        data, jpeg = result_data(g.data)
        sid = g.sim['id']
        stamp = now()
        with g.db:
            cur = g.db.execute('INSERT OR IGNORE INTO results VALUES (?,?,?,?,?,?)',
                (sid,data['id'],data['started'],data['planned'],stamp,json.dumps(data)))
            expiry = min(stamp,data['started']) + 90*DAY
            if cur.rowcount and jpeg and expiry>stamp:
                g.db.execute('INSERT INTO shots VALUES (?,?,?,?)',(sid,data['id'],expiry,jpeg))
            g.db.execute('UPDATE sims SET last_seen=? WHERE id=?',(stamp,sid))
        return jsonify(ok=True)

    @app.get(PREFIX+'/api/shot/<int:sid>/<key>')
    def shot(sid,key):
        row = g.db.execute('SELECT image FROM shots WHERE sim=? AND id=? AND expires>?',
                           (sid,key,now())).fetchone()
        if not row:
            abort(404)
        return Response(row[0],mimetype='image/jpeg')

    def day_range():
        try:
            start = date.fromisoformat(request.args['date'])
            end = date.fromisoformat(request.args.get('end',start.isoformat()))
        except (ValueError,KeyError):
            abort(400)
        validate(date(2000,1,1)<=start<=end<date(2100,1,1))
        def ms(d):
            return int(datetime(d.year,d.month,d.day,tzinfo=MSK).timestamp()*1000)
        return ms(start),ms(end+timedelta(days=1))

    def rows(start,end):
        for row in g.db.execute("""SELECT r.*,s.operator,s.location,s.label, EXISTS(
            SELECT 1 FROM shots p WHERE p.sim=r.sim AND p.id=r.id AND p.expires>?) AS shot
            FROM results r JOIN sims s ON r.sim=s.id WHERE r.started>=? AND r.started<?
            ORDER BY r.started DESC,r.id""",(now(),start,end)):
            yield dict(json.loads(row['payload']),received=row['received'],shot=bool(row['shot']),
                       sim=row['sim'],operator=row['operator'],location=row['location'],label=row['label'])

    @app.get(PREFIX+'/api/board')
    def board():
        stamp = now()
        start,end = day_range()
        validate(end-start==DAY)
        devices = []
        for row in g.db.execute('SELECT * FROM sims ORDER BY location,operator,id'):
            s = {k:row[k] for k in ('id','operator','location','label','paired','revoked','last_seen','expires')}
            c = json.loads(row['config'] or 'null')
            s.update(config=c,warning=None)
            if c and c['enabled'] and not s['revoked']:
                recent = [dict(planned=r[0],site=json.loads(r[1])['site']) for r in g.db.execute(
                    'SELECT planned,payload FROM results WHERE sim=? AND planned>=?',(s['id'],stamp-9*DAY))]
                s['warning'] = warning(c,recent,stamp)
            devices.append(s)
        return jsonify(role=g.role,sims=devices,results=list(rows(start,end)),now=stamp)

    @app.get(PREFIX+'/api/export')
    def export():
        start,end = day_range()
        file = excel(list(rows(start,end)))
        return Response(file,content_type='application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
                        headers={'Content-Disposition':f'attachment; filename="SiteWatch-{request.args["date"]}.xlsx"'})
    return app

if __name__ == '__main__':
    from waitress import serve
    app = create_app(os.environ['MONITOR_DATA'], os.environ['MONITOR_KEY_HASH'])
    def reap():
        while True:
            time.sleep(3600)
            try:
                app.cleanup()
            except Exception:
                app.logger.exception('Retention job failed')
    threading.Thread(target=reap,daemon=True).start()
    serve(app,host='0.0.0.0',port=8080,threads=4,max_request_body_size=1_610_000,
          clear_untrusted_proxy_headers=False)
