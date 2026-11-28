# -*- coding: utf-8 -*-
"""只读探针：手工签 admin JWT，实测住院/床位/科室各接口返回是否为空。"""
import base64, hashlib, hmac, json, time, sys, urllib.request, urllib.error

import os
SECRET = "his-system-jwt-secret-key-2026-very-long-secret-key-for-security"
BASE = os.environ.get("BASE_URL", "http://localhost:8080/api")

def b64url(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode()

def sign_token():
    header = {"alg": "HS256", "typ": "JWT"}
    now = int(time.time())
    claims = {
        "userId": "1",
        "username": "admin",
        "currentRole": "10012",
        "deptId": "1958001",
        "deptName": "医院信息系统",
        "sub": "admin",
        "iat": now,
        "exp": now + 3600,
    }
    h = b64url(json.dumps(header, separators=(",", ":")).encode())
    p = b64url(json.dumps(claims, separators=(",", ":")).encode())
    signing_input = f"{h}.{p}".encode()
    sig = hmac.new(SECRET.encode(), signing_input, hashlib.sha256).digest()
    return f"{h}.{p}.{b64url(sig)}"

def call_body(method, path, token, body_obj):
    import urllib.parse
    url = BASE + path
    data = json.dumps(body_obj).encode()
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Authorization", "Bearer " + token)
    req.add_header("Content-Type", "application/json")
    req.add_header("Accept", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            return resp.status, resp.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")
    except Exception as e:
        return -1, f"EXC {e}"

def call(method, path, token):
    url = BASE + path
    req = urllib.request.Request(url, method=method)
    req.add_header("Authorization", "Bearer " + token)
    req.add_header("Accept", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            body = resp.read().decode("utf-8", "replace")
            return resp.status, body
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")
    except Exception as e:
        return -1, f"EXC {e}"

def summarize(body):
    try:
        j = json.loads(body)
        code = j.get("code")
        data = j.get("data")
        if isinstance(data, dict):
            keys = list(data.keys())
            info = {}
            for k in ("total", "deptId", "deptName"):
                if k in data:
                    info[k] = data[k]
            for k in ("beds", "deptOptions", "wardOptions", "rows", "records", "list", "recordsList"):
                if k in data and isinstance(data[k], list):
                    info[k] = f"len={len(data[k])}"
            return f"code={code} keys={keys} {info}"
        if isinstance(data, list):
            return f"code={code} list len={len(data)}"
        return f"code={code} data={str(data)[:120]}"
    except Exception:
        return f"RAW {body[:300]}"

def main():
    token = sign_token()
    endpoints = [
        ("GET", "/auth/info"),
        ("GET", "/patient/inpatient/bedMap"),
        ("GET", "/patient/inpatient/listPage?pageNum=1&pageSize=5"),
        ("GET", "/patient/inpatient/ward/list"),
        ("GET", "/system/department/tree"),
        ("GET", "/system/department/selectTree"),
        ("GET", "/system/department/selectTree?scope=ALL"),
        ("GET", "/system/department/selectTree?scope=CURRENT"),
        ("GET", "/system/department/selectTree?scope=ALL&nodeType=2,3,4,6,7"),
    ]
    for method, path in endpoints:
        status, body = call(method, path, token)
        print(f"\n### {method} {path} -> HTTP {status}")
        if "auth/info" in path:
            print("BODY:", body[:800])
        elif "selectTree" in path:
            print("FULL:", body[:1000])
        else:
            print(summarize(body))
        if status != 200 or "code=500" in summarize(body):
            print("BODY:", body[:500])

    st, body = call_body("POST", "/system/department/listPage", token, {"pageNum": 1, "pageSize": 5})
    print(f"\n### POST /system/department/listPage -> HTTP {st}")
    print(summarize(body)); print("BODY:", body[:300])

    st, body = call("GET", "/system/department/tree", token)
    try:
        j = json.loads(body)
        roots = j.get("data") or []
        def walk(nodes, depth, counter):
            for n in nodes or []:
                counter[0] += 1
                counter[1].setdefault(n.get("nodeType"), 0)
                counter[1][n.get("nodeType")] += 1
                walk(n.get("children"), depth + 1, counter)
        counter = [0, {}]
        walk(roots, 0, counter)
        print(f"[tree] 节点总数={counter[0]} nodeType分布={counter[1]}")
        for r in roots:
            ch = r.get("children") or []
            print(f"[tree] root={r.get('deptName')} children={len(ch)}")
            for c in ch[:20]:
                gc = c.get("children") or []
                print(f"    - {c.get('deptName')} nodeType={c.get('nodeType')} children={len(gc)}")
    except Exception as e:
        print("tree parse err", e, body[:300])

if __name__ == "__main__":
    main()
