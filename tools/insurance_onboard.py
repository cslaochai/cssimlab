#!/usr/bin/env python3
"""把 HIS 仿真患者接入医保局端（CSMIS）：参保登记开户 + 回写 HIS 费别/医保号。

背景：SimLab 造出来的患者默认是自费（费别空、无医保号），CSMIS 里自然也没有参保档案，
所以医保页面上看不到任何「这个人」的个账和统筹。这个脚本补的就是这一段：

    HIS 患者 ──参保登记──> CSMIS 参保人（含个账余额）
        └────回写费别/医保号────> 之后挂号、收费就会自动走 2301 医保结算

用法：
    python tools/insurance_onboard.py seed --count 20
    python tools/insurance_onboard.py verify --id-card 430102199001011234
    python tools/insurance_onboard.py settle --id-card 430102199001011234
    python tools/insurance_onboard.py settle --patient-id 10001
"""
import argparse
import json
import random
import sys
import urllib.error
import urllib.parse
import urllib.request
from datetime import date

from gmssl import sm2

try:
    import pymysql
except ImportError:  # 没有 pymysql 时只能处理 API 会返回明文的场景
    pymysql = None

HIS = "http://localhost:8080/api"
MSS = "http://localhost:8090/mss"

# HIS 患者接口对身份证做了脱敏（只回 idCardMasked），开户必须拿明文，
# 所以这里直连业务库补一下；只读，不改 HIS 任何数据。
HIS_DB = dict(host="192.168.88.132", port=3306, user="xz_feng", password="Feng123456!",
              database="hn_biz_his", charset="utf8mb4", connect_timeout=5, read_timeout=30)

HIS_ADMIN = ("admin", "123456")
HIS_CASHIER = ("fengxuejing", "123456")
HIS_REGISTRAR = ("xushuang", "123456")
MSS_ADMIN = ("admin", "admin123")

职工 = "城镇职工医保"
居民 = "城乡居民医保"
险种码 = {职工: "2", 居民: "3"}


def http(method, url, token=None, body=None, timeout=20):
    data = json.dumps(body, ensure_ascii=False).encode() if body is not None else None
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return json.loads(r.read().decode())
    except urllib.error.HTTPError as e:
        raw = e.read().decode(errors="ignore")
        try:
            return json.loads(raw)
        except ValueError:
            return {"code": e.code, "message": raw[:200]}


def sm2_encrypt(public_key_hex, plain):
    pub = public_key_hex[2:] if public_key_hex.startswith("04") else public_key_hex
    return sm2.CryptSM2(public_key=pub, private_key="", mode=1).encrypt(plain.encode()).hex()


def login(base, username, password):
    pk = http("GET", base + "/auth/publicKey")["data"]["publicKey"]
    r = http("POST", base + "/auth/login", body={"username": username, "password": sm2_encrypt(pk, password)})
    if r.get("code") != 200:
        raise RuntimeError(f"{base} 登录失败：{r.get('message')}")
    return r["data"]["token"]


def age_of(age):
    return age if isinstance(age, int) else 0


def pick_type(patient):
    """职工/居民按年龄和职业粗分：在职年龄段多数职工，老人按退休职工，学生/儿童居民。"""
    age = age_of(patient.get("age"))
    occ = (patient.get("occupation") or "").strip()
    if age and age < 18:
        return 居民
    if occ in ("学生", "儿童", "无业", "农民"):
        return 居民
    if age >= 60:
        return 职工
    return 职工 if random.random() < 0.65 else 居民


def mss_person(token, id_card):
    """按身份证查参保档案。

    参保查询接口（/insure/person/query）要求医保网关的国密报文，脚本这边不铺信封；
    管理端 listPage 是明文的，正好够用。
    """
    r = http("GET", MSS + "/insure/person/listPage?pageNum=1&pageSize=5&keyword=" + urllib.parse.quote(id_card), token)
    rows = (r.get("data") or {}).get("records") or []
    for row in rows:
        if row.get("idCard") == id_card:
            return row
    return None


def mss_save(token, body):
    r = http("POST", MSS + "/insure/person/save", token, body)
    if r.get("code") != 200:
        raise RuntimeError(f"参保登记失败：{r.get('message')}")
    return r.get("data")


def mss_account(token, id_card):
    r = http("GET", MSS + "/insure/account/info?idCard=" + urllib.parse.quote(id_card), token)
    return r.get("data") if r.get("code") == 200 else None


def plain_id_cards(patient_ids):
    """按患者主键补明文身份证（HIS 接口已脱敏，只回带星号的掩码）。"""
    if not pymysql or not patient_ids:
        return {}
    conn = pymysql.connect(**HIS_DB)
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as c:
            ids = ",".join(str(i) for i in patient_ids)
            c.execute(f"select id, id_card from biz_patient where id in ({ids})")
            return {str(r["id"]): r["id_card"] for r in c.fetchall()}
    finally:
        conn.close()


def his_patients(token, page_size, page_num=1):
    r = http("POST", HIS + "/patient/listPage", token,
             {"pageNum": page_num, "pageSize": page_size, "status": 1})
    if r.get("code") != 200:
        raise RuntimeError(f"患者列表查询失败：{r.get('message')}")
    data = r["data"]
    return data.get("records") or data.get("list") or []


def his_patient_by_id_card(token, id_card):
    r = http("POST", HIS + "/patient/listPage", token,
             {"pageNum": 1, "pageSize": 10, "idCard": id_card})
    rows = (r.get("data") or {}).get("records") or []
    return rows[0] if rows else None


def his_update_insurance(token, patient, ins_type, ins_no):
    body = {
        "id": patient["id"],
        "patientNo": patient.get("patientNo"),
        "patientName": patient["patientName"],
        "gender": patient.get("gender"),
        "birthDate": patient.get("birthDate"),
        "age": patient.get("age"),
        "idCard": patient.get("idCard"),
        "phone": patient.get("phone"),
        "address": patient.get("address"),
        "nation": patient.get("nation"),
        "occupation": patient.get("occupation"),
        "maritalStatus": patient.get("maritalStatus"),
        "bloodType": patient.get("bloodType"),
        "cardType": patient.get("cardType") or 1,
        "cardNo": patient.get("cardNo"),
        "medicalInsuranceType": ins_type,
        "medicalInsuranceNo": ins_no,
        "remark": patient.get("remark"),
    }
    r = http("POST", HIS + "/patient/patientUpsert", token, body)
    if r.get("code") != 200:
        raise RuntimeError(f"HIS 回写费别失败：{r.get('message')}")
    return r.get("data")


def cmd_seed(args):
    his = login(HIS, *HIS_CASHIER)
    mss = login(MSS, *MSS_ADMIN)
    rows = his_patients(his, max(args.count * 4, 40))
    ids = plain_id_cards([p["id"] for p in rows])
    for p in rows:
        p["idCard"] = ids.get(str(p["id"])) or p.get("idCard")
    todo = [p for p in rows if not (p.get("medicalInsuranceType") or "").strip()]
    if not todo:
        print("HIS 首页患者都已有费别，没有需要开户的；可调大 --count 或换页")
        return 0

    ok = skip = fail = 0
    print(f"{'患者':<10}{'身份证':<20}{'险种':<14}{'个账余额':>10}  结果")
    print("-" * 78)
    for p in todo[: args.count]:
        id_card = p.get("idCard") or ""
        if len(id_card) != 18:
            continue
        ins_type = pick_type(p)
        body = {
            "idCard": id_card,
            "insuranceNo": id_card,
            "name": p["patientName"],
            "gender": str(p.get("gender") or 1),
            "insuranceType": 险种码[ins_type],
            "personStatus": 1,
            "accountBalance": round(random.uniform(1500, 8000), 2) if ins_type == 职工 else 0,
            "region": "长沙市",
            "statusRemark": "HIS 仿真患者同步开户",
        }
        try:
            existed = mss_person(mss, id_card)
            if existed:
                skip += 1
                # 已开户就用医保侧口原来的险种和余额，避免重复登记把个账余额重置
                ins_type = {v: k for k, v in 险种码.items()}.get(str(existed.get("insuranceType")), ins_type)
                balance = existed.get("accountBalance")
                note = "医保已有档案，跳过登记"
            else:
                mss_save(mss, body)
                note = "已开户"
                balance = body["accountBalance"]
            his_update_insurance(his, p, ins_type, id_card)
            ok += 1
            print(f"{p['patientName']:<10}{id_card:<20}{ins_type:<14}{balance:>10}  {note}")
        except Exception as e:  # 单个人失败不拖垮整批
            fail += 1
            print(f"{p.get('patientName','?'):<10}{id_card:<20}{'-':<14}{'-':>10}  FAIL {e}")

    print("-" * 78)
    print(f"完成：开户并回写 {ok} 人（其中已存在 {skip}），失败 {fail} 人")
    return 0 if fail == 0 else 1


def cmd_verify(args):
    his = login(HIS, *HIS_CASHIER)
    mss = login(MSS, *MSS_ADMIN)
    p = his_patient_by_id_card(his, args.id_card)
    print("HIS 患者：", json.dumps(p, ensure_ascii=False)[:400] if p else "查无此人")
    person = mss_person(mss, args.id_card)
    print("医保参保：", json.dumps(person, ensure_ascii=False)[:400] if person else "未参保")
    acct = mss_account(mss, args.id_card)
    print("医保个账：", json.dumps(acct, ensure_ascii=False)[:600] if acct else "无个账")
    return 0


def first_slot(his_token):
    q = {"deptId": 19580005, "visitDate": date.today().isoformat()}
    r = http("POST", HIS + "/schedule/selectList", his_token, q)
    for s in (r.get("data") or []):
        if s.get("availableSource", 0) <= 0:
            continue
        slots = http("GET", HIS + f"/schedule/slotList?scheduleId={s['id']}", his_token).get("data") or []
        for sl in slots:
            if sl.get("availableSource", 0) > 0:
                return s, sl
        return s, None
    return None, None


def cmd_settle(args):
    """挂一个号，验证 HIS 是否自动走 2301 医保结算（统筹 + 个账 + 自付）。"""
    admin = login(HIS, *HIS_ADMIN)
    cashier = login(HIS, *HIS_CASHIER)
    registrar = login(HIS, *HIS_REGISTRAR)
    mss = login(MSS, *MSS_ADMIN)

    patient = None
    if args.patient_id:
        r = http("GET", HIS + f"/patient/getById?patientId={args.patient_id}", cashier)
        patient = r.get("data")
        if patient:
            patient["idCard"] = plain_id_cards([patient["id"]]).get(str(patient["id"])) or patient.get("idCard")
    elif args.id_card:
        patient = his_patient_by_id_card(cashier, args.id_card)
        if patient:
            patient["idCard"] = args.id_card
    if not patient:
        print("找不到患者")
        return 1
    if not (patient.get("medicalInsuranceType") or "").strip():
        print(f"患者 {patient['patientName']} 还是自费，先跑 seed")
        return 1

    before = (mss_account(mss, patient["idCard"]) or {}).get("balance")
    schedule, slot = first_slot(admin)
    if not schedule:
        print("今天没有可用号源，先让仿真补号或换一天再试")
        return 1

    body = {"patientId": patient["id"], "scheduleId": schedule["id"], "visitType": 1, "registSource": 1}
    if slot:
        body["slotId"] = slot["id"]
        body["slotTime"] = slot.get("startTime")
    r = http("POST", HIS + "/appoint/appointUpsert", registrar, body)
    if r.get("code") != 200:
        print("挂号失败：", r.get("message"))
        return 1
    regist_id = (r.get("data") or {}).get("id")
    bill_id = (r.get("data") or {}).get("billId") or (r.get("data") or {}).get("settlementBillId")
    print(f"挂号成功 registId={regist_id} billId={bill_id}（HIS 内部已尝试 2301 医保结算）")

    import time
    time.sleep(2)
    if not bill_id:
        rows = (http("POST", HIS + "/charge/settlementBill/listPage", cashier,
                     {"pageNum": 1, "pageSize": 5, "patientId": patient["id"]}).get("data") or {}).get("records") or []
        bill_id = rows[0]["id"] if rows else 0
    if bill_id:
        d = http("GET", HIS + f"/charge/settlementBill/getDetailById?id={bill_id}", cashier).get("data") or {}
        print("挂号账单："
              f"总额 {d.get('totalAmount')}  统筹 {d.get('poolAmount')}  "
              f"个账 {d.get('accountAmount')}  自付 {d.get('payableAmount')}  "
              f"结算方式 {d.get('settlementMode')}  状态 {d.get('payStatus')}")
    after = (mss_account(mss, patient["idCard"]) or {}).get("balance")
    print(f"医保个账余额：{before} → {after}（应减少个账支付部分）")
    return 0


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("seed", help="批量参保开户并回写 HIS")
    s.add_argument("--count", type=int, default=20)
    v = sub.add_parser("verify", help="查参保档案与个账")
    v.add_argument("--id-card", required=True)
    st = sub.add_parser("settle", help="挂号触发一次医保结算并核对个账")
    st.add_argument("--id-card")
    st.add_argument("--patient-id", type=int)
    args = ap.parse_args()
    return {"seed": cmd_seed, "verify": cmd_verify, "settle": cmd_settle}[args.cmd](args)


if __name__ == "__main__":
    sys.exit(main())
