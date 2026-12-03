#!/usr/bin/env python3
"""按科室排班员身份，把当天还没开的门诊班补齐（建班 → 提交 → 门诊办审核发布）。

和 ScheduleSeeder 走同一套接口、同一组参数，区别只是每个科室用自己的排班员账号：
HIS 的科室排班员是 data_scope=3，拿一个科的账号去开别的科会被拒，
所以这里逐科登录、切到本科室 10038 岗位再写。

用法：
    python tools/seed_today_opd_schedule.py            # 只补当天缺班的科室
    python tools/seed_today_opd_schedule.py --dry-run  # 只看哪些科室缺班，不写
"""
import argparse
import json
import os
import urllib.error
import urllib.request
from datetime import date

import pymysql
import yaml
from gmssl import sm2

HIS = "http://localhost:8080/api"
DB = dict(host="192.168.88.132", port=3306, user="xz_feng", password="Feng123456!",
          database="hn_biz_his", charset="utf8mb4", connect_timeout=5)
YML = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..",
                   "source", "back_end", "simlab-web", "src", "main", "resources", "application.yml")

OUTPATIENT = ("liudonglin", "123456")   # 门诊办管理员 10035，data_scope=1，负责审核发布
REGISTRAR = ("admin", "123456")       # 系统管理员 10012，data_scope=1，负责查当天的班
ROLE_SCHEDULER = "10038"
ROLE_OUTPATIENT = "10035"
ROLE_REGISTRAR = "10012"


def http(method, path, token=None, body=None, timeout=30):
    data = json.dumps(body, ensure_ascii=False).encode() if body is not None else None
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(HIS + path, data=data, headers=headers, method=method)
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


def login(username, password="123456"):
    pk = http("GET", "/auth/publicKey")["data"]["publicKey"]
    r = http("POST", "/auth/login", body={"username": username, "password": sm2_encrypt(pk, password)})
    if r.get("code") != 200:
        raise RuntimeError(f"{username} 登录失败：{r.get('message')}")
    return r["data"]["token"]


def switch(token, role_code, dept_id):
    r = http("POST", "/auth/switchPost", token, {"roleCode": role_code, "deptId": dept_id})
    if r.get("code") != 200:
        raise RuntimeError(f"切岗 {role_code}@{dept_id} 失败：{r.get('message')}")
    return r["data"]["token"]


def load_matrix():
    cfg = yaml.safe_load(open(YML, encoding="utf-8"))
    j = cfg["cs-sim"]["journey"]
    plans = []
    for d in j.get("depts") or []:
        clinics = d.get("clinics") or []
        if not clinics:
            continue
        c = clinics[0]
        plans.append(dict(
            dept_id=int(d["id"]), dept_name=d.get("name", ""),
            scheduler=d.get("scheduler-username") or d.get("triage-username"),
            doctor_id=int(c.get("doctor-id") or 0), doctor_name=c.get("doctor-name", ""),
            room_id=int(c.get("room-id") or 0), room_name=c.get("room-name", ""),
            total=int(c.get("total-source") or j.get("total-source") or 120),
        ))
    return j, plans


def existing_schedule(reader_token, dept_id, doctor_id, day):
    r = http("POST", "/schedule/list", reader_token, {
        "deptId": dept_id, "startDate": day, "endDate": day, "doctorId": doctor_id})
    if r.get("code") != 200:
        raise RuntimeError(f"查排班失败 dept={dept_id}：{r.get('message')}")
    best = 0
    for n in r.get("data") or []:
        if int(n.get("doctorId") or 0) == doctor_id:
            best = max(best, int(n.get("id") or 0))
    return best


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--date", default=date.today().isoformat(), help="排班日期，默认今天")
    args = ap.parse_args()

    journey, plans = load_matrix()
    day = args.date
    shift_id = journey.get("shift-id")
    regist_fee = journey.get("regist-fee", "5.00")
    diagnosis_fee = journey.get("diagnosis-fee", "10.00")

    out_token = login(*OUTPATIENT)
    out_token = switch(out_token, ROLE_OUTPATIENT, 1958001)
    # 前台导诊 10018 / 门诊办 10035 调 /schedule/list 都是 403「没有权限访问」，
    # 只有系统管理员 10012 能按科室查班，所以读取统一走 admin。
    reader_token = switch(login(*REGISTRAR), ROLE_REGISTRAR, 1958001)

    opened = skipped = failed = 0
    for p in plans:
        sid = existing_schedule(reader_token, p["dept_id"], p["doctor_id"], day)
        if sid > 0:
            skipped += 1
            continue
        if args.dry_run:
            print(f"[缺班] {p['dept_name']}({p['dept_id']}) / {p['doctor_name']}")
            continue
        try:
            tok = switch(login(p["scheduler"]), ROLE_SCHEDULER, p["dept_id"])
        except Exception as e:
            print(f"[登录失败] {p['dept_name']} {p['scheduler']}：{e}")
            failed += 1
            continue
        body = {
            "deptId": p["dept_id"], "deptName": p["dept_name"],
            "doctorId": p["doctor_id"], "doctorName": p["doctor_name"],
            "staffType": 1, "scheduleDate": day,
            "startTime": "08:00", "endTime": "17:00", "shiftId": shift_id,
            "totalSource": p["total"], "registFee": regist_fee, "diagnosisFee": diagnosis_fee,
            "diagnosisTier": 1, "isExpert": 0, "expertFee": "0.00",
            "isAppointment": 1, "appointmentSource": p["total"],
            "roomId": p["room_id"], "roomName": p["room_name"], "status": 1,
        }
        created = http("POST", "/schedule/scheduleUpsert", tok, body)
        if created.get("code") != 200:
            print(f"[建班失败] {p['dept_name']}：{created.get('message')}")
            failed += 1
            continue
        sid = existing_schedule(reader_token, p["dept_id"], p["doctor_id"], day)
        if sid <= 0:
            print(f"[建班后查不到] {p['dept_name']}")
            failed += 1
            continue
        sub = http("POST", f"/schedule/submit?scheduleId={sid}", tok, {})
        if sub.get("code") != 200:
            print(f"  提交返回 {sub.get('code')}：{sub.get('message')}")
        pub = http("POST", f"/schedule/auditPublish?scheduleIds={sid}", out_token, {})
        if pub.get("code") != 200:
            print(f"[发布失败] {p['dept_name']}：{pub.get('message')}")
            failed += 1
            continue
        opened += 1
        print(f"[已开诊] {p['dept_name']}({p['dept_id']}) {p['doctor_name']} {p['total']} 号 scheduleId={sid}")

    print(f"完成：新开 {opened}，已有 {skipped}，失败 {failed}")

    conn = pymysql.connect(**DB)
    cur = conn.cursor()
    cur.execute("select count(*), count(distinct dept_id), sum(available_source) from biz_clinic_source"
                " where schedule_date=%s and staff_type=1 and del_flag=0", (day,))
    print("库里当天排班：%s 条 / %s 个科室 / 余号 %s" % cur.fetchone())
    conn.close()


if __name__ == "__main__":
    main()
