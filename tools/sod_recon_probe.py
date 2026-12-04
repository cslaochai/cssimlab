"""扫描时点（STUDY_RECON.reconAt）契约验证。

场景：设备侧新增的 STUDY_RECON 带时刻只在重启后的设备实例上才会自动发。
本脚本用真实账号签到一张 DR 单，等旧实例扫完（上机/重建时点已落），
再补发一条 STUDY_RECON，验证检查仿真能把"扫描"时点补齐、链路页 5/8 → 6/8。

这不是"造整条链路"，只是在契约层验证新事件格式被正确消费。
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
else:
    cur.execute("select id from biz_inspection_record where record_no=%s", (REC,))
    rid = cur.fetchone()["id"]
print(f"选单 {REC}")


def login(user, role):
    pk = requests.get(HIS + "/auth/publicKey", timeout=10).json()["data"]["publicKey"]
    enc = sm2.CryptSM2(public_key=pk[2:], private_key=None, mode=1).encrypt(b"123456").hex()
    r = requests.post(HIS + "/auth/login",
                      json={"username": user, "password": enc, "roleCode": role}, timeout=15).json()
    assert r["code"] == 200, r
    return r["data"]["token"]


def sod_row():
    data = requests.get(f"{SIM}/api/sim/imaging/sod", params={"limit": 15}, timeout=60).json()["data"]
    for x in data.get("rows", []):
        if x["recordNo"] == REC:
            return {p["code"]: p["at"] for p in x["points"]} | {"_filled": x["filled"], "_device": x.get("deviceId")}
    return None


tok = login("wanghuijun", "10023")
r = requests.post(f"{HIS}/medicaltech/inspection/checkIn?recordId={rid}",
                  headers={"Authorization": f"Bearer {tok}"}, timeout=20).json()
print("签到：", r["code"], r.get("message"))
assert r["code"] == 200, r

# 等设备扫完：recon 时点出现即说明 STUDY_COMPLETE 已到
start_at = None
for _ in range(30):
    time.sleep(10)
    p = sod_row()
    if p and p.get("recon"):
        start_at = p.get("start")
        print("设备完成，当前：", p["_filled"], "/8", p)
        break
else:
    raise SystemExit("设备 5 分钟内没扫完，先查设备实例")

# 补发 STUDY_RECON：reconAt 取"上机 + 40 秒"，落在上机与重建之间
t = time.strptime(start_at, "%Y-%m-%d %H:%M:%S")
recon_at = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(time.mktime(t) + 40))
payload = ('{"ts":"%s","deviceId":"DR-01","deviceType":"dr","event":"STUDY_RECON","level":1,'
           '"detail":"%s 扫描完成，进入图像重建","data":{"accessionNumber":"%s","manual":false,'
           '"deviceId":"DR-01","modality":"DR","reconAt":"%s"}}'
           % (time.strftime("%Y-%m-%d %H:%M:%S"), REC, REC, recon_at))

client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=f"sod-probe-{os.getpid()}")
client.connect(BROKER, 1883, 15)
client.loop_start()
info = client.publish("his/iot/dr/DR-01/event", payload, qos=1)
info.wait_for_publish(timeout=10)
client.loop_stop()
client.disconnect()
print("已补发 STUDY_RECON，reconAt =", recon_at)

for _ in range(10):
    time.sleep(5)
    p = sod_row()
    if p and p.get("scan"):
        print("扫描时点已补齐：", p["_filled"], "/8", p)
        break
else:
    raise SystemExit("STUDY_RECON 没被消费，检查 18099 的 STUDY 订阅日志")

print("断言：", "PASS" if p.get("scan") and p.get("start") and p.get("recon") else "FAIL")
