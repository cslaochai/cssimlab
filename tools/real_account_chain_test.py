"""真实账号走一遍影像检查链路：技师签到 → simlab 派单/设备扫描 → 回填结果 → 放射医师审核。"""
import json, time, requests, pymysql
from gmssl import sm2

BASE = "http://localhost:8080/api"
SIM = "http://localhost:18082/api/sim/inspectionSim"

def login(username, role_code):
    pk = requests.get(BASE + "/auth/publicKey", timeout=10).json()["data"]["publicKey"]
    c = sm2.CryptSM2(public_key=pk[2:], private_key=None, mode=1)
    enc = c.encrypt(b"123456").hex()
    r = requests.post(BASE + "/auth/login",
                      json={"username": username, "password": enc, "roleCode": role_code},
                      timeout=15).json()
    assert r["code"] == 200, r
    d = r["data"]
    print(f"登录 OK：{d['realName']}（{d['username']}，角色 {d['currentRole']}）")
    return d["token"]

def db():
    return pymysql.connect(host="192.168.88.132", port=3306, user="xz_feng",
                           password="Feng123456!", database="hn_biz_his",
                           charset="utf8mb4", cursorclass=pymysql.cursors.DictCursor)

tech_token = login("wanghuijun", "10023")   # 放射科 检查技师
doc_token = login("lizhizheng", "10030")    # 放射科 放射诊断医师

# 挑一张待检查的放射科 DR 单（患者已缴费、未签到）
conn = db()
cur = conn.cursor()
cur.execute("""select id, record_no, patient_name, inspection_item_code, inspection_item_name,
                      inspection_dept_id, inspection_dept_name, body_part, record_status
               from biz_inspection_record
               where record_status = 1 and inspection_item_code = 'XR001'
                 and inspection_dept_name = '放射科'
               order by id desc limit 1""")
row = cur.fetchone()
print("选单：", row)
record_id = row["id"]
record_no = row["record_no"]
conn.close()

h = {"Authorization": "Bearer " + tech_token}
r = requests.post(f"{BASE}/medicaltech/inspection/checkIn",
                  params={"recordId": record_id}, headers=h, timeout=15).json()
print("签到响应：", json.dumps(r, ensure_ascii=False))

# 观察：设备有没有接单、扫描、回填
for i in range(40):
    time.sleep(6)
    try:
        mwl = requests.get(SIM + "/mwl", timeout=5).json()["data"]
        st = requests.get(SIM + "/status", timeout=5).json()["data"]
    except Exception as e:
        print(f"[{i}] simlab 查询失败：{e}")
        continue
    conn = db()
    cur = conn.cursor()
    cur.execute("""select record_status, check_in_time, execute_time, result_conclusion, result_image
                   from biz_inspection_record where id = %s""", (record_id,))
    rec = cur.fetchone()
    conn.close()
    dr = [d for d in mwl.get("onlineDevices", []) if d.startswith("dr/")]
    jobs = [j for j in st.get("jobs", []) if str(j.get("recordNo")) == record_no]
    print(f"[{i*6+6:>3}s] HIS 状态={rec['record_status']} 回填图像={rec['result_image']} | "
          f"派单总数={mwl.get('dispatchedTotal')} DR={dr} | job={jobs}")
    if rec["record_status"] and rec["record_status"] >= 4:
        print("★ 结果已回传 HIS")
        break
else:
    print("！等待超时，未看到结果回填")

print("\n技师 token 前缀：", tech_token[:20])
json.dump({"recordId": record_id, "recordNo": record_no,
           "techToken": tech_token, "docToken": doc_token},
          open("chain_state.json", "w"), ensure_ascii=False)
print("状态已存 chain_state.json")
