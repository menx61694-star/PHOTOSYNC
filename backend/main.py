from contextlib import asynccontextmanager
from pathlib import Path
from uuid import uuid4
import asyncio
import logging
import re, json, socket, threading, hashlib, secrets, io, ipaddress
from datetime import datetime, timezone
import time
from urllib.request import ProxyHandler, build_opener
import qrcode
from qrcode.image.svg import SvgPathImage
from fastapi import FastAPI, File, Form, UploadFile, WebSocket, WebSocketDisconnect, HTTPException, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, Response
from static_mount import mount_dashboard
from pin_auth import (
    install as install_pin_auth,
    server_pairing_pin,
    valid_server_pairing_pin,
    revoke_session,
    valid_session,
    session_device,
    _request_session,
)

logger = logging.getLogger("photosync")

BASE_DIR = Path(__file__).resolve().parent
DATA_DIR = BASE_DIR / 'data'
DEVICES_DIR = DATA_DIR / 'devices'
WEB_CLIENTS_DIR = DATA_DIR / 'web_clients'
WEB_DIR = BASE_DIR.parent / 'web'
ACCOUNTS_FILE = BASE_DIR / 'accounts.json'
FEEDBACK_FILE = BASE_DIR / 'feedback.jsonl'
DEVICES_DIR.mkdir(parents=True, exist_ok=True)
WEB_CLIENTS_DIR.mkdir(parents=True, exist_ok=True)
APP_PORT = 8000
DISCOVERY_PORT = 8001
DISCOVERY_TOKEN = 'PHOTOSYNC_DISCOVER_V1'
WS_HEARTBEAT_SECONDS = 45.0

_LAN_ORIGIN_REGEX = (
    r"^https?://(localhost|127\.0\.0\.1|\[::1\]"
    r"|10\.\d{1,3}\.\d{1,3}\.\d{1,3}"
    r"|172\.(1[6-9]|2\d|3[0-1])\.\d{1,3}\.\d{1,3}"
    r"|192\.168\.\d{1,3}\.\d{1,3})(:\d+)?$"
)

_json_lock = threading.RLock()
_accounts_lock = threading.Lock()
_feedback_lock = threading.Lock()
_account_sessions = {}
_account_session_lock = threading.Lock()
ACCOUNT_SESSION_TTL_SECONDS = 24 * 60 * 60
_direct_opener = build_opener(ProxyHandler({}))


def _normalize_ip(host: str) -> str:
    value = (host or '').strip()
    if value.startswith('::ffff:'):
        value = value[len('::ffff:'):]
    return value


def _load_accounts():
    try:
        with ACCOUNTS_FILE.open('r', encoding='utf-8') as f:
            data = json.load(f)
            return data if isinstance(data, dict) else {}
    except (FileNotFoundError, json.JSONDecodeError):
        return {}


def _atomic_write_text(path: Path, payload: str):
    tmp = path.with_name(f"{path.name}.{uuid4().hex}.tmp")
    for attempt in range(5):
        try:
            tmp.write_text(payload, encoding='utf-8')
            tmp.replace(path)
            return
        except PermissionError:
            if attempt == 4:
                try:
                    tmp.unlink(missing_ok=True)
                except OSError:
                    pass
                raise
            time.sleep(0.05 * (attempt + 1))
        except Exception:
            try:
                tmp.unlink(missing_ok=True)
            except OSError:
                pass
            raise


def _save_accounts(accounts):
    payload = json.dumps(accounts, ensure_ascii=False, indent=2)
    _atomic_write_text(ACCOUNTS_FILE, payload)


def _password_hash(password, salt=None):
    salt = salt or secrets.token_bytes(16)
    digest = hashlib.pbkdf2_hmac('sha256', password.encode(), salt, 120000)
    return salt.hex(), digest.hex()


def _verify_password(password, salt_hex, digest_hex):
    try:
        salt = bytes.fromhex(salt_hex)
        _, digest = _password_hash(password, salt)
        return secrets.compare_digest(digest, digest_hex)
    except ValueError:
        return False


def _clean_text(value, max_len):
    return re.sub(r'\s+', ' ', (value or '').strip())[:max_len]


def safe_name(name):
    name = Path(name or 'file').name
    name = re.sub(r'[^A-Za-z0-9._-]+', '_', name).strip('._')
    return name[:180] or 'file'


def safe_device_id(value):
    return re.sub(r'[^A-Za-z0-9_-]', '', value or '')[:128]


def ip_owner_id(host):
    return 'ip_' + hashlib.sha256((host or 'unknown').encode()).hexdigest()[:24]


def request_owner_id(request, supplied=''):
    if getattr(request.state, 'photosync_app_authenticated', False):
        auth_device = safe_device_id(getattr(request.state, 'photosync_app_device_id', ''))
        supplied_clean = safe_device_id(supplied)
        if supplied_clean and supplied_clean != auth_device:
            raise HTTPException(403, 'device_id does not match authenticated device')
        if auth_device:
            return auth_device
    supplied = safe_device_id(supplied or request.headers.get('X-PhotoSync-Device-ID', ''))
    if supplied:
        return supplied
    host = _normalize_ip(request.client.host if request.client else 'unknown')
    return ip_owner_id(host)


def device_dirs(device_id):
    d = DEVICES_DIR / safe_device_id(device_id)
    uploads = d / 'uploads'
    downloads = d / 'downloads'
    uploads.mkdir(parents=True, exist_ok=True)
    downloads.mkdir(parents=True, exist_ok=True)
    return uploads, downloads


def web_client_dir(client_id):
    client_id = safe_device_id(client_id)
    if not client_id:
        raise HTTPException(400, 'web_client_id required')
    d = WEB_CLIENTS_DIR / client_id
    d.mkdir(parents=True, exist_ok=True)
    return d


def web_meta_path(client_id):
    return web_client_dir(client_id) / 'client.json'


def web_history_path(client_id, kind):
    return web_client_dir(client_id) / f'{kind}.json'


def read_json(path, default):
    with _json_lock:
        try:
            data = json.loads(path.read_text(encoding='utf-8')) if path.exists() else default
            return data
        except (OSError, json.JSONDecodeError):
            return default


def write_json(path, data):
    payload = json.dumps(data, ensure_ascii=False, indent=2)
    with _json_lock:
        _atomic_write_text(path, payload)


def get_web_meta(client_id):
    with _json_lock:
        path = web_meta_path(client_id)
        meta = read_json(path, {})
        if not isinstance(meta, dict):
            meta = {}
        if 'created_at' not in meta:
            meta = {'created_at': datetime.now(timezone.utc).isoformat(), 'paired_device_id': None}
            write_json(path, meta)
        return meta


def add_web_history(client_id, kind, entry):
    with _json_lock:
        path = web_history_path(client_id, kind)
        history = read_json(path, [])
        if not isinstance(history, list):
            history = []
        tid = entry.get('transfer_id')
        history = [x for x in history if not tid or x.get('transfer_id') != tid]
        history = [entry] + history[:499]
        write_json(path, history)


def _require_web_client_owner(request: Request, web_client_id: str, require_paired: bool = True):
    cid = safe_device_id(web_client_id)
    if not cid:
        raise HTTPException(400, 'Invalid web_client_id')
    token = _request_session(request)
    meta = get_web_meta(cid)
    paired = safe_device_id(meta.get('paired_device_id', ''))
    stored_token = meta.get('server_session_token', '')
    if not paired:
        if require_paired:
            raise HTTPException(401, 'Web client is not paired')
        return cid, '', meta, token
    if not token or not valid_session(token, paired) or stored_token != token:
        raise HTTPException(401, 'PIN pairing session is invalid or expired')
    return cid, paired, meta, token


def clear_all_web_pairings():
    if not WEB_CLIENTS_DIR.exists():
        return
    with _json_lock:
        for d in WEB_CLIENTS_DIR.iterdir():
            if not d.is_dir():
                continue
            cid = safe_device_id(d.name)
            if not cid:
                continue
            meta_file = d / 'client.json'
            if not meta_file.exists():
                continue
            meta = read_json(meta_file, {})
            if not isinstance(meta, dict):
                continue
            if meta.get('paired_device_id') or meta.get('server_session_token'):
                meta['paired_device_id'] = None
                meta.pop('phone_session_cookie', None)
                meta.pop('phone_ip', None)
                meta.pop('server_session_token', None)
                write_json(meta_file, meta)


def file_info(path, source, device_id, web_client_id=None):
    parts = path.name.split('__')
    ext = path.suffix.lower()
    if ext in {'.jpg', '.jpeg', '.png', '.webp', '.gif', '.bmp'}:
        ftype = 'image'
    elif ext in {'.mp4', '.mkv', '.webm', '.mov', '.avi', '.3gp'}:
        ftype = 'video'
    elif ext == '.pdf':
        ftype = 'pdf'
    else:
        ftype = 'file'
    info = {
        'filename': parts[-1] if len(parts) >= 2 else path.name,
        'stored_filename': path.name,
        'url': f'/files/{safe_device_id(device_id)}/{source}/{path.name}',
        'size': path.stat().st_size,
        'type': ftype,
        'source': source,
        'device_id': safe_device_id(device_id),
    }
    if source == 'web' and parts and re.fullmatch(r'[0-9a-f]{32}', parts[0] or ''):
        info['transfer_id'] = parts[0]
    if web_client_id:
        info['url'] = f'/web-client/file/{safe_device_id(web_client_id)}/{safe_device_id(device_id)}/{source}/{path.name}'
    return info


class ConnectionManager:
    def __init__(self):
        self.connections = {}
        self.connection_ips = {}
        self.connection_advertised_ips = {}
        self._send_locks = {}
        self._lock = threading.RLock()

    async def connect(self, ws, device_id, host='unknown', advertised_ip=''):
        await ws.accept()
        with self._lock:
            self.connections[ws] = device_id
            self.connection_ips[ws] = _normalize_ip(host) or 'unknown'
            self.connection_advertised_ips[ws] = advertised_ip or ''
            self._send_locks[ws] = asyncio.Lock()

    def disconnect(self, ws):
        with self._lock:
            self.connections.pop(ws, None)
            self.connection_ips.pop(ws, None)
            self.connection_advertised_ips.pop(ws, None)
            self._send_locks.pop(ws, None)

    def devices(self):
        with self._lock:
            return sorted(set(self.connections.values()))

    def is_live_device_ip(self, device_id, client_ip):
        norm_ip = _normalize_ip(client_ip)
        with self._lock:
            for ws, did in self.connections.items():
                if did == device_id and _normalize_ip(self.connection_ips.get(ws, '')) == norm_ip:
                    return True
        return False

    def ip_for_device(self, device_id):
        with self._lock:
            for ws, did in reversed(list(self.connections.items())):
                if did == device_id:
                    return self.connection_ips.get(ws, 'unknown')
        return 'unknown'

    def advertised_ip_for_device(self, device_id):
        with self._lock:
            for ws, did in reversed(list(self.connections.items())):
                if did == device_id:
                    return self.connection_advertised_ips.get(ws, '')
        return ''

    async def send(self, ws, message):
        with self._lock:
            lock = self._send_locks.get(ws)
        if lock is None:
            raise RuntimeError('WebSocket is no longer connected')
        async with lock:
            with self._lock:
                if ws not in self.connections:
                    raise RuntimeError('WebSocket is no longer connected')
            await ws.send_json(message)

    async def disconnect_all(self, code=1008, reason='Server pairing PIN refreshed'):
        with self._lock:
            sockets = list(self.connections.keys())
        for ws in sockets:
            try:
                await ws.close(code=code, reason=reason)
            except Exception:
                pass
            self.disconnect(ws)
        if sockets:
            try:
                await self.broadcast({'type': 'connections_changed', 'count': len(self.devices())})
            except Exception:
                pass

    async def send_to_device(self, device_id, message):
        with self._lock:
            targets = [ws for ws, did in self.connections.items() if did == device_id]
        for ws in targets:
            try:
                await self.send(ws, message)
            except Exception:
                logger.warning(
                    "WebSocket notification failed for device %s; preserving connection until receive loop closes",
                    device_id,
                    exc_info=True,
                )

    async def broadcast(self, message):
        with self._lock:
            targets = list(self.connections)
        for ws in targets:
            try:
                await self.send(ws, message)
            except Exception:
                logger.warning(
                    "WebSocket broadcast failed; preserving connection until receive loop closes",
                    exc_info=True,
                )


manager = ConnectionManager()


def _lan_ipv4():
    for device_id in manager.devices():
        phone_ip = manager.ip_for_device(device_id)
        try:
            ipaddress.ip_address(phone_ip)
            probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            try:
                probe.connect((phone_ip, 18000))
                local_ip = probe.getsockname()[0]
                if local_ip and not local_ip.startswith('127.'):
                    return local_ip
            finally:
                probe.close()
        except (OSError, ValueError):
            continue

    try:
        probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            probe.connect(('8.8.8.8', 80))
            ip = probe.getsockname()[0]
            if ip and not ip.startswith('127.'):
                return ip
        finally:
            probe.close()
    except OSError:
        pass

    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip and not ip.startswith('127.'):
                return ip
    except OSError:
        pass
    return '127.0.0.1'


_discovery_started = False
_discovery_lock = threading.Lock()


@asynccontextmanager
async def lifespan(_app: FastAPI):
    global _discovery_started
    with _discovery_lock:
        if not _discovery_started:
            _discovery_started = True
            threading.Thread(target=discovery_loop, name='photosync-discovery', daemon=True).start()
    host = _lan_ipv4()
    logger.info("PHOTOSYNC API ready at http://%s:%d/dashboard/", host, APP_PORT)
    print(f"PHOTOSYNC Dashboard (local host): http://localhost:{APP_PORT}/dashboard/", flush=True)
    print(f"PHOTOSYNC LAN URL: http://{host}:{APP_PORT}", flush=True)
    print(f"PHOTOSYNC PC Server Pairing PIN: {server_pairing_pin()}", flush=True)
    yield


app = FastAPI(title='PHOTOSYNC API', version='0.9.2', lifespan=lifespan)
app.add_middleware(
    CORSMiddleware,
    allow_origin_regex=_LAN_ORIGIN_REGEX,
    allow_credentials=True,
    allow_methods=['*'],
    allow_headers=['*'],
    expose_headers=['X-PhotoSync-Session'],
)
app.state.photosync_manager = manager
app.state.photosync_clear_web_pairings = clear_all_web_pairings
app.state.photosync_get_web_meta = get_web_meta
app.state.photosync_web_meta_path = web_meta_path
app.state.photosync_write_json = write_json
mount_dashboard(app)
install_pin_auth(app)


def list_dir(path, source, device_id):
    if not path.exists():
        return []
    items = [p for p in path.iterdir() if p.is_file() and not p.name.startswith('.')]
    items.sort(key=lambda p: p.stat().st_mtime, reverse=True)
    return [file_info(p, source, device_id) for p in items]


def append_received_to_paired_web_clients(device_id, info):
    did = safe_device_id(device_id)
    if not WEB_CLIENTS_DIR.exists():
        return
    file_source = info.get('source', 'app')
    if file_source not in {'app', 'received', 'web'}:
        file_source = 'app'
    for d in WEB_CLIENTS_DIR.iterdir():
        if not d.is_dir():
            continue
        cid = safe_device_id(d.name)
        if not cid:
            continue
        meta = get_web_meta(cid)
        if safe_device_id(meta.get('paired_device_id', '')) != did:
            continue
        if not valid_session(meta.get('server_session_token', ''), did):
            continue
        entry = dict(info)
        entry['source'] = 'phone' if file_source == 'app' else file_source
        entry['received_from_device'] = did
        entry['url'] = f'/web-client/file/{cid}/{did}/{file_source}/{info["stored_filename"]}'
        add_web_history(cid, 'received', entry)


@app.get('/')
def root():
    return {
        'dashboard': '/dashboard/',
        'standalone': '/dashboard/standalone.html',
        'health': '/health',
        'files': '/files',
        'connections': '/connections',
        'devices': '/devices',
        'discovery_port': DISCOVERY_PORT,
    }


@app.get('/health')
def health():
    return {'status': 'ok'}


@app.get('/connections')
def connections():
    devices = manager.devices()
    return {'count': len(devices), 'devices': [{'device_id': d, 'ip': manager.ip_for_device(d)} for d in devices]}


@app.get('/devices')
def devices():
    stored = []
    for d in DEVICES_DIR.iterdir() if DEVICES_DIR.exists() else []:
        if d.is_dir() and safe_device_id(d.name) == d.name:
            stored.append(d.name)
    return {'devices': sorted(set(stored) | set(manager.devices()))}


@app.get('/web-clients')
def web_clients(request: Request):
    token = _request_session(request)
    if not token or not valid_session(token):
        raise HTTPException(401, "PIN pairing required")
    owner_device_id = session_device(token)
    if not owner_device_id:
        raise HTTPException(401, "Pairing session is invalid")
    clients = []
    for d in WEB_CLIENTS_DIR.iterdir() if WEB_CLIENTS_DIR.exists() else []:
        if not d.is_dir():
            continue
        cid = safe_device_id(d.name)
        if not cid:
            continue
        meta = get_web_meta(cid)
        paired = safe_device_id(meta.get('paired_device_id', ''))
        if paired != owner_device_id or not valid_session(meta.get('server_session_token', ''), owner_device_id):
            continue
        sent = read_json(web_history_path(cid, 'sent'), [])
        received = read_json(web_history_path(cid, 'received'), [])
        clients.append({
            'web_client_id': cid,
            'paired_device_id': paired or None,
            'phone_ip': meta.get('phone_ip'),
            'created_at': meta.get('created_at'),
            'sent_count': len(sent),
            'received_count': len(received),
            'active': bool(paired),
        })
    return {'clients': clients}


@app.post('/web-client/disconnect')
def web_client_disconnect(request: Request, web_client_id: str = Form(...)):
    cid, paired, meta, token = _require_web_client_owner(request, web_client_id, require_paired=True)
    revoke_session(token)
    meta['paired_device_id'] = None
    meta.pop('phone_session_cookie', None)
    meta.pop('phone_ip', None)
    meta.pop('server_session_token', None)
    write_json(web_meta_path(cid), meta)
    return {'ok': True, 'web_client_id': cid}


def _pc_qr_payload():
    host = _lan_ipv4()
    return json.dumps({
        'photosync': 'pc-server',
        'version': 1,
        'server_url': f'http://{host}:{APP_PORT}',
        'pairing_pin': server_pairing_pin(),
    }, separators=(',', ':'))


@app.get('/api/server-qr')
def server_qr():
    qr = qrcode.QRCode(
        version=None,
        error_correction=qrcode.constants.ERROR_CORRECT_M,
        box_size=8,
        border=4,
        image_factory=SvgPathImage,
    )
    qr.add_data(_pc_qr_payload())
    qr.make(fit=True)
    image = qr.make_image()
    out = io.BytesIO()
    image.save(out)
    return Response(out.getvalue(), media_type='image/svg+xml', headers={'Cache-Control': 'no-store'})


@app.post('/web-client/session')
def web_client_session():
    client_id = uuid4().hex
    d = web_client_dir(client_id)
    write_json(d / 'client.json', {'created_at': datetime.now(timezone.utc).isoformat(), 'paired_device_id': None})
    write_json(d / 'sent.json', [])
    write_json(d / 'received.json', [])
    return {'web_client_id': client_id}


@app.get('/web-client/state')
def web_client_state(request: Request, web_client_id: str):
    cid, paired, meta, _token = _require_web_client_owner(request, web_client_id, require_paired=False)
    if not paired:
        return {'web_client_id': cid, 'paired_device_id': None, 'sent': [], 'received': []}
    return {
        'web_client_id': cid,
        'paired_device_id': paired,
        'sent': read_json(web_history_path(cid, 'sent'), []),
        'received': read_json(web_history_path(cid, 'received'), []),
    }


@app.post('/web-client/pair')
def web_client_pair(request: Request, web_client_id: str = Form(...), device_id: str = Form(...)):
    cid = safe_device_id(web_client_id)
    did = safe_device_id(device_id)
    if not cid or not did:
        raise HTTPException(400, 'web_client_id and device_id required')
    if did not in manager.devices():
        raise HTTPException(409, 'Selected phone is not connected')
    token = getattr(request.state, 'photosync_session_token', '') or ''
    if not token or not valid_session(token, did):
        raise HTTPException(401, 'PC server pairing session was not created')
    with _json_lock:
        meta = get_web_meta(cid)
        old_token = meta.get('server_session_token', '')
        meta['paired_device_id'] = did
        meta.pop('phone_session_cookie', None)
        meta['phone_ip'] = manager.ip_for_device(did)
        meta['server_session_token'] = token
        write_json(web_meta_path(cid), meta)
    if old_token and old_token != token:
        revoke_session(old_token)
    return {'ok': True, 'web_client_id': cid, 'paired_device_id': did}


@app.post('/web-client/unpair')
def web_client_unpair(request: Request, web_client_id: str = Form(...)):
    cid, _paired, meta, token = _require_web_client_owner(request, web_client_id, require_paired=True)
    revoke_session(token)
    meta['paired_device_id'] = None
    meta.pop('phone_session_cookie', None)
    meta.pop('phone_ip', None)
    meta.pop('server_session_token', None)
    write_json(web_meta_path(cid), meta)
    return {'ok': True}


@app.get('/web-client/files')
def web_client_files(request: Request, web_client_id: str, kind: str = 'sent'):
    if kind not in {'sent', 'received'}:
        raise HTTPException(400, 'invalid kind')
    cid, _paired, _meta, _token = _require_web_client_owner(request, web_client_id, require_paired=True)
    return read_json(web_history_path(cid, kind), [])


@app.get('/web-client/file/{web_client_id}/{device_id}/{source}/{filename}')
def web_client_file(request: Request, web_client_id: str, device_id: str, source: str, filename: str):
    cid = safe_device_id(web_client_id)
    did = safe_device_id(device_id)
    filename = Path(filename).name
    if source not in {'app', 'received', 'web'}:
        raise HTTPException(404, 'Not found')
    session_token = _request_session(request)
    if session_device(session_token) != did:
        raise HTTPException(403, 'Access denied to foreign device files')
    meta = get_web_meta(cid)
    if meta.get('server_session_token', '') != session_token:
        raise HTTPException(403, 'File session does not match this web client')
    allowed = False
    for kind in ('sent', 'received'):
        for item in read_json(web_history_path(cid, kind), []):
            if safe_device_id(item.get('device_id', '')) == did and item.get('stored_filename') == filename:
                allowed = True
                break
        if allowed:
            break
    if not allowed:
        raise HTTPException(403, 'File is not part of this web client')
    uploads, downloads = device_dirs(did)
    path = (uploads if source == 'app' else downloads) / filename
    if not path.is_file():
        raise HTTPException(404, 'Not found')
    return FileResponse(path)


@app.get('/files')
def files(request: Request, source: str | None = None, device_id: str | None = None, all: bool = False):
    if all:
        return []
    owner = request_owner_id(request, device_id or '')
    uploads, downloads = device_dirs(owner)
    if source == 'app':
        return list_dir(uploads, 'app', owner)
    if source == 'received':
        return list_dir(downloads, 'received', owner)
    if source == 'web':
        if not downloads.exists():
            return []
        items = [p for p in downloads.iterdir() if p.is_file() and ('__web__' in p.name or '__received__' in p.name)]
        items.sort(key=lambda p: p.stat().st_mtime, reverse=True)
        return [file_info(p, 'web', owner) for p in items]
    return list_dir(uploads, 'app', owner) + list_dir(downloads, 'received', owner)


@app.get('/files/{device_id}/{source}/{filename}')
def get_file(request: Request, device_id: str, source: str, filename: str):
    device_id = safe_device_id(device_id)
    filename = Path(filename).name
    if source not in {'app', 'received', 'web'}:
        raise HTTPException(404, 'Not found')
    session_token = _request_session(request)
    session_device_id = session_device(session_token)
    if session_device_id:
        if session_device_id != device_id:
            raise HTTPException(403, 'Access denied to foreign device files')
    else:
        if not getattr(request.state, 'photosync_app_authenticated', False):
            raise HTTPException(403, 'Access denied to foreign device files')
        app_device_id = safe_device_id(getattr(request.state, 'photosync_app_device_id', ''))
        if app_device_id != device_id:
            raise HTTPException(403, 'Access denied to foreign device files')
    uploads, downloads = device_dirs(device_id)
    path = (uploads if source == 'app' else downloads) / filename
    if not path.is_file():
        raise HTTPException(404, 'Not found')
    return FileResponse(path)


@app.websocket('/ws')
async def websocket_endpoint(websocket: WebSocket):
    supplied_pin = (websocket.query_params.get('pairing_pin', '') or websocket.headers.get('X-PhotoSync-Server-PIN', '')).strip()
    if not valid_server_pairing_pin(supplied_pin):
        await websocket.close(code=1008, reason='PC server pairing PIN required')
        return
    supplied = safe_device_id(websocket.query_params.get('device_id', '') or websocket.headers.get('X-PhotoSync-Device-ID', ''))
    transport_ip = _normalize_ip(websocket.client.host if websocket.client else 'unknown')
    advertised_ip = (websocket.query_params.get('device_ip', '') or '').strip()
    try:
        advertised_ok = ipaddress.ip_address(advertised_ip).is_private
    except ValueError:
        advertised_ok = False
    host = transport_ip
    device_id = supplied or ip_owner_id(host)
    device_dirs(device_id)
    await manager.connect(websocket, device_id, host=host, advertised_ip=advertised_ip if advertised_ok else '')
    try:
        await manager.send(websocket, {
            'type': 'connection_info',
            'device_id': device_id,
            'ip': host,
            'advertised_ip': advertised_ip if advertised_ok else '',
            'connections': len(manager.devices()),
        })
        await manager.broadcast({'type': 'connections_changed', 'count': len(manager.devices())})
        while True:
            try:
                await asyncio.wait_for(websocket.receive_text(), timeout=WS_HEARTBEAT_SECONDS)
            except asyncio.TimeoutError:
                await manager.send(websocket, {'type': 'ping'})
    except WebSocketDisconnect:
        pass
    except Exception:
        logger.debug("PhotoSync WebSocket closed for device %s", device_id, exc_info=True)
    finally:
        manager.disconnect(websocket)
        try:
            await manager.broadcast({'type': 'connections_changed', 'count': len(manager.devices())})
        except Exception:
            pass


@app.post('/upload-stream')
async def upload_stream(request: Request, source: str = 'app', filename: str = 'file', device_id: str = ''):
    source = source if source in {'app', 'received'} else 'app'
    owner = request_owner_id(request, device_id)
    uploads, downloads = device_dirs(owner)
    folder = uploads if source == 'app' else downloads
    original = safe_name(filename)
    transfer_id = uuid4().hex
    content_length = request.headers.get('content-length')
    try:
        total = int(content_length) if content_length else 0
    except ValueError:
        raise HTTPException(400, 'Invalid Content-Length')
    if total < 0:
        raise HTTPException(400, 'Invalid Content-Length')

    destination = folder / f'{transfer_id}__{source}__{owner}__{original}'
    received = 0
    last = -1
    try:
        with destination.open('wb') as output:
            async for chunk in request.stream():
                if not chunk:
                    continue
                await asyncio.to_thread(output.write, chunk)
                received += len(chunk)
                if total > 0 and received > total:
                    raise HTTPException(400, 'Request body is larger than declared Content-Length')
                if total > 0:
                    percent = min(100, int(received * 100 / total))
                    if percent != last:
                        last = percent
                        if source != 'app':
                            try:
                                await manager.send_to_device(owner, {
                                    'type': 'upload_progress',
                                    'transfer_id': transfer_id,
                                    'source': source,
                                    'device_id': owner,
                                    'filename': original,
                                    'received': received,
                                    'total': total,
                                    'percent': percent,
                                })
                            except Exception:
                                logger.warning("Could not send upload progress to device %s", owner, exc_info=True)
            if received <= 0:
                raise HTTPException(400, 'Empty upload')
            if total > 0 and received != total:
                raise HTTPException(400, 'Incomplete upload')
    except HTTPException as exc:
        try:
            destination.unlink(missing_ok=True)
        except Exception:
            pass
        if source != 'app':
            await manager.send_to_device(owner, {
                'type': 'upload_failed',
                'transfer_id': transfer_id,
                'source': source,
                'device_id': owner,
                'filename': original,
                'error': str(exc.detail),
            })
        raise
    except Exception as exc:
        try:
            destination.unlink(missing_ok=True)
        except Exception:
            pass
        if source != 'app':
            await manager.send_to_device(owner, {
                'type': 'upload_failed',
                'transfer_id': transfer_id,
                'source': source,
                'device_id': owner,
                'filename': original,
                'error': str(exc),
            })
        raise HTTPException(500, f'Stream upload failed: {exc}')

    info = file_info(destination, source, owner)
    info['content_type'] = request.headers.get('content-type', 'application/octet-stream')
    info['transfer_id'] = transfer_id
    if source != 'app':
        try:
            await manager.send_to_device(owner, {'type': 'file_uploaded', **info})
        except Exception:
            logger.warning("Upload completed but completion event failed for device %s", owner, exc_info=True)
    try:
        append_received_to_paired_web_clients(owner, info)
    except Exception:
        logger.exception("Upload completed but paired web-client history update failed for device %s", owner)
    return info


@app.post('/upload')
async def upload_file(
    request: Request,
    file: UploadFile = File(...),
    source: str = Form('unknown'),
    device_id: str = Form(''),
    target_device_id: str = Form(''),
    web_client_id: str = Form(''),
):
    source = source if source in {'web', 'app', 'unknown'} else 'unknown'
    if source == 'web':
        cid, paired_device, _meta, _token = _require_web_client_owner(request, web_client_id, require_paired=True)
        requested_device = safe_device_id(target_device_id)
        if requested_device and requested_device != paired_device:
            raise HTTPException(403, 'Web client is not paired with the selected phone')
        did = requested_device or paired_device
        if did not in manager.devices():
            raise HTTPException(409, f'Phone {did} is not connected')
        original = safe_name(file.filename)
        transfer_id = uuid4().hex
        _uploads, downloads = device_dirs(did)
        total = int(file.size or 0)
        destination = downloads / f'{transfer_id}__received__{did}__{original}'
        received = 0
        last = -1
        try:
            with destination.open('wb') as output:
                while True:
                    chunk = await file.read(1024 * 1024)
                    if not chunk:
                        break
                    await asyncio.to_thread(output.write, chunk)
                    received += len(chunk)
                    if total and received > total:
                        raise HTTPException(400, 'Request body is larger than declared file size')
                    percent = min(100, int(received * 100 / total)) if total else 0
                    if percent != last:
                        last = percent
                        try:
                            await manager.send_to_device(did, {
                                'type': 'upload_progress',
                                'transfer_id': transfer_id,
                                'source': 'web',
                                'device_id': did,
                                'filename': original,
                                'received': received,
                                'total': total,
                                'percent': percent,
                            })
                        except Exception:
                            logger.warning("Could not send PC relay upload progress to device %s", did, exc_info=True)
            if received <= 0:
                raise HTTPException(400, 'Empty file')
            if total and received != total:
                raise HTTPException(400, 'Incomplete upload')
        except HTTPException:
            try:
                destination.unlink(missing_ok=True)
            except OSError:
                pass
            raise
        except Exception as exc:
            try:
                destination.unlink(missing_ok=True)
            except OSError:
                pass
            logger.exception("PC relay upload failed for device %s", did)
            raise HTTPException(500, f"PC relay upload failed: {type(exc).__name__}") from exc
        info = file_info(destination, 'received', did)
        info.update({
            'source': 'received',
            'transfer_id': transfer_id,
            'content_type': file.content_type or 'application/octet-stream',
        })
        entry = dict(info)
        entry['source'] = 'web'
        entry['url'] = f'/web-client/file/{cid}/{did}/web/{destination.name}'
        entry['device_id'] = did
        try:
            add_web_history(cid, 'sent', entry)
        except Exception as exc:
            try:
                destination.unlink(missing_ok=True)
            except OSError:
                pass
            logger.exception("Could not persist web upload history")
            raise HTTPException(500, f"Could not save transfer history: {type(exc).__name__}") from exc
        try:
            await manager.send_to_device(did, {'type': 'file_uploaded', **info})
        except Exception:
            logger.warning("PC relay upload completed but notification failed for device %s", did, exc_info=True)
        return entry

    owner = request_owner_id(request, device_id)
    uploads, downloads = device_dirs(owner)
    stored_source = 'app' if source == 'app' else 'received'
    folder = uploads if stored_source == 'app' else downloads
    original = safe_name(file.filename)
    transfer_id = uuid4().hex
    total = int(file.size or 0)
    received = 0
    last = -1
    destination = folder / f'{transfer_id}__{stored_source}__{owner}__{original}'
    try:
        with destination.open('wb') as output:
            while True:
                chunk = await file.read(4 * 1024 * 1024)
                if not chunk:
                    break
                await asyncio.to_thread(output.write, chunk)
                received += len(chunk)
                if total > 0 and received > total:
                    raise HTTPException(400, 'Request body is larger than declared file size')
                if total > 0 and source != 'app':
                    percent = min(100, int(received * 100 / total))
                    if percent != last:
                        last = percent
                        await manager.send_to_device(owner, {
                            'type': 'upload_progress',
                            'transfer_id': transfer_id,
                            'source': source,
                            'device_id': owner,
                            'filename': original,
                            'received': received,
                            'total': total,
                            'percent': percent,
                        })
        if received <= 0:
            raise HTTPException(400, 'Empty file')
        if total > 0 and received != total:
            raise HTTPException(400, 'Incomplete upload')
    except Exception:
        try:
            destination.unlink(missing_ok=True)
        except OSError:
            pass
        raise
    info = file_info(destination, stored_source, owner)
    info['content_type'] = file.content_type or 'application/octet-stream'
    info['transfer_id'] = transfer_id
    if source != 'app':
        try:
            await manager.send_to_device(owner, {'type': 'file_uploaded', **info})
        except Exception:
            logger.warning("Upload completed but notification failed for device %s", owner, exc_info=True)
    try:
        append_received_to_paired_web_clients(owner, info)
    except Exception:
        logger.exception("Could not update paired web-client history for transfer %s", transfer_id)
    return info


def _account_session_cookie(response, token):
    response.set_cookie(
        key='photosync_account_session',
        value=token,
        max_age=ACCOUNT_SESSION_TTL_SECONDS,
        httponly=True,
        samesite='lax',
        secure=False,
        path='/',
    )


def _account_session_token(request: Request):
    return request.cookies.get('photosync_account_session', '') or request.headers.get('X-PhotoSync-Account-Session', '')


def _account_user(token):
    if not token:
        return None
    now = time.time()
    with _account_session_lock:
        expired = [key for key, value in _account_sessions.items() if value.get('expires', 0) <= now]
        for key in expired:
            _account_sessions.pop(key, None)
        data = _account_sessions.get(token)
        if not data:
            return None
        return data.get('username')


@app.post('/account/signup')
def account_signup(
    name: str = Form(...),
    mobile: str = Form(...),
    username: str = Form(...),
    email: str = Form(...),
    password: str = Form(...),
):
    name = _clean_text(name, 80)
    mobile = re.sub(r'[^0-9+ -]', '', mobile or '').strip()[:20]
    username = re.sub(r'[^A-Za-z0-9_.-]', '', username or '').lower()[:32]
    email = _clean_text(email, 160).lower()
    if not name or not mobile or not username or not email or len(password) < 8:
        raise HTTPException(400, 'Name, mobile, username, email and an 8+ character password are required')
    if '@' not in email:
        raise HTTPException(400, 'Enter a valid email')
    with _accounts_lock:
        accounts = _load_accounts()
        if username in accounts or any(a.get('email') == email for a in accounts.values()):
            raise HTTPException(409, 'Username or email already exists')
        salt, digest = _password_hash(password)
        accounts[username] = {
            'name': name,
            'mobile': mobile,
            'username': username,
            'email': email,
            'password_salt': salt,
            'password_hash': digest,
            'created_at': datetime.now(timezone.utc).isoformat(),
        }
        _save_accounts(accounts)
    return {
        'ok': True,
        'message': 'Account created',
        'account': {'name': name, 'mobile': mobile, 'username': username, 'email': email},
    }


@app.post('/account/login')
def account_login(email: str = Form(...), password: str = Form(...)):
    email = _clean_text(email, 160).lower()
    with _accounts_lock:
        accounts = _load_accounts()
        account = next((a for a in accounts.values() if a.get('email') == email), None)
    if not account or not _verify_password(password, account.get('password_salt', ''), account.get('password_hash', '')):
        raise HTTPException(401, 'Invalid email or password')
    token = secrets.token_urlsafe(32)
    with _account_session_lock:
        _account_sessions[token] = {
            'username': account.get('username', ''),
            'expires': time.time() + ACCOUNT_SESSION_TTL_SECONDS,
        }
    response = Response(
        content=json.dumps({
            'ok': True,
            'message': 'Login successful',
            'account': {k: account.get(k, '') for k in ('name', 'mobile', 'username', 'email')},
            'account_session_token': token,
            'expires_in_seconds': ACCOUNT_SESSION_TTL_SECONDS,
        }),
        media_type='application/json',
    )
    _account_session_cookie(response, token)
    return response


@app.get('/account/me')
def account_me(request: Request):
    username = _account_user(_account_session_token(request))
    if not username:
        raise HTTPException(401, 'Account login required')
    with _accounts_lock:
        account = _load_accounts().get(username)
    if not account:
        raise HTTPException(401, 'Account login required')
    return {'authenticated': True, 'account': {k: account.get(k, '') for k in ('name', 'mobile', 'username', 'email')}}


@app.post('/account/logout')
def account_logout(request: Request):
    token = _account_session_token(request)
    if token:
        with _account_session_lock:
            _account_sessions.pop(token, None)
    response = Response(content=json.dumps({'ok': True}), media_type='application/json')
    response.delete_cookie('photosync_account_session', path='/')
    return response


@app.post('/feedback')
def feedback(message: str = Form(...), email: str = Form(''), username: str = Form('')):
    message = _clean_text(message, 2000)
    email = _clean_text(email, 160).lower()
    username = _clean_text(username, 32)
    if not message:
        raise HTTPException(400, 'Feedback message is required')
    entry = {
        'message': message,
        'email': email,
        'username': username,
        'created_at': datetime.now(timezone.utc).isoformat(),
    }
    with _feedback_lock:
        with FEEDBACK_FILE.open('a', encoding='utf-8') as f:
            f.write(json.dumps(entry, ensure_ascii=False) + '\n')
    return {'ok': True, 'message': 'Feedback received'}


def discovery_loop():
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind(('0.0.0.0', DISCOVERY_PORT))
        while True:
            data, addr = sock.recvfrom(1024)
            if data.decode('utf-8', errors='ignore').strip() != DISCOVERY_TOKEN:
                continue
            sock.sendto(json.dumps({'service': 'PHOTOSYNC', 'version': 1, 'port': APP_PORT}).encode(), addr)
    except OSError as exc:
        logger.warning("LAN discovery listener on UDP port %d stopped: %s", DISCOVERY_PORT, exc)
    finally:
        sock.close()


if __name__ == '__main__':
    import uvicorn
    uvicorn.run(app, host='0.0.0.0', port=APP_PORT)
