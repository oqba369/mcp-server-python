#!/usr/bin/env python3
"""Semanty Ubuntu Desktop Agent: protected local desktop controls exposed through MCP."""
from __future__ import annotations
import base64, functools, hashlib, html, json, logging, logging.handlers, os, queue, re, secrets, shlex, shutil, sqlite3, subprocess, sys, threading, time, traceback
from pathlib import Path
from urllib.parse import parse_qsl, urlencode, urlsplit, urlunsplit
import uvicorn
from mcp.server.fastmcp import FastMCP, Image
from mcp.server.transport_security import TransportSecuritySettings
from starlette.requests import Request
from starlette.responses import HTMLResponse, JSONResponse, RedirectResponse
from wayland_portal import get_wayland_portal

APP_NAME="Semanty PC Agent"
CONFIG_DIR=Path.home()/".config"/"semanty-pc-agent"
CACHE_DIR=Path.home()/".cache"/"semanty-pc-agent"
CONFIG_FILE=CONFIG_DIR/"config.json"
DB_FILE=CONFIG_DIR/"oauth.sqlite3"
LOG_FILE=CONFIG_DIR/"agent.log"
PORT=8766
MAX_TEXT_BYTES=200_000
CONFIG_DIR.mkdir(parents=True,exist_ok=True)
CACHE_DIR.mkdir(parents=True,exist_ok=True)
os.chmod(CONFIG_DIR, 0o700)
os.chmod(CACHE_DIR, 0o700)

# Shared structured logging: live GUI queue + rotating, owner-only log files.
# Request bodies, PINs, tokens, typed text and terminal command contents are
# intentionally excluded from diagnostic messages.
LOG_QUEUE = queue.Queue(maxsize=10000)
class _UiQueueHandler(logging.Handler):
    def emit(self, record):
        try:
            LOG_QUEUE.put_nowait(self.format(record))
        except queue.Full:
            pass

_log_format = logging.Formatter("%(asctime)s | %(levelname)s | %(threadName)s | %(message)s")
_file_handler = logging.handlers.RotatingFileHandler(
    LOG_FILE, maxBytes=2_000_000, backupCount=4, encoding="utf-8"
)
_file_handler.setFormatter(_log_format)
_ui_handler = _UiQueueHandler()
_ui_handler.setFormatter(_log_format)
_root_logger = logging.getLogger()
_root_logger.setLevel(logging.INFO)
_root_logger.addHandler(_file_handler)
_root_logger.addHandler(_ui_handler)
os.chmod(LOG_FILE, 0o600)
logger = logging.getLogger("semanty_pc_agent")
logger.setLevel(logging.DEBUG)
for _noisy_logger in ("httpx", "httpcore", "urllib3"):
    logging.getLogger(_noisy_logger).setLevel(logging.WARNING)

def _uncaught_exception(exc_type, exc_value, exc_tb):
    if issubclass(exc_type, KeyboardInterrupt):
        sys.__excepthook__(exc_type, exc_value, exc_tb)
        return
    logger.critical("Uncaught main-thread exception", exc_info=(exc_type, exc_value, exc_tb))

def _uncaught_thread_exception(args):
    logger.critical(
        "Uncaught exception in thread %s",
        getattr(args.thread, "name", "unknown"),
        exc_info=(args.exc_type, args.exc_value, args.exc_traceback),
    )

sys.excepthook = _uncaught_exception
threading.excepthook = _uncaught_thread_exception
DEFAULT={"public_hostname":"pc-mcp.semanty.tech","cloudflare_token":"","owner_pin_salt":"","owner_pin_hash":"","remote_control_enabled":False,"terminal_enabled":False,"admin_terminal_enabled":False,"file_write_enabled":False,"file_read_enabled":False}

def load_config():
    try: return {**DEFAULT,**json.loads(CONFIG_FILE.read_text(encoding="utf-8"))}
    except Exception: return dict(DEFAULT)

def save_config(data):
    temp=CONFIG_FILE.with_suffix(".tmp")
    temp.write_text(json.dumps({**DEFAULT,**data},indent=2),encoding="utf-8")
    os.chmod(temp,0o600); temp.replace(CONFIG_FILE); os.chmod(CONFIG_FILE,0o600)

def public_base():
    host=load_config()["public_hostname"].strip().lower()
    if not re.fullmatch(r"[a-z0-9.-]+",host): host="pc.semanty.tech"
    return "https://"+host

def resource_url(): return public_base()+"/mcp"
def db():
    c=sqlite3.connect(DB_FILE,timeout=10); c.row_factory=sqlite3.Row
    c.execute("PRAGMA journal_mode=WAL"); return c

with db() as c:
    c.executescript("""
    CREATE TABLE IF NOT EXISTS clients(client_id TEXT PRIMARY KEY,client_name TEXT,redirect_uris TEXT NOT NULL);
    CREATE TABLE IF NOT EXISTS auth_requests(request_id TEXT PRIMARY KEY,client_id TEXT NOT NULL,redirect_uri TEXT NOT NULL,state TEXT NOT NULL,challenge TEXT NOT NULL,resource TEXT NOT NULL,expires INTEGER NOT NULL);
    CREATE TABLE IF NOT EXISTS auth_codes(code_hash TEXT PRIMARY KEY,client_id TEXT NOT NULL,redirect_uri TEXT NOT NULL,challenge TEXT NOT NULL,resource TEXT NOT NULL,expires INTEGER NOT NULL);
    CREATE TABLE IF NOT EXISTS tokens(token_hash TEXT PRIMARY KEY,client_id TEXT NOT NULL,resource TEXT NOT NULL,kind TEXT NOT NULL,expires INTEGER);
    CREATE TABLE IF NOT EXISTS pin_failures(source TEXT PRIMARY KEY,failures INTEGER NOT NULL,lock_until INTEGER NOT NULL);
    """)

def log_event(message):
    safe=re.sub(r"(?i)(token|password|pin)=\S+",r"\1=[redacted]",str(message))
    logger.info("%s", safe[:2000])

def logged_tool(fn):
    """Log MCP tool lifecycle and safe argument names, never argument values."""
    @functools.wraps(fn)
    def wrapped(*args, **kwargs):
        arg_names = list(fn.__code__.co_varnames[:fn.__code__.co_argcount])
        logger.info("MCP TOOL START %s | arguments=%s", fn.__name__, ",".join(arg_names) or "none")
        started = time.monotonic()
        try:
            result = fn(*args, **kwargs)
        except Exception as exc:
            # Preserve the complete traceback and code locations, but redact
            # every string-valued tool argument so typed text, file paths,
            # and terminal command contents cannot leak through exception text.
            safe_trace = traceback.format_exc()
            names = list(fn.__code__.co_varnames[:fn.__code__.co_argcount])
            private_values = list(args) + list(kwargs.values())
            for value in private_values:
                if isinstance(value, str) and value:
                    safe_trace = safe_trace.replace(value, "[redacted argument]")
            logger.error(
                "MCP TOOL ERROR %s | %s | arguments=%s\\n%s",
                fn.__name__, type(exc).__name__, ",".join(names) or "none", safe_trace
            )
            raise
        elapsed = (time.monotonic() - started) * 1000
        if isinstance(result, list):
            summary = f"{len(result)} item(s)"
        elif isinstance(result, dict):
            summary = "fields=" + ",".join(sorted(result.keys())[:20])
        else:
            summary = type(result).__name__
        logger.info("MCP TOOL OK %s | %s | %.0f ms", fn.__name__, summary, elapsed)
        return result
    return wrapped

class RequestLogMiddleware:
    """Record HTTP method/path/status and trace uncaught ASGI exceptions."""
    def __init__(self, app):
        self.app = app
    async def __call__(self, scope, receive, send):
        if scope.get("type") != "http":
            await self.app(scope, receive, send)
            return
        method = scope.get("method", "?")
        path = scope.get("path", "?")  # query string intentionally excluded
        started = time.monotonic()
        status = 0
        async def send_logged(message):
            nonlocal status
            if message.get("type") == "http.response.start":
                status = message.get("status", 0)
            await send(message)
        try:
            await self.app(scope, receive, send_logged)
        except BaseException:
            logger.exception("HTTP HANDLER ERROR %s %s", method, path)
            raise
        finally:
            elapsed = (time.monotonic() - started) * 1000
            logger.info("HTTP %s %s -> %s | %.0f ms", method, path, status or "no-response", elapsed)

def token_hash(v): return hashlib.sha256(v.encode()).hexdigest()
def hash_pin(pin):
    salt=secrets.token_bytes(16); digest=hashlib.pbkdf2_hmac("sha256",pin.encode(),salt,210_000)
    return salt.hex(),digest.hex()
def pin_matches(pin):
    cfg=load_config()
    if not cfg["owner_pin_salt"] or not cfg["owner_pin_hash"]: return False
    digest=hashlib.pbkdf2_hmac("sha256",pin.encode(),bytes.fromhex(cfg["owner_pin_salt"]),210_000)
    return secrets.compare_digest(digest.hex(),cfg["owner_pin_hash"])
def form_values(body): return dict(parse_qsl(body.decode("utf-8","replace"),keep_blank_values=True))
def oauth_error(message,status=400):
    return JSONResponse({"error":"invalid_request","error_description":message},status_code=status,headers={"Cache-Control":"no-store"})
def append_query(uri,values):
    p=urlsplit(uri); q=dict(parse_qsl(p.query,keep_blank_values=True)); q.update(values)
    return urlunsplit((p.scheme,p.netloc,p.path,urlencode(q),p.fragment))

mcp=FastMCP(
    "Semanty Ubuntu Desktop",
    transport_security=TransportSecuritySettings(
        enable_dns_rebinding_protection=True,
        allowed_hosts=[
            "pc-mcp.semanty.tech",
            "pc-mcp.semanty.tech:*",
            "127.0.0.1",
            "127.0.0.1:*",
            "localhost",
            "localhost:*",
        ],
        allowed_origins=[
            "https://pc-mcp.semanty.tech",
            "http://127.0.0.1",
            "http://localhost",
        ],
    ),
)

@mcp.custom_route("/health",methods=["GET"])
async def health(request:Request):
    c=load_config()
    return JSONResponse({"status":"ok","service":"semanty-ubuntu-desktop","mcp_endpoint":resource_url(),
      "remote_control_enabled":c["remote_control_enabled"],"terminal_enabled":c["terminal_enabled"],
      "file_write_enabled":c["file_write_enabled"],"file_read_enabled":c["file_read_enabled"],"admin_terminal_enabled":c["admin_terminal_enabled"],"pkexec_available":bool(shutil.which("pkexec")),
      "session_type":_desktop_session_type(),"desktop":os.environ.get("XDG_CURRENT_DESKTOP",os.environ.get("DESKTOP_SESSION","unknown")),
      "desktop_backend":desktop_backend(),"wayland_display_available":bool(os.environ.get("WAYLAND_DISPLAY")),
      "x11_display_available":bool(os.environ.get("DISPLAY"))})

@mcp.custom_route("/.well-known/oauth-protected-resource",methods=["GET"])
async def protected_resource_root(request:Request):
    return JSONResponse({"resource":resource_url(),"authorization_servers":[public_base()],"bearer_methods_supported":["header"],"scopes_supported":["mcp"],"resource_documentation":public_base()})

@mcp.custom_route("/.well-known/oauth-protected-resource/mcp",methods=["GET"])
async def protected_resource(request:Request):
    return JSONResponse({"resource":resource_url(),"authorization_servers":[public_base()],
      "bearer_methods_supported":["header"],"scopes_supported":["mcp"],"resource_documentation":public_base()})

@mcp.custom_route("/.well-known/oauth-authorization-server",methods=["GET"])
async def authorization_server(request:Request):
    b=public_base()
    return JSONResponse({"issuer":b,"authorization_endpoint":b+"/oauth/authorize","token_endpoint":b+"/oauth/token",
      "registration_endpoint":b+"/oauth/register","revocation_endpoint":b+"/oauth/revoke",
      "response_types_supported":["code"],"response_modes_supported":["query"],
      "grant_types_supported":["authorization_code","refresh_token"],"code_challenge_methods_supported":["S256"],
      "token_endpoint_auth_methods_supported":["none"],"revocation_endpoint_auth_methods_supported":["none"],
      "scopes_supported":["mcp"],"client_id_metadata_document_supported":False})

@mcp.custom_route("/oauth/register",methods=["POST"])
async def register_client(request:Request):
    try:
        body=await request.json(); redirects=body.get("redirect_uris",[])
        if not isinstance(redirects,list) or not 1<=len(redirects)<=10: return oauth_error("Provide one to ten redirect_uris.")
        if not all(isinstance(u,str) and (u.startswith("https://") or u.startswith("http://127.0.0.1") or u.startswith("http://localhost")) for u in redirects):
            return oauth_error("Redirect URIs must use HTTPS or localhost.")
        cid=secrets.token_urlsafe(24); redirects=sorted(set(redirects))
        with db() as c: c.execute("INSERT INTO clients VALUES(?,?,?)",(cid,str(body.get("client_name","MCP client"))[:100],json.dumps(redirects)))
        return JSONResponse({"client_id":cid,"client_name":str(body.get("client_name","Semanty PC client")),
          "redirect_uris":redirects,"grant_types":["authorization_code","refresh_token"],"response_types":["code"],
          "token_endpoint_auth_method":"none"},status_code=201,headers={"Cache-Control":"no-store"})
    except Exception: return oauth_error("Invalid dynamic client registration request.")

@mcp.custom_route("/oauth/authorize",methods=["GET"])
async def authorize(request:Request):
    q=request.query_params; cid=q.get("client_id",""); redirect=q.get("redirect_uri","")
    state=q.get("state",""); challenge=q.get("code_challenge","")
    if q.get("response_type")!="code" or q.get("code_challenge_method")!="S256": return oauth_error("Authorization code with PKCE S256 is required.")
    if not cid or not redirect or not state or not challenge: return oauth_error("Missing OAuth authorization parameters.")
    with db() as c: row=c.execute("SELECT redirect_uris FROM clients WHERE client_id=?",(cid,)).fetchone()
    if not row or redirect not in json.loads(row["redirect_uris"]): return oauth_error("Unknown client or redirect URI.")
    resource=q.get("resource",resource_url())
    if resource!=resource_url(): return oauth_error("Resource does not match this MCP server.")
    if not load_config()["owner_pin_hash"]: return HTMLResponse("<h2>Set an owner PIN in the Semanty PC Agent app before connecting.</h2>",status_code=503)
    rid=secrets.token_urlsafe(24)
    with db() as c: c.execute("INSERT INTO auth_requests VALUES(?,?,?,?,?,?,?)",(rid,cid,redirect,state,challenge,resource,int(time.time())+600))
    page=f"""<!doctype html><meta name=viewport content='width=device-width,initial-scale=1'><title>Approve Semanty PC access</title>
    <style>body{{font:16px system-ui;max-width:520px;margin:8vh auto;padding:24px;background:#f5f6f8;color:#18202b}}main{{background:white;padding:28px;border-radius:16px;box-shadow:0 8px 32px #0001}}input,button{{font:inherit;padding:12px;border-radius:9px;width:100%;box-sizing:border-box;margin-top:12px}}button{{background:#1769d2;color:white;border:0;font-weight:600}}</style>
    <main><h2>Allow ChatGPT to access this Ubuntu PC?</h2><p>Approve only if you started this connection. Access is limited by the switches in the local app.</p>
    <form method=post action='/oauth/authorize/approve'><input type=hidden name=request_id value='{html.escape(rid)}'>
    <label>Owner PIN</label><input name=pin type=password autocomplete=off required><button type=submit>Approve connection</button></form></main>"""
    return HTMLResponse(page,headers={"Cache-Control":"no-store"})

@mcp.custom_route("/oauth/authorize/approve",methods=["POST"])
async def approve(request:Request):
    f=form_values(await request.body()); rid,pin=f.get("request_id",""),f.get("pin","")
    source=request.client.host if request.client else "unknown"; now=int(time.time())
    with db() as c:
        failed=c.execute("SELECT failures,lock_until FROM pin_failures WHERE source=?",(source,)).fetchone()
        if failed and failed["lock_until"]>now: return HTMLResponse("<h2>Too many incorrect PIN attempts. Try again later.</h2>",status_code=429)
        if not pin_matches(pin):
            count=(failed["failures"]+1) if failed else 1; lock_until=now+3600 if count>=3 else 0
            c.execute("INSERT OR REPLACE INTO pin_failures VALUES(?,?,?)",(source,count,lock_until))
            return HTMLResponse("<h2>PIN incorrect. Return to the MCP client and retry.</h2>",status_code=403)
        c.execute("DELETE FROM pin_failures WHERE source=?",(source,))
        row=c.execute("SELECT * FROM auth_requests WHERE request_id=?",(rid,)).fetchone()
        if not row or row["expires"]<int(time.time()): return oauth_error("Authorization request expired.")
        c.execute("DELETE FROM auth_requests WHERE request_id=?",(rid,))
        code=secrets.token_urlsafe(32)
        c.execute("INSERT INTO auth_codes VALUES(?,?,?,?,?,?)",(token_hash(code),row["client_id"],row["redirect_uri"],row["challenge"],row["resource"],int(time.time())+300))
    log_event("OAuth client approved by local owner PIN.")
    return RedirectResponse(append_query(row["redirect_uri"],{"code":code,"state":row["state"]}),status_code=302)

@mcp.custom_route("/oauth/token",methods=["POST"])
async def token_endpoint(request:Request):
    f=form_values(await request.body()); grant=f.get("grant_type",""); cid=f.get("client_id","")
    if grant=="authorization_code":
        code=f.get("code",""); redirect=f.get("redirect_uri",""); verifier=f.get("code_verifier","")
        if not re.fullmatch(r"[A-Za-z0-9._~-]{43,128}",verifier): return oauth_error("Invalid PKCE verifier.")
        expected=base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).decode().rstrip("=")
        with db() as c:
            row=c.execute("SELECT * FROM auth_codes WHERE code_hash=?",(token_hash(code),)).fetchone()
            if not row or row["expires"]<int(time.time()) or row["client_id"]!=cid or row["redirect_uri"]!=redirect or not secrets.compare_digest(row["challenge"],expected):
                return oauth_error("Authorization code, client, redirect URI, or PKCE verifier is invalid.")
            c.execute("DELETE FROM auth_codes WHERE code_hash=?",(token_hash(code),)); resource=row["resource"]
    elif grant=="refresh_token":
        refresh=f.get("refresh_token","")
        with db() as c:
            row=c.execute("SELECT * FROM tokens WHERE token_hash=? AND kind='refresh'",(token_hash(refresh),)).fetchone()
            if not row or row["client_id"]!=cid or (row["expires"] and row["expires"]<int(time.time())): return oauth_error("Refresh token is invalid or expired.")
            resource=row["resource"]; c.execute("DELETE FROM tokens WHERE token_hash=?",(token_hash(refresh),))
    else: return oauth_error("Unsupported grant_type.")
    access=secrets.token_urlsafe(36); refresh=secrets.token_urlsafe(48)
    with db() as c:
        c.execute("INSERT INTO tokens VALUES(?,?,?,?,?)",(token_hash(access),cid,resource,"access",int(time.time())+3600))
        c.execute("INSERT INTO tokens VALUES(?,?,?,?,?)",(token_hash(refresh),cid,resource,"refresh",int(time.time())+30*86400))
    return JSONResponse({"access_token":access,"token_type":"Bearer","expires_in":3600,"refresh_token":refresh,"scope":"mcp"},headers={"Cache-Control":"no-store"})

@mcp.custom_route("/oauth/revoke",methods=["POST"])
async def revoke(request:Request):
    f=form_values(await request.body())
    with db() as c: c.execute("DELETE FROM tokens WHERE token_hash=?",(token_hash(f.get("token","")),))
    return JSONResponse({},headers={"Cache-Control":"no-store"})

class AuthGate:
    def __init__(self,app): self.app=app
    async def __call__(self,scope,receive,send):
        if scope["type"]=="http" and scope.get("path","").rstrip("/")=="/mcp":
            h={k.decode().lower():v.decode() for k,v in scope.get("headers",[])}
            a=h.get("authorization",""); bearer=a[7:] if a.lower().startswith("bearer ") else ""
            valid=False
            if bearer:
                with db() as c: row=c.execute("SELECT resource,expires FROM tokens WHERE token_hash=? AND kind='access'",(token_hash(bearer),)).fetchone()
                valid=bool(row and row["expires"]>=int(time.time()) and row["resource"]==resource_url())
            if not valid:
                body=json.dumps({"error":"unauthorized","error_description":"A valid OAuth access token is required."}).encode()
                await send({"type":"http.response.start","status":401,"headers":[(b"content-type",b"application/json"),(b"cache-control",b"no-store"),(b"www-authenticate",f'Bearer resource_metadata="{public_base()}/.well-known/oauth-protected-resource/mcp"'.encode())]})
                await send({"type":"http.response.body","body":body}); return
        await self.app(scope,receive,send)

def _desktop_session_type()->str:
    """Return the compositor session type without assuming XWayland is present."""
    configured=os.environ.get("XDG_SESSION_TYPE","").strip().lower()
    if configured in {"wayland","x11"}:
        return configured
    if os.environ.get("WAYLAND_DISPLAY"):
        return "wayland"
    if os.environ.get("DISPLAY"):
        return "x11"
    return "unknown"


def desktop_backend()->str:
    """Choose the native backend for the current logged-in desktop session."""
    session=_desktop_session_type()
    if session=="wayland":
        return "wayland"
    if session=="x11" and os.environ.get("DISPLAY"):
        return "x11"
    return "none"


def desktop_session_label()->str:
    desktop=(os.environ.get("XDG_CURRENT_DESKTOP") or os.environ.get("DESKTOP_SESSION") or "Desktop unknown")
    desktop=desktop.replace("ubuntu:GNOME","Ubuntu GNOME").replace(":", " / ")
    session=_desktop_session_type()
    if session=="wayland":
        return f"{desktop} · Wayland"
    if session=="x11":
        return f"{desktop} · X11"
    return f"{desktop} · no graphical session"


def _require_desktop_session()->str:
    backend=desktop_backend()
    if backend=="none":
        raise RuntimeError("No graphical desktop session is available. Launch Semanty from your logged-in Ubuntu desktop.")
    return backend


def _x11_controller():
    """Import the X11-only automation backend only when an X11 session needs it."""
    import pyautogui
    pyautogui.PAUSE=0.15
    pyautogui.FAILSAFE=True
    return pyautogui


def desktop_ready():
    cfg=load_config()
    if not cfg["remote_control_enabled"]:
        raise PermissionError("Remote desktop control is disabled in the local app.")
    backend=_require_desktop_session()
    if backend=="wayland":
        try:
            get_wayland_portal().ensure_session()
        except Exception as exc:
            logger.exception("Wayland portal desktop access is unavailable")
            raise RuntimeError(f"Wayland desktop access failed or was not approved: {exc}") from exc
    return backend

def home_path(value):
    root=Path.home().resolve(); p=Path(value)
    target=(root/p).resolve() if not p.is_absolute() else p.resolve()
    if target!=root and root not in target.parents: raise PermissionError("File access is limited to your home directory.")
    return target


def external_command_env(extra=None, frozen=None):
    """Restore the host library path for child programs launched by PyInstaller."""
    env=dict(os.environ)
    if frozen is None:
        frozen=bool(getattr(sys,"frozen",False))
    if frozen:
        original=env.get("LD_LIBRARY_PATH_ORIG")
        if original:
            env["LD_LIBRARY_PATH"]=original
        else:
            env.pop("LD_LIBRARY_PATH",None)
        env.pop("LD_LIBRARY_PATH_ORIG",None)
    if extra:
        env.update(extra)
    return env


@mcp.tool()
@logged_tool
def pc_status()->dict:
    """Show Ubuntu agent status, desktop session, MCP URL, and local permission switches."""
    c=load_config()
    return {"service":APP_NAME,"status":"running","hostname":os.uname().nodename,"platform":sys.platform,
      "session_type":_desktop_session_type(),"desktop":os.environ.get("XDG_CURRENT_DESKTOP",os.environ.get("DESKTOP_SESSION","unknown")),
      "desktop_backend":desktop_backend(),"wayland_display_available":bool(os.environ.get("WAYLAND_DISPLAY")),
      "display_available":bool(os.environ.get("DISPLAY")),"mcp_url":resource_url(),"remote_control_enabled":c["remote_control_enabled"],
      "terminal_enabled":c["terminal_enabled"],"admin_terminal_enabled":c["admin_terminal_enabled"],"pkexec_available":bool(shutil.which("pkexec")),"file_read_enabled":c["file_read_enabled"],"file_write_enabled":c["file_write_enabled"]}

@mcp.tool()
@logged_tool
def pc_screenshot()->Image:
    """Capture the Ubuntu desktop through the native Wayland portal or X11 backend."""
    backend=desktop_ready()
    path=CACHE_DIR/f"screen-{int(time.time()*1000)}.png"
    if backend=="wayland":
        get_wayland_portal().screenshot(str(path))
    else:
        import mss
        import mss.tools
        with mss.mss() as s:
            if len(s.monitors)<2:
                raise RuntimeError("No active monitor detected.")
            shot=s.grab(s.monitors[1])
            mss.tools.to_png(shot.rgb,shot.size,output=str(path))
    log_event("Desktop screenshot captured."); return Image(path=str(path))

@mcp.tool()
@logged_tool
def pc_click(x:int,y:int,button:str="left",clicks:int=1)->dict:
    """Click a visible desktop target using the active session's native input backend."""
    backend=desktop_ready()
    if button not in {"left","right","middle"} or not 1<=clicks<=2:
        raise ValueError("Use left/right/middle and one or two clicks.")
    if backend=="wayland":
        get_wayland_portal().click(int(x),int(y),button,int(clicks))
    else:
        _x11_controller().click(x=int(x),y=int(y),button=button,clicks=int(clicks))
    log_event(f"Mouse click at {x},{y} ({button}, {clicks})."); return {"ok":True,"x":x,"y":y,"button":button,"clicks":clicks}

@mcp.tool()
@logged_tool
def pc_type_text(text:str)->dict:
    """Paste text using the Wayland clipboard provider or the X11 clipboard backend."""
    backend=desktop_ready()
    if len(text)>20_000:
        raise ValueError("Limit is 20,000 characters per action.")
    if backend=="wayland":
        wl_copy=shutil.which("wl-copy")
        if not wl_copy:
            raise RuntimeError("Wayland clipboard support is missing. Install the wl-clipboard package.")
        copied=subprocess.run(
            [wl_copy,"--type","text/plain;charset=utf-8"],
            input=text,capture_output=True,text=True,timeout=15,
            env=external_command_env()
        )
        if copied.returncode!=0:
            detail=(copied.stderr or copied.stdout or "wl-copy failed").strip()[-500:]
            raise RuntimeError(f"Could not place text on the Wayland clipboard: {detail}")
        get_wayland_portal().hotkey(["ctrl","v"])
    else:
        import pyperclip
        pyperclip.copy(text)
        _x11_controller().hotkey("ctrl","v")
    log_event(f"Text pasted ({len(text)} characters)."); return {"ok":True,"characters":len(text)}

@mcp.tool()
@logged_tool
def pc_press_key(key:str)->dict:
    """Press one supported key, such as enter, tab, esc, ctrl, or f5."""
    backend=desktop_ready()
    allowed={"enter","tab","esc","escape","space","backspace","delete","up","down","left","right","home","end","pageup","pagedown","ctrl","alt","shift","super","win","f1","f2","f3","f4","f5","f6","f7","f8","f9","f10","f11","f12"}
    if key.lower() not in allowed:
        raise ValueError("Unsupported key name.")
    if backend=="wayland":
        get_wayland_portal().press_key(key.lower())
    else:
        _x11_controller().press(key.lower())
    log_event(f"Key pressed: {key.lower()}."); return {"ok":True,"key":key.lower()}


@mcp.tool()
@logged_tool
def pc_hotkey(keys:list[str])->dict:
    """Send a keyboard shortcut such as [ctrl, l] or [alt, tab]."""
    backend=desktop_ready()
    allowed={"ctrl","alt","shift","super","win","enter","tab","esc","space","backspace","delete","up","down","left","right","home","end","pageup","pagedown","a","c","v","x","z","y","s","l","t","w","f","r","d"}
    if not 2<=len(keys)<=4 or any(k.lower() not in allowed for k in keys):
        raise ValueError("Use two to four supported shortcut keys.")
    if backend=="wayland":
        get_wayland_portal().hotkey([k.lower() for k in keys])
    else:
        _x11_controller().hotkey(*[k.lower() for k in keys])
    log_event("Keyboard shortcut sent: "+ "+".join(keys)+".")
    return {"ok":True,"keys":keys}

@mcp.tool()
@logged_tool
def pc_scroll(amount:int,x:int|None=None,y:int|None=None)->dict:
    """Scroll at the pointer or at the supplied screen position."""
    backend=desktop_ready()
    if not -20<=amount<=20:
        raise ValueError("amount must be between -20 and 20.")
    if (x is None) != (y is None):
        raise ValueError("Provide both x and y, or neither.")
    if backend=="wayland":
        get_wayland_portal().scroll(int(amount),x,y)
    else:
        controller=_x11_controller()
        if x is not None and y is not None:
            controller.moveTo(x,y)
        controller.scroll(amount)
    log_event(f"Desktop scrolled by {amount}."); return {"ok":True,"amount":amount}

@mcp.tool()
@logged_tool
def pc_open_app(app:str)->dict:
    """Launch an installed Ubuntu application by executable name or desktop application ID."""
    if not load_config()["remote_control_enabled"]:
        raise PermissionError("Remote desktop and application control is disabled in the local app.")
    _require_desktop_session()
    if not app or len(app)>180 or any(c in app for c in "\n\r;|&$"): raise ValueError("Provide one app executable or desktop ID.")
    if app.endswith(".desktop"):
        cmd=shutil.which("gtk-launch")
        if not cmd: raise RuntimeError("gtk-launch is unavailable.")
        proc=subprocess.Popen([cmd,app.removesuffix(".desktop")],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,env=external_command_env())
    else:
        exe=shutil.which(app)
        if not exe: raise FileNotFoundError(f"Application not found: {app}")
        proc=subprocess.Popen([exe],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,start_new_session=True,env=external_command_env())
    log_event(f"Application launched: {app}."); return {"ok":True,"pid":proc.pid,"application":app}

def _admin_secret_tool():
    tool=shutil.which("secret-tool")
    if not tool:
        raise RuntimeError("secret-tool is unavailable. Install libsecret-tools and use a logged-in desktop session.")
    return tool


def store_admin_password(password:str):
    if not password:
        raise ValueError("Enter your Ubuntu account password.")
    tool=_admin_secret_tool()
    result=subprocess.run(
        [tool,"store","--label=Semanty PC Agent administrator credential",
         "application","semanty-pc-agent","purpose","admin-password"],
        input=password+"\n",capture_output=True,text=True,timeout=15,
        env=external_command_env()
    )
    if result.returncode!=0:
        raise RuntimeError("GNOME Keyring could not save the credential. Make sure your desktop keyring is unlocked.")


def load_admin_password()->str:
    tool=_admin_secret_tool()
    result=subprocess.run(
        [tool,"lookup","application","semanty-pc-agent","purpose","admin-password"],
        capture_output=True,text=True,timeout=10,env=external_command_env()
    )
    if result.returncode!=0 or not result.stdout:
        raise PermissionError("No admin password is saved in GNOME Keyring. Enter it in the app and save settings.")
    return result.stdout.rstrip("\r\n")


def clear_admin_password():
    tool=_admin_secret_tool()
    result=subprocess.run(
        [tool,"clear","application","semanty-pc-agent","purpose","admin-password"],
        capture_output=True,text=True,timeout=10,env=external_command_env()
    )
    if result.returncode!=0:
        raise RuntimeError("GNOME Keyring could not remove the saved credential.")


def admin_password_is_saved()->bool:
    try:
        secret=load_admin_password()
        return bool(secret)
    except Exception:
        return False


def _run_admin_command(command:str,timeout_seconds:int=60)->dict:
    cfg=load_config()
    if not cfg["admin_terminal_enabled"]:
        raise PermissionError("Remote admin commands are disabled in the local app.")
    if not command.strip() or len(command)>4000:
        raise ValueError("Admin command must contain 1–4,000 characters.")
    if not 1<=timeout_seconds<=300:
        raise ValueError("timeout_seconds must be between 1 and 300.")
    sudo=shutil.which("sudo")
    if not sudo:
        raise RuntimeError("sudo is not installed.")
    # The password is retrieved from GNOME Keyring and sent only over stdin.
    # It is never placed in argv, the config file, logs, or tool responses.
    password=load_admin_password()
    try:
        auth=subprocess.run(
            [sudo,"-S","-p","","-v"],
            input=password+"\n",capture_output=True,text=True,timeout=15,
            env=external_command_env({"HISTFILE":"/dev/null"})
        )
    except subprocess.TimeoutExpired as exc:
        raise TimeoutError("sudo credential validation timed out.") from exc
    finally:
        password=""
    if auth.returncode!=0:
        logger.warning("sudo credential validation failed; diagnostic output withheld")
        raise PermissionError("Ubuntu rejected the saved admin credential. Update it in the local app.")
    try:
        result=subprocess.run(
            [sudo,"-n","--","/bin/bash","-lc",command],
            cwd=str(Path.home()),capture_output=True,text=True,timeout=timeout_seconds,
            env=external_command_env({"HISTFILE":"/dev/null"})
        )
    except subprocess.TimeoutExpired as exc:
        raise TimeoutError(f"Admin command exceeded {timeout_seconds} seconds.") from exc
    log_event(f"Admin command finished with exit code {result.returncode}.")
    return {"returncode":result.returncode,"stdout":result.stdout[-12000:],"stderr":result.stderr[-12000:]}


def _admin_command_from_shell(command):
    """Recognize explicit sudo COMMAND and su -c COMMAND forms."""
    stripped=command.strip()
    match=re.match(r"^sudo\s+(?:--\s+)?(.+)$",stripped,re.S)
    if match:
        return match.group(1).strip()
    if re.match(r"^su(?:\s|$)",stripped):
        try:
            parts=shlex.split(stripped)
        except ValueError as exc:
            raise ValueError("Could not parse the su command. Use su -c 'command'.") from exc
        if len(parts)>=3 and parts[0]=="su" and parts[1] in {"-c","--command"}:
            return " ".join(parts[2:])
        raise ValueError("Interactive su shells are not supported. Use su -c 'command' or pc_run_admin_command.")
    return None


@mcp.tool()
@logged_tool
def pc_run_command(command:str,timeout_seconds:int=20)->dict:
    """Run a normal user command; explicit sudo/su -c requests use the separately gated admin flow."""
    if not command.strip() or len(command)>4000:
        raise ValueError("Command must contain 1–4,000 characters.")
    if not 1<=timeout_seconds<=300:
        raise ValueError("timeout_seconds must be between 1 and 300.")
    admin_command=_admin_command_from_shell(command)
    if admin_command is not None:
        return _run_admin_command(admin_command,timeout_seconds)
    if not load_config()["terminal_enabled"]:
        raise PermissionError("Remote Terminal is disabled in the local app.")
    blocked=re.compile(r"(^|[;&|]\s*)(sudo|su|pkexec|doas)\b|rm\s+-rf\s+(/|~)|\b(mkfs|shutdown|poweroff|reboot)\b|:\s*\(\s*\)\s*\{",re.I)
    if blocked.search(command):
        raise PermissionError("Command contains a blocked privilege or destructive pattern.")
    result=subprocess.run(
        ["/bin/bash","-lc",command],cwd=str(Path.home()),capture_output=True,text=True,
        timeout=timeout_seconds,env=external_command_env({"HISTFILE":"/dev/null"})
    )
    log_event(f"Terminal command finished with exit code {result.returncode}.")
    return {"returncode":result.returncode,"stdout":result.stdout[-12000:],"stderr":result.stderr[-12000:]}


@mcp.tool()
@logged_tool
def pc_run_admin_command(command:str,timeout_seconds:int=60)->dict:
    """Run an admin/root command after local command review and a system Polkit authentication prompt."""
    return _run_admin_command(command,timeout_seconds)

@mcp.tool()
@logged_tool
def pc_list_files(path:str=".")->list[dict]:
    """List files and folders inside the Ubuntu user's home directory."""
    if not load_config()["file_read_enabled"]: raise PermissionError("Remote Home-folder reads are disabled in the local app.")
    folder=home_path(path)
    if not folder.is_dir(): raise NotADirectoryError(str(folder))
    out=[]
    for p in sorted(folder.iterdir(),key=lambda x:(not x.is_dir(),x.name.lower()))[:300]:
        try: out.append({"name":p.name,"path":str(p),"type":"directory" if p.is_dir() else "file","size_bytes":p.stat().st_size if p.is_file() else None})
        except OSError: continue
    return out

@mcp.tool()
@logged_tool
def pc_read_text_file(path:str)->dict:
    """Read a UTF-8 text file inside Home, limited to 200 KB."""
    if not load_config()["file_read_enabled"]: raise PermissionError("Remote Home-folder reads are disabled in the local app.")
    p=home_path(path)
    if not p.is_file(): raise FileNotFoundError(str(p))
    data=p.read_bytes()
    if len(data)>MAX_TEXT_BYTES: raise ValueError("File exceeds the 200 KB limit.")
    return {"path":str(p),"text":data.decode("utf-8"),"size_bytes":len(data)}

@mcp.tool()
@logged_tool
def pc_write_text_file(path:str,content:str,overwrite:bool=False)->dict:
    """Write a UTF-8 text file inside Home only when File Writes is enabled locally."""
    if not load_config()["file_write_enabled"]: raise PermissionError("Remote File Writes are disabled in the local app.")
    p=home_path(path)
    if len(content.encode("utf-8"))>MAX_TEXT_BYTES: raise ValueError("Content is limited to 200 KB.")
    if p.exists() and not overwrite: raise FileExistsError("File exists; set overwrite=true to replace it.")
    p.parent.mkdir(parents=True,exist_ok=True); p.write_text(content,encoding="utf-8")
    log_event(f"Text file written: {p}."); return {"ok":True,"path":str(p),"size_bytes":p.stat().st_size}

def cloudflared_path():
    if getattr(sys,"frozen",False):
        p=Path(sys.executable).resolve().parent/"cloudflared"
        return str(p) if p.is_file() else None
    return shutil.which("cloudflared")

class DesktopApp:
    def __init__(self):
        import tkinter as tk
        from tkinter import messagebox
        self.tk=tk; self.messagebox=messagebox; self.root=tk.Tk()
        self.root.title("Semanty PC Agent")
        self.root.geometry("760x520")
        self.root.minsize(620,440)
        self.root.resizable(True,True)
        self.server_started=False; self.tunnel=None; self.vars={}
        self._tunnel_generation=0; self._tunnel_connections=0
        self.root.report_callback_exception = self._report_callback_exception
        c=load_config()

        # Compact two-column settings layout keeps the live log visible on
        # normal laptop displays without requiring a tall window.
        settings=tk.Frame(self.root)
        settings.pack(fill="x",padx=12,pady=(6,1))
        settings.grid_columnconfigure(0,weight=1)
        settings.grid_columnconfigure(1,weight=1)
        self._field("Cloudflare Tunnel token","cloudflare_token",c["cloudflare_token"],"•",settings,0,0)
        self._field("Public hostname","public_hostname",c["public_hostname"],None,settings,0,1)
        self._field("Owner PIN (6+ characters)","owner_pin","", "•",settings,1,0)

        admin_cell=tk.Frame(settings)
        admin_cell.grid(row=1,column=1,sticky="ew",padx=5,pady=2)
        admin_cell.grid_columnconfigure(0,weight=1)
        tk.Label(admin_cell,text="Admin password (GNOME Keyring)",anchor="w").grid(row=0,column=0,columnspan=2,sticky="w")
        self.admin_password_var=tk.StringVar(value="")
        tk.Entry(admin_cell,textvariable=self.admin_password_var,show="•").grid(row=1,column=0,sticky="ew")
        tk.Button(admin_cell,text="Forget",command=self.forget_admin_password).grid(row=1,column=1,padx=(5,0))
        
        self.admin_password_status=tk.StringVar(value="Checking desktop keyring…")
        tk.Label(settings,textvariable=self.admin_password_status,anchor="w",fg="#555").grid(row=2,column=1,sticky="w",padx=7,pady=(0,2))

        permissions=tk.Frame(self.root)
        permissions.pack(fill="x",padx=16,pady=(1,0))
        permission_items=[
            ("remote_control_enabled","Remote mouse, keyboard and screenshots"),
            ("terminal_enabled","Remote terminal (non-root)"),
            ("admin_terminal_enabled","Remote admin commands"),
            ("file_read_enabled","Read/list Home files"),
            ("file_write_enabled","Write text files in Home"),
        ]
        for index,(key,label) in enumerate(permission_items):
            self.vars[key]=tk.BooleanVar(value=c[key])
            tk.Checkbutton(
                permissions,text=label,variable=self.vars[key],anchor="w",
                padx=2,pady=0
            ).grid(row=index//2,column=index%2,sticky="w",padx=(0,12),pady=0)

        tk.Label(
            self.root,
            text="Admin access lets authorized MCP clients run root commands. The saved password stays in GNOME Keyring; turn this switch off to revoke access.",
            wraplength=710,justify="left",fg="#555",font=("TkDefaultFont",8)
        ).pack(anchor="w",padx=18,pady=(1,2))

        row=tk.Frame(self.root); row.pack(fill="x",padx=16,pady=(1,2))
        tk.Button(row,text="Save settings",command=self.save).pack(side="left")
        tk.Button(row,text="Start MCP + Tunnel",command=self.start).pack(side="left",padx=6)
        tk.Button(row,text="Stop Tunnel",command=self.stop_tunnel).pack(side="left")
        self.status=tk.StringVar(value="Stopped")
        tk.Label(self.root,textvariable=self.status,anchor="w",justify="left",wraplength=710,font=("TkDefaultFont",8)).pack(fill="x",padx=18,pady=(0,1))
        backend=desktop_backend()
        backend_name="GNOME/XDG Portal" if backend=="wayland" else ("X11 compatibility" if backend=="x11" else "not detected")
        self.desktop_info=tk.StringVar(value=f"Desktop: {desktop_session_label()}  •  Control backend: {backend_name}")
        tk.Label(self.root,textvariable=self.desktop_info,anchor="w",font=("TkDefaultFont",8),fg="#555").pack(fill="x",padx=18,pady=(0,1))
        self.tunnel_indicator=tk.Label(self.root,text="●  Cloudflare Tunnel: DOWN",anchor="w",justify="left",fg="#b42318",font=("TkDefaultFont",9,"bold"))
        self.tunnel_indicator.pack(fill="x",padx=18,pady=(0,1))

        log_frame=tk.LabelFrame(self.root,text="Live activity and error log")
        log_frame.pack(fill="both",expand=True,padx=12,pady=(2,3))
        log_toolbar=tk.Frame(log_frame); log_toolbar.pack(fill="x",padx=5,pady=2)
        tk.Button(log_toolbar,text="Copy all logs",command=self.copy_logs).pack(side="left")
        tk.Label(log_toolbar,text="Auto-follow enabled").pack(side="right")
        log_body=tk.Frame(log_frame); log_body.pack(fill="both",expand=True,padx=4,pady=(0,3))
        self.log_text=tk.Text(log_body,wrap="word",height=8,state="disabled",font=("TkFixedFont",8))
        log_scroll=tk.Scrollbar(log_body,orient="vertical",command=self.log_text.yview)
        self.log_text.configure(yscrollcommand=log_scroll.set)
        log_scroll.pack(side="right",fill="y")
        self.log_text.pack(side="left",fill="both",expand=True)

        tk.Label(
            self.root,
            text="Cloudflare hostname route: http://127.0.0.1:8766  •  GNOME Wayland native  •  Xorg fallback  •  XFCE optional",
            wraplength=710,justify="left",fg="#555",font=("TkDefaultFont",8)
        ).pack(fill="x",padx=16,pady=(0,2))
        self.root.protocol("WM_DELETE_WINDOW",self.close)
        log_event("Desktop control panel opened.")
        self.root.after(100,self._drain_logs)
        self.root.after(300,self._refresh_admin_password_status)
    def _report_callback_exception(self, exc, value, tb):
        logger.error("Tkinter callback exception", exc_info=(exc, value, tb))
        try:
            self.status.set("A GUI operation failed; see the live log for details.")
        except Exception:
            pass
    def _drain_logs(self):
        lines=[]
        while True:
            try:
                lines.append(LOG_QUEUE.get_nowait())
            except queue.Empty:
                break
        if lines:
            try:
                self.log_text.configure(state="normal")
                self.log_text.insert("end","\n".join(lines)+"\n")
                current=int(self.log_text.index("end-1c").split(".")[0])
                if current>5000:
                    self.log_text.delete("1.0",f"{current-5000}.0")
                self.log_text.see("end")
                self.log_text.configure(state="disabled")
            except Exception:
                logger.exception("Could not update the live log panel")
        try:
            self.root.after(120,self._drain_logs)
        except self.tk.TclError:
            pass
    def copy_logs(self):
        try:
            log_event("User requested a copy of the complete available log history.")
            files=[LOG_FILE.with_name(LOG_FILE.name+f".{i}") for i in range(4,0,-1)]+[LOG_FILE]
            chunks=[]
            for path in files:
                if path.is_file():
                    chunks.append(f"===== {path.name} =====\n"+path.read_text(encoding="utf-8",errors="replace"))
            content="\n".join(chunks)
            if not content:
                self.log_text.configure(state="normal")
                content=self.log_text.get("1.0","end-1c")
                self.log_text.configure(state="disabled")
            self.root.clipboard_clear()
            self.root.clipboard_append(content)
            self.root.update_idletasks()
            self.status.set(f"Copied {len(content):,} characters of logs to clipboard.")
            logger.info("Complete log history copied to clipboard (%s characters).",len(content))
        except Exception:
            logger.exception("Failed to copy logs to clipboard")
            self.status.set("Could not copy logs; see the error details in the log panel.")
    def _field(self,label,key,value,show=None,parent=None,row=0,column=0):
        tk=self.tk
        cell=tk.Frame(parent or self.root)
        cell.grid(row=row,column=column,sticky="ew",padx=5,pady=2)
        cell.grid_columnconfigure(0,weight=1)
        tk.Label(cell,text=label,anchor="w").grid(row=0,column=0,sticky="w")
        v=tk.StringVar(value=value)
        tk.Entry(cell,textvariable=v,show=show or "").grid(row=1,column=0,sticky="ew")
        self.vars[key]=v
    def _refresh_admin_password_status(self):
        if not shutil.which("secret-tool"):
            self.admin_password_status.set("System keyring tools are unavailable.")
            return
        saved=admin_password_is_saved()
        message="Admin credential saved in GNOME Keyring." if saved else "No admin credential saved."
        self.admin_password_status.set(message)
    def forget_admin_password(self):
        if not self.messagebox.askyesno("Forget admin credential","Remove the saved Semanty PC Agent admin password from GNOME Keyring?"):
            return
        try:
            clear_admin_password()
            self._refresh_admin_password_status()
            self.status.set("Saved admin credential removed from GNOME Keyring.")
            log_event("Saved admin credential removed from desktop keyring.")
        except Exception as exc:
            self.messagebox.showerror("Could not remove credential",str(exc))
    def save(self):
        new_admin_password=self.admin_password_var.get()
        if new_admin_password:
            try:
                store_admin_password(new_admin_password)
            except Exception as exc:
                self.messagebox.showerror("Could not save admin password",str(exc))
                return
            self.admin_password_var.set("")
        c=load_config(); c["cloudflare_token"]=self.vars["cloudflare_token"].get().strip()
        c["public_hostname"]=self.vars["public_hostname"].get().strip().lower()
        for k in ("remote_control_enabled","terminal_enabled","admin_terminal_enabled","file_read_enabled","file_write_enabled"): c[k]=bool(self.vars[k].get())
        pin=self.vars["owner_pin"].get()
        if pin:
            if len(pin)<6: self.messagebox.showerror("PIN too short","Use at least 6 characters."); return
            c["owner_pin_salt"],c["owner_pin_hash"]=hash_pin(pin); self.vars["owner_pin"].set("")
        save_config(c)
        self._refresh_admin_password_status()
        self.status.set("Settings saved. PIN hash and admin credential are stored securely.")
        log_event("Local settings saved.")
    def start(self):
        self.save(); c=load_config()
        if not c["owner_pin_hash"]: self.messagebox.showerror("Owner PIN required","Set an owner PIN before starting."); return
        if not c["cloudflare_token"]: self.messagebox.showerror("Tunnel token required","Paste your Cloudflare Tunnel token."); return
        if not re.fullmatch(r"[a-z0-9.-]+",c["public_hostname"]): self.messagebox.showerror("Invalid hostname","Enter a hostname such as pc-mcp.semanty.tech."); return
        if not self.server_started:
            logger.info("Starting MCP HTTP server on 127.0.0.1:%s",PORT)
            threading.Thread(
                target=lambda:uvicorn.run(create_app(),host="127.0.0.1",port=PORT,log_level="info",log_config=None,access_log=False),
                daemon=True,name="mcp-http-server"
            ).start()
            self.server_started=True; time.sleep(0.7)
        self.start_tunnel(c["cloudflare_token"])
        self.status.set(f"Starting MCP: {resource_url()}  |  Local health: http://127.0.0.1:{PORT}/health")
        log_event("MCP server start requested.")
    def _set_tunnel_indicator(self,state,connections=None):
        if state=="RUNNING":
            detail=f" ({connections} edge connections)" if connections is not None else ""
            label="●  Cloudflare Tunnel: RUNNING"+detail; color="#16803c"
        elif state=="CONNECTING":
            label="●  Cloudflare Tunnel: CONNECTING"; color="#b7791f"
        else:
            label="●  Cloudflare Tunnel: DOWN"; color="#b42318"
        try:
            self.root.after(0,lambda:self.tunnel_indicator.configure(text=label,fg=color))
        except self.tk.TclError:
            pass
    def start_tunnel(self,token):
        self.stop_tunnel(); binary=cloudflared_path()
        if not binary:
            self._set_tunnel_indicator("DOWN")
            self.messagebox.showerror("cloudflared missing","Cloudflare connector binary is missing.")
            return
        try:
            self.tunnel=subprocess.Popen([binary,"tunnel","--no-autoupdate","run"],env=external_command_env({"TUNNEL_TOKEN":token}),
              stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True,start_new_session=True)
        except Exception:
            self._set_tunnel_indicator("DOWN")
            logger.exception("Could not start Cloudflare tunnel process")
            raise
        self._tunnel_connections=0
        self._tunnel_generation+=1
        generation=self._tunnel_generation
        self._set_tunnel_indicator("CONNECTING")
        threading.Thread(target=self._read_tunnel_logs,args=(self.tunnel,generation),daemon=True).start()
        self.root.after(1000,lambda:self._monitor_tunnel(generation))
    def _monitor_tunnel(self,generation):
        if generation!=self._tunnel_generation:
            return
        proc=self.tunnel
        if proc is None:
            self._set_tunnel_indicator("DOWN")
            return
        code=proc.poll()
        if code is not None:
            self.tunnel=None
            self._tunnel_connections=0
            self._set_tunnel_indicator("DOWN")
            log_event(f"Cloudflare tunnel process exited with code {code}.")
            return
        self.root.after(1000,lambda:self._monitor_tunnel(generation))
    def _read_tunnel_logs(self,proc,generation):
        if not proc or not proc.stdout:
            return
        for line in proc.stdout:
            if generation!=self._tunnel_generation or proc is not self.tunnel:
                break
            token=load_config()["cloudflare_token"]
            safe=line.replace(token,"[token-redacted]") if token else line
            log_event("cloudflared: "+safe.strip())
            if "Registered tunnel connection" in line:
                self._tunnel_connections+=1
                self._set_tunnel_indicator("RUNNING",self._tunnel_connections)
            elif "Unregistered tunnel connection" in line:
                self._tunnel_connections=max(0,self._tunnel_connections-1)
                if self._tunnel_connections:
                    self._set_tunnel_indicator("RUNNING",self._tunnel_connections)
                else:
                    self._set_tunnel_indicator("CONNECTING")
            elif "Retrying connection" in line and self._tunnel_connections==0:
                self._set_tunnel_indicator("CONNECTING")
            try:
                self.root.after(0,lambda line_text=safe.strip()[-180:]:self.status.set("Tunnel: "+line_text))
            except self.tk.TclError:
                break
    def stop_tunnel(self):
        self._tunnel_generation+=1
        proc=self.tunnel
        self.tunnel=None
        if proc and proc.poll() is None:
            proc.terminate()
            try:proc.wait(timeout=5)
            except subprocess.TimeoutExpired:proc.kill()
        self._tunnel_connections=0
        self._set_tunnel_indicator("DOWN")
        log_event("Cloudflare tunnel stopped.")
    def close(self):
        self.stop_tunnel(); self.root.destroy()
    def run(self): self.root.mainloop()

def create_app():
    # FastMCP v1.30 receives transport security settings in its constructor.
    return RequestLogMiddleware(AuthGate(mcp.streamable_http_app()))
def main(): DesktopApp().run()
if __name__=="__main__": main()
