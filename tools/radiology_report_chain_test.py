"""放射报告链真实账号测试：书写(PIN) -> 提交(PIN) -> 审核(PIN) -> 发布。

统一签名 PIN 246813（历史会话已把 58 张证书改成这个值）。
目标：把 IR2026120300228 的八时点从 6/8 补到 8/8。
"""
import json
import os

import pymysql
import requests
from gmssl import sm2

HIS = os.getenv("HIS_BASE", "http://localhost:8080/api")
SIM = os.getenv("SIM_BASE", "http://localhost:18099")
REC = os.getenv("RECORD_NO", "IR2026120300228").strip()
PIN = os.getenv("SIGN_PIN", "246813")

db = pymysql.connect(host="192.168.88.132", port=3306, user="xz_feng",
                     password="Feng123456!", database="hn_biz_his",
                     charset="utf8mb4", cursorclass=pymysql.cursors.DictCursor,
                     autocommit=True)
cur = db.cursor()
cur.execute("select id, record_status from biz_inspection_record where record_no=%s", (REC,))
rec = cur.fetchone()
RID = rec["id"]
print(f"单 {REC} recordId={RID} status={rec['record_status']}")


def user_of(name):
    cur.execute("select user_name from sys_user where real_name=%s and del_flag=0", (name,))
    return cur.fetchone()


def login(username, role):
    pk = requests.get(HIS + "/auth/publicKey", timeout=10).json()["data"]["publicKey"]
    enc = sm2.CryptSM2(public_key=pk[2:], private_key=None, mode=1).encrypt(b"123456").hex()
    r = requests.post(HIS + "/auth/login",
                      json={"username": username, "password": enc, "roleCode": str(role)}, timeout=15).json()
    assert r["code"] == 200, f"登录失败 {username}: {r}"
    return r["data"]["token"]


def post(path, token, body):
    r = requests.post(HIS + path, json=body, headers={"Authorization": f"Bearer {token}"}, timeout=30).json()
    print(f"  {path} -> {r['code']} {r.get('message')}")
    return r


doc = user_of("岑林越")
aud = user_of("李志政")
print("书写医师：", doc, " 审核医师：", aud)

doc_tok = login(doc["user_name"], 10030)
aud_tok = login(aud["user_name"], 10030)

body = {"recordId": RID,
        "examMethod": "胸部正位片（DR）",
        "reportContent": "双肺纹理清晰，走行自然；双肺野未见实质性浸润影；肺门影不大，结构清晰；"
                         "心影大小形态在正常范围，纵隔居中；双侧膈面光滑，肋膈角锐利；骨性胸廓未见异常。",
        "conclusion": "胸部正位片未见明显异常。",
        "suggestions": "结合临床，必要时复查。",
        "positiveFlag": 3, "isCritical": 0}

r = post("/medicaltech/radiology/report/saveDraft", doc_tok, body)
assert r["code"] == 200, r
report = r["data"]
REPORT_ID = report.get("reportId") or report.get("id")
print("报告ID =", REPORT_ID)

body["reportId"] = REPORT_ID
body["pin"] = PIN
r = post("/medicaltech/radiology/report/submit", doc_tok, body)
assert r["code"] == 200, r
print("签名信息：", json.dumps(r["data"].get("signature") or {}, ensure_ascii=False)[:200])

r = post("/medicaltech/radiology/report/audit", aud_tok, {"reportId": REPORT_ID, "reason": "同意诊断", "pin": PIN})
assert r["code"] == 200, r

r = requests.post(f"{HIS}/medicaltech/radiology/report/publish?reportId={REPORT_ID}",
                  headers={"Authorization": f"Bearer {aud_tok}"}, timeout=30).json()
print(f"  /publish -> {r['code']} {r.get('message')}")
assert r["code"] == 200, r

cur.execute("""select record_status, report_time, audit_time, audit2_time, execute_time
               from biz_inspection_record where id=%s""", (RID,))
print("记录：", cur.fetchone())

if SIM:
    d = requests.get(f"{SIM}/api/sim/imaging/sod", params={"limit": 20}, timeout=60).json()["data"]
    row = next((x for x in d["rows"] if x["recordNo"] == REC), None)
    if row:
        print("八时点：", row["filled"], "/8", {p["code"]: p["at"] for p in row["points"]})
        print("倒挂：", d.get("violations"))
print("完成")
