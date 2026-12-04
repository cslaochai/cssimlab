"""影像链路八时点冒烟：真实技师签到一张 DR 单，轮询 /api/sim/imaging/sod 看时点补齐情况。

判定口径（设备侧还是旧 jar 时）：
  申请/到检 必须填上（HIS 侧）
  上机/重建 应有值（STUDY_START / STUDY_COMPLETE 带时刻）
  扫描 需要设备发 STUDY_RECON 且带 reconAt —— 旧 jar 不带，允许缺
  写报告 应在 10 分钟内补上
"""
import os
import sys
import time

import pymysql
import requests
from gmssl import sm2

SIM = os.getenv("SIM_BASE", "http://localhost:18099")
HIS = os.getenv("HIS_BASE", "http://localhost:8080/api")
REC = os.getenv("RECORD_NO", "").strip()

db = pymysql.connect(host="192.168.88.132", port=3306, user="xz_feng",
                     password="Feng123456!", database="hn_biz_his",
                     charset="utf8mb4", cursorclass=pymysql.cursors.DictCursor,
                     autocommit=True)
cur = db.cursor()

if not REC:
    cur.execute("""select record_no,id,patient_name from biz_inspection_record
                   where record_status=1 and inspection_item_code='XR001'
                   order by id desc limit 1""")
    row = cur.fetchone()
    REC, rid = row["record_no"], row["id"]
    print(f"选单 {REC}（{row['patient_name']}）")
else:
    cur.execute("select id,patient_name from biz_inspection_record where record_no=%s", (REC,))
    row = cur.fetchone()
    rid = row["id"]


def login(user, role):
    pk = requests.get(HIS + "/auth/publicKey", timeout=10).json()["data"]["publicKey"]
    enc = sm2.CryptSM2(public_key=pk[2:], private_key=None, mode=1).encrypt(b"123456").hex()
    r = requests.post(HIS + "/auth/login",
                      json={"username": user, "password": enc, "roleCode": role}, timeout=15).json()
    assert r["code"] == 200, r
    return r["data"]["token"]


tok = login("wanghuijun", "10023")
r = requests.post(f"{HIS}/medicaltech/inspection/checkIn?recordId={rid}",
                  headers={"Authorization": f"Bearer {tok}"}, timeout=20).json()
print("签到：", r["code"], r.get("message"))
assert r["code"] == 200, r

first = None
for i in range(34):
    time.sleep(20)
    data = requests.get(f"{SIM}/api/sim/imaging/sod", params={"limit": 15}, timeout=60).json()["data"]
    row = next((x for x in data.get("rows", []) if x["recordNo"] == REC), None)
    if not row:
        print(f"[{i}] 该单还没进链路表")
        continue
    if first is None:
        first = {p["code"]: p["at"] for p in row["points"]}
        print("首次快照：", row["filled"], "/8", {p["code"]: p["at"] for p in row["points"]})
    if row["filled"] >= 6 or row["status"] >= 4:
        print("补齐结果：", row["filled"], "/8", "HIS状态", row["status"])
        print({p["code"]: p["at"] for p in row["points"]})
        print("设备", row.get("deviceId"), "耗时", row.get("minutes"), "分钟")
        break
else:
    print("超时未补齐，最后快照：", row)

points = {p["code"]: p["at"] for p in row["points"]}
want = ["apply", "arrive", "start", "report"]
miss = [k for k in want if not points.get(k)]
print("断言：", "PASS" if (not miss and points.get("recon")) else f"FAIL 缺 {miss}")
