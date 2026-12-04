"""真实账号走一遍影像检查链路：技师签到 → 派单 → 设备扫描 → 检查完成回填 HIS。

前提：HIS 8080 在跑、simlab 业务侧实例在跑（SIM_BASE 指向它）、设备模拟实例在同名 broker 上。
用法：SIM_BASE=http://localhost:8082 python tools/real_dr_chain_test.py
"""
import os
import json, time, requests, pymysql
from gmssl import sm2

BASE = "http://localhost:8080/api"
SIM = os.environ.get("SIM_BASE", "http://localhost:18099") + "/api/sim/inspectionSim"

def login(username, role_code):
    pk = requests.get(BASE + "/auth/publicKey", timeout=10).json()["data"]["publicKey"]
    c = sm2.CryptSM2(public_key=pk[2:], private_key=None, mode=1)
    enc = c.encrypt(b"123456").hex()
    r = requests.post(BASE + "/auth/login",
                      json={"username": username, "password": enc, "roleCode": role_code},
                      timeout=15).json()
    assert r["code"] == 200, r
    print(f"登录：{r['data']['realName']} / {r['data']['currentRole']}")
    return r["data"]["token"]

token = login("wanghuijun", "10023")
h = {"Authorization": "Bearer " + token}

# autocommit=True 必须开：否则长连接停在 REPEATABLE READ 快照里，
# 后面 HIS 落库的新状态永远读不到，会误判成"没回填"。
conn = pymysql.connect(host="192.168.88.132", port=3306, user="xz_feng",
                       password="Feng123456!", database="hn_biz_his",
                       charset="utf8mb4", cursorclass=pymysql.cursors.DictCursor,
                       autocommit=True)
cur = conn.cursor()
cur.execute("""select id, record_no, patient_name, inspection_item_code, inspection_item_name,
                      body_part, record_status
               from biz_inspection_record
               where record_status=1 and inspection_item_code='XR001' and inspection_dept_name='放射科'
               order by id desc limit 1""")
row = cur.fetchone()
print("选单：", row)

r = requests.post(f"{BASE}/medicaltech/inspection/checkIn", params={"recordId": row["id"]},
                  headers=h, timeout=15).json()
print("签到：", r["message"])

for i in range(70):
    time.sleep(8)
    mwl = requests.get(SIM + "/mwl", timeout=5).json()["data"]
    st = requests.get(SIM + "/status", timeout=5).json()["data"]
    cur.execute("select record_status, result_image, execute_by, execute_time "
                "from biz_inspection_record where id=%s", (row["id"],))
    rec = cur.fetchone()
    dr = [d for d in mwl["onlineDevices"] if d.startswith("dr/")]
    jobs = [j for j in st["jobs"] if j.get("recordNo") == row["record_no"]]
    print(f"[{i*8+8:>3}s] HIS={rec['record_status']} 图像={rec['result_image']} | "
          f"派单={mwl['dispatchedTotal']} {dr} | 最近单={jobs} | {st['metrics']}")
    if rec["record_status"] >= 4:
        print("★ 回填完成：", json.dumps(rec, ensure_ascii=False, default=str))
        break
else:
    print("！超时，没看到回填")
conn.close()
