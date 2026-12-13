import json, os, subprocess, urllib.request, urllib.error
BASE=os.environ.get("CS_SIM_HIS_BASE", "http://localhost:8080/api")
W=os.path.dirname(os.path.abspath(__file__))
BC=r"C:\Users\10431\.m2\repository\org\bouncycastle\bcprov-jdk18on\1.78.1\bcprov-jdk18on-1.78.1.jar"
_pk=None
_sessions={}

def _call(path, body=None, token=None, method=None):
    m = method or ("POST" if body is not None else "GET")
    data = json.dumps(body).encode() if body is not None else None
    r = urllib.request.Request(BASE+path, data=data, method=m)
    r.add_header("Content-Type","application/json")
    if token: r.add_header("Authorization","Bearer "+token)
    try:
        with urllib.request.urlopen(r, timeout=30) as resp:
            return json.loads(resp.read().decode())
    except urllib.error.HTTPError as e:
        try: return json.loads(e.read().decode())
        except Exception: return {"code": e.code, "message": str(e)}

def public_key():
    global _pk
    if _pk is None:
        r=_call("/auth/publicKey")
        _pk=r["data"]["publicKey"]
    return _pk

def encrypt(plain):
    return subprocess.check_output(["java","-cp",W+";"+BC,"Sm2Tool",plain,public_key()]).decode().strip()

def login(username, password="123456"):
    r=_call("/auth/login", {"username":username, "password":encrypt(password)})
    if r.get("code")!=200:
        # HIS 重启后公钥可能变化，清缓存重试一次
        global _pk
        _pk=None
        r=_call("/auth/login", {"username":username, "password":encrypt(password)})
    if r.get("code")!=200:
        raise RuntimeError(f"login {username} failed: {r}")
    return r["data"]["token"]

def session(username, role_code=None, dept_id=None):
    key=(username, role_code, dept_id)
    if key in _sessions: return _sessions[key]
    tok=login(username)
    if role_code:
        r=_call("/auth/switchPost", {"roleCode":str(role_code), "deptId":int(dept_id)}, token=tok)
        if r.get("code")!=200:
            raise RuntimeError(f"switch {username} {role_code}@{dept_id} failed: {r}")
        tok=r["data"]["token"]
    _sessions[key]=tok
    return tok

def call(path, body=None, token=None, method=None):
    return _call(path, body, token, method)