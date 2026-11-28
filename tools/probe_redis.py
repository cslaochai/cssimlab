# -*- coding: utf-8 -*-
"""只读：查看 Redis 中身份/权限/科室缓存键与 admin 身份内容。"""
import redis, json, collections

r = redis.Redis(host="192.168.88.132", port=6379, password="123456", db=0, decode_responses=True)
keys = r.keys("*")
print("总 key 数:", len(keys))
pref = collections.Counter(k.rsplit(":", 1)[0] if ":" in k else k for k in keys)
for p, c in pref.most_common(30):
    print(f"  {p}: {c}")

for k in keys:
    if "identity" in k or k.endswith(":admin"):
        v = r.get(k)
        print("\n== KEY", k, "TTL", r.ttl(k))
        print((v or "")[:600])

# 权限/角色缓存键样例
for k in keys:
    if "perm" in k or "role" in k:
        print("PERM KEY:", k, "->", (r.get(k) or "")[:120])
