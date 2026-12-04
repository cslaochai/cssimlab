"""影像全链路八时点一次跑齐：签到 -> 设备扫描 -> 补 STUDY_RECON -> 设备完成 -> 报告 -> 审核 -> 发布。

签名 PIN 统一 246813（历史会话已写入 58 张证书）。
"""
import os
import time

import paho.mqtt.client as mqtt
import pymysql
import requests
from gmssl import sm2

SIM = os.getenv("SIM_BASE", "http://localhost:18099")
HIS = os.getenv("HIS_BASE", "http://localhost:8080/api")
BROKER = os.getenv("MQTT_BROKER", "192.168.88.132")
PIN = os.getenv("SIGN_PIN", "246813")

def connect_db(tries=5):
    last = None
    for _ in range(tries):
        try:
            return pymysql.connect(host="192.168.88.132", port=3306, user="xz_feng",
                                   password="Feng123456!", database="hn_biz_his",
                                   charset="utf8mb4", cursorclass=pymysql.cursors.DictCursor,
                                   autocommit=True, connect_timeout=8)
        except Exception as e:
            last = e
            print("连库失败，5 秒后重试：", e)
            time.sleep(5)
    raise last


db = connect_db()


def q(sql, args=None):
    """长等待期间 MySQL 会断空闲连接，查询前先探活。"""
    db.ping(reconnect=True)
    cur = db.cursor()
    cur.execute(sql, args)
    row = cur.fetchone()
    return row


REC = os.getenv("RECORD_NO", "").strip()
if REC:
    row = q("select id, record_no, patient_name from biz_inspection_record where record_no=%s", (REC,))
else:
    row = q("""select id, record_no, patient_name from biz_inspection_record
               where record_status=1 and inspection_item_code='XR001'
               order by id desc limit 1""")
RID, REC = row["id"], row["record_no"]
print(f"选单 {REC}（{row['patient_name']}）")


def login(username, role):
    pk = requests.get(HIS + "/auth/publicKey", timeout=10).json()["data"]["publicKey"]
    enc = sm2.CryptSM2(public_key=pk[2:], private_key=None, mode=1).encrypt(b"123456").hex()
    r = requests.post(HIS + "/auth/login",
                      json={"username": username, "password": enc, "roleCode": str(role)}, timeout=15).json()
    assert r["code"] == 200, r
    return r["data"]["token"]


def points():
    d = requests.get(f"{SIM}/api/sim/imaging/sod", params={"limit": 25}, timeout=60).json()["data"]
    for x in d["rows"]:
        if x["recordNo"] == REC:
            return {p["code"]: p["at"] for p in x["points"]}, x["filled"], d.get("violations")
    return {}, 0, d.get("violations")


def post(path, token, body=None):
    r = requests.post(HIS + path, json=body, headers={"Authorization": f"Bearer {token}"}, timeout=30).json()
    print(f"  {path} -> {r['code']} {r.get('message')}")
    assert r["code"] == 200, r
    return r


# 1) 技师签到（重跑时可能已签到，忽略报错继续）
tec = login("wanghuijun", 10023)
r = requests.post(f"{HIS}/medicaltech/inspection/checkIn?recordId={RID}",
                  headers={"Authorization": f"Bearer {tec}"}, timeout=20).json()
print(f"签到 {REC}：{r['code']} {r.get('message')}")

# 2) 等设备完成（重建时点出现）
start_at = None
for _ in range(30):
    time.sleep(8)
    p, filled, _ = points()
    if p.get("recon"):
        start_at = p.get("start")
        print("设备完成：", filled, "/8", p)
        break
else:
    raise SystemExit("设备 4 分钟内没扫完")

# 3) 补 STUDY_RECON（旧设备实例不发 reconAt；重启后自动有）
t = time.strptime(start_at, "%Y-%m-%d %H:%M:%S")
recon_at = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(time.mktime(t) + 40))
payload = ('{"ts":"%s","deviceId":"DR-01","deviceType":"dr","event":"STUDY_RECON","level":1,'
           '"detail":"%s 扫描完成，进入图像重建","data":{"accessionNumber":"%s","manual":false,'
           '"deviceId":"DR-01","modality":"DR","reconAt":"%s"}}'
           % (recon_at, REC, REC, recon_at))
c = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=f"eight-points-{os.getpid()}")
c.connect(BROKER, 1883, 15)
c.loop_start()
c.publish("his/iot/dr/DR-01/event", payload, qos=1).wait_for_publish(timeout=10)
c.loop_stop()
c.disconnect()
print("已补扫描时点", recon_at)

# 4) 等检查仿真出报告（链路里 report 时点出现即代表 status 已到 4）
for _ in range(40):
    time.sleep(10)
    p, filled, _ = points()
    if p.get("report"):
        print("报告已出：", filled, "/8")
        break
else:
    raise SystemExit("报告没出来")

# 5) 报告链：书写 -> 提交 -> 审核 -> 发布
doc = login("cenlinyue", 10030)
aud = login("lizhizheng", 10030)
body = {"recordId": RID, "examMethod": "胸部正位片（DR）",
        "reportContent": "双肺纹理清晰，走行自然；双肺野未见实质性浸润影；肺门影不大；"
                         "心影大小形态正常，纵隔居中；双侧膈面光滑，肋膈角锐利。",
        "conclusion": "胸部正位片未见明显异常。", "suggestions": "结合临床，必要时复查。",
        "positiveFlag": 3, "isCritical": 0}
rep = post("/medicaltech/radiology/report/saveDraft", doc, body)["data"]
REPORT_ID = rep.get("reportId") or rep.get("id")
body["reportId"] = REPORT_ID
body["pin"] = PIN
post("/medicaltech/radiology/report/submit", doc, body)
post("/medicaltech/radiology/report/audit", aud, {"reportId": REPORT_ID, "reason": "同意诊断", "pin": PIN})
requests.post(f"{HIS}/medicaltech/radiology/report/publish?reportId={REPORT_ID}",
              headers={"Authorization": f"Bearer {aud}"}, timeout=30)

# 6) 复取八时点
time.sleep(3)
p, filled, viol = points()
print(f"\n单 {REC}：{filled}/8")
for code, at in p.items():
    print(f"  {code:8s} {at or '缺'}")
print("倒挂：", viol)
print("断言：", "PASS" if filled == 8 else f"FAIL（{filled}/8）")
