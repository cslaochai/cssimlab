# -*- coding: utf-8 -*-
"""
存量在院仿真患者「错峰入院 + 按临床路径/科室标准日随机住院日」修复脚本。

背景：住院状态机原先每轮新收都把入院时间写成 now()，进程重启还把在院实例一律打成 INTERRUPTED，
HIS 在院的仿真患者清一色「今天/昨天入院」、且没有谁再推进出院。
本脚本对这批量在院患者做一次性纠偏：

  1. 按收治科室标准住院日 + 混合分布抽「计划住院日 L」(3~45 天，覆盖一周到一个月)；
  2. 已住院时长 U 在 [0, L) 均匀抽样 → 入院时间回填到过去（错峰：有的刚入院、有的住了一周、有的快一个月）；
  3. 入院相关单据时间（病历文书/医嘱/护理记录/费用/入径记录）整体平移同样的 delta，保持时序一致；
  4. 在 hn_simlab 的 sim_run_instance 里为每位在院患者落一条 RUNNING 的 INPATIENT 实例
     （stage=BILLED，detail_json 带 plannedLosDays / plannedDischargeAt），住院状态机重启后直接纳管，
     按计划出院时刻走 出院预审 → 出院评估签名 → 出院记录 → 结算出院。

已经处于 RUNNING 的实例（刚入院的在途患者）不动入院时间，只补 ctx 里的 plannedLosDays / plannedDischargeAt。

用法：python ward_rebalance.py [--dry-run]
"""
import sys
import json
import random
import time
from datetime import datetime, timedelta

import pymysql

import ward_sweep as sw
from his_env import DB

DRY = "--dry-run" in sys.argv

# 与 Java 侧 WardStayPlan.DEPT_STD_DAYS 保持同一口径
DEPT_STD_DAYS = [
    ("心血管内科", 9), ("心内科", 9), ("呼吸内科", 10), ("消化内科", 9), ("神经内科", 12),
    ("内分泌科", 9), ("肾内科", 11), ("血液内科", 12), ("肿瘤科", 14), ("普外科", 8),
    ("肝胆外科", 9), ("胃肠外科", 8), ("骨科", 12), ("神经外科", 14), ("心胸外科", 12),
    ("泌尿外科", 8), ("妇产科", 6), ("妇科", 6), ("产科", 5), ("儿科", 6), ("新生儿科", 8),
    ("康复医学科", 21), ("老年病科", 14), ("感染科", 11), ("感染性疾病科", 11), ("重症医学科", 10),
    ("眼科", 5), ("耳鼻喉科", 6), ("口腔科", 5), ("皮肤科", 8), ("中医科", 10),
    ("烧伤科", 14), ("精神科", 21),
]
DEFAULT_STD_DAYS = 9
MIN_LOS, MAX_LOS = 2, 45


def std_days(dept_name):
    dept_name = dept_name or ""
    for k, v in DEPT_STD_DAYS:
        if k in dept_name:
            return v
    return DEFAULT_STD_DAYS


def planned_los_days(dept_name, rnd):
    base = std_days(dept_name)
    p = rnd.random()
    if p < 0.15:
        los = rnd.randint(3, 5)
    elif p < 0.70:
        los = round(base * (0.8 + rnd.random() * 0.4))
    elif p < 0.92:
        los = round(base * (1.4 + rnd.random() * 0.6))
    else:
        los = round(base * (2.2 + rnd.random() * 1.0))
    return max(MIN_LOS, min(MAX_LOS, int(los)))


def backdated_admit_at(now, los, rnd):
    elapsed_days = rnd.random() * max(1, los)
    at = now - timedelta(days=elapsed_days)
    if at.hour < 7 or (at.hour == 7 and at.minute < 30):
        morning = at.replace(hour=7, minute=30, second=0, microsecond=0) + timedelta(minutes=rnd.randint(0, 150))
        at = morning if morning <= now else now - timedelta(minutes=30)
    elif at.hour >= 22:
        at = at.replace(hour=21, minute=30, second=0, microsecond=0)
    if at > now:
        at = now - timedelta(minutes=30)
    return at.replace(second=0, microsecond=0)


def planned_discharge_at(now, admit_at, los, rnd):
    day = admit_at.date() + timedelta(days=los)
    if rnd.random() < 0.70:
        minute_of_day = 8 * 60 + rnd.randint(0, 210)
    else:
        minute_of_day = 14 * 60 + rnd.randint(0, 150)
    plan = datetime.combine(day, datetime.min.time()) + timedelta(minutes=minute_of_day)
    if plan <= now:
        # 已过计划出院时刻的（少部分），顺延到今/明出院窗口，避免重启后一次性扎堆出院
        if plan.date() == now.date() and now.hour < 17:
            plan = now + timedelta(minutes=rnd.randint(30, 90))
            if plan.hour >= 17:
                plan = now.replace(hour=17, minute=20, second=0, microsecond=0)
        else:
            tomorrow = now.date() + timedelta(days=1)
            minute_of_day = (8 * 60 + rnd.randint(0, 210)) if rnd.random() < 0.7 else (14 * 60 + rnd.randint(0, 150))
            plan = datetime.combine(tomorrow, datetime.min.time()) + timedelta(minutes=minute_of_day)
    return plan


# 需要随入院时间一起平移的 (表, 时间列) —— 列不存在时跳过
SHIFT_COLS = [
    ("biz_admission", ["admit_time"]),
    ("biz_inpatient_record", ["record_time", "submit_time", "signed_time", "archive_time"]),
    ("biz_inpatient_order", ["start_time", "plan_end_time", "order_time", "doctor_signed_time",
                             "verify_time", "nurse_signed_time", "stop_time"]),
    ("biz_nursing_record", ["measure_time"]),
    ("biz_fee_record", ["book_time"]),
    ("biz_pathway_enroll", ["admit_time", "enroll_time"]),
]


def main():
    now = datetime.now().replace(microsecond=0)
    q = sw.q
    conn_kw = {k: v for k, v in DB.items() if k != "cursorclass"}
    his = pymysql.connect(cursorclass=pymysql.cursors.DictCursor, autocommit=False, **conn_kw)
    his_cur = his.cursor()
    sim = pymysql.connect(host=conn_kw["host"], port=conn_kw["port"], user=conn_kw["user"],
                          password=conn_kw["password"], database="hn_simlab", charset="utf8mb4",
                          cursorclass=pymysql.cursors.DictCursor, autocommit=False)
    sim_cur = sim.cursor()

    cols = {}
    for t in {t for t, _ in SHIFT_COLS}:
        cols[t] = {r["Field"] for r in q("show columns from %s" % t)}
    key_col = {"biz_admission": "admission_id"}
    for t in cols:
        for cand in ("admission_id",):
            if cand in cols[t]:
                key_col.setdefault(t, cand)

    rows = q("""
        select a.admission_id, a.patient_id, a.dept_id, d.dept_name, a.ward_id, w.ward_name,
               a.bed_id, b.bed_no, a.admit_doctor_id, a.admit_time, a.admit_diagnosis_code,
               a.admit_diagnosis_name, a.diagnosis,
               p.patient_no, p.patient_name, p.gender, p.birth_date, p.medical_insurance_type
        from biz_admission a join biz_patient p on p.id = a.patient_id
        left join sys_department d on d.id = a.dept_id
        left join sys_ward w on w.ward_id = a.ward_id
        left join sys_bed b on b.bed_id = a.bed_id
        where a.del_flag = 0 and a.admit_status = 1
        order by a.admission_id
    """)
    print("在院患者：%d 人" % len(rows))

    # 该住院已有的 INPATIENT 实例（优先取最新的 ctx 作为底稿，补纳的实例只改 ctx/状态）
    def latest_ctx(admission_id):
        sim_cur.execute("""select id, status, detail_json from sim_run_instance
                           where biz_type='INPATIENT' and ref_no=%s order by id desc limit 1""",
                        (str(admission_id),))
        return sim_cur.fetchone()

    def running_instance(admission_id):
        sim_cur.execute("""select id, status, stage, detail_json from sim_run_instance
                           where biz_type='INPATIENT' and status='RUNNING' and ref_no=%s
                           order by id desc limit 1""", (str(admission_id),))
        return sim_cur.fetchone()

    seq = 0
    stat = {"backdated": 0, "kept_running": 0, "inserted": 0, "refreshed": 0}

    for r in rows:
        aid = r["admission_id"]
        rnd = random.Random(int(aid))
        los = planned_los_days(r["dept_name"], rnd)
        old_admit = r["admit_time"]
        run = running_instance(aid)

        base_ctx = None
        prev = latest_ctx(aid)
        if prev and prev["detail_json"]:
            try:
                base_ctx = json.loads(prev["detail_json"])
            except Exception:
                base_ctx = None
        ctx = dict(base_ctx or {})
        age_days = None
        if r.get("birth_date"):
            age_days = (now.date() - r["birth_date"]).days
        ins = r.get("medical_insurance_type") or ""
        ctx.update({
            "patientId": r["patient_id"],
            "patientNo": r.get("patient_no") or ctx.get("patientNo", ""),
            "patientName": r["patient_name"],
            "admissionId": aid,
            "wardId": r["ward_id"] or ctx.get("wardId", 0),
            "wardName": r.get("ward_name") or ctx.get("wardName", ""),
            "bedId": r["bed_id"] or ctx.get("bedId", 0),
            "bedNo": r.get("bed_no") or ctx.get("bedNo", ""),
            "deptId": r["dept_id"],
            "deptName": r.get("dept_name") or "",
            "gender": r.get("gender") or ctx.get("gender", 0),
            "diagnosisName": r.get("diagnosis") or r.get("admit_diagnosis_name") or ctx.get("diagnosisName", ""),
            "diagnosisCode": r.get("admit_diagnosis_code") or ctx.get("diagnosisCode", ""),
            "doctorId": r.get("admit_doctor_id") or ctx.get("doctorId", 0),
            "insured": bool(ins) and ins not in ("自费", "0", "1"),
            "insuranceType": ins,
            "plannedLosDays": los,
            "certReady": ctx.get("certReady", True),
            "failStreak": 0,
            "lastAttemptAt": "",
            "note": "存量在院患者错峰入院修复（ward_rebalance.py）",
        })
        if age_days is not None:
            ctx["ageDays"] = age_days

        if run is not None:
            # 在途实例（刚入院不久）：保留真实入院时间，只补计划住院日/计划出院时刻
            ctx["admitTime"] = old_admit.strftime("%Y-%m-%d %H:%M:%S")
            plan = planned_discharge_at(now, old_admit, los, random.Random(int(aid) ^ 0x5A5A))
            ctx["plannedDischargeAt"] = plan.strftime("%Y-%m-%d %H:%M:%S")
            if "stage" in run and run["stage"] not in ("ADMITTED", "ORDER_WRITTEN", "ORDER_VERIFIED",
                                                        "ASSESSED", "NURSING_RECORDED", "ORDERS_EXECUTED",
                                                        "BILLED", "DISCHARGE_READY"):
                ctx["stage"] = "BILLED"
            stat["kept_running"] += 1
            if not DRY:
                sim_cur.execute("update sim_run_instance set detail_json=%s, update_time=%s where id=%s",
                                (json.dumps(ctx, ensure_ascii=False), now, run["id"]))
            continue

        # 历史遗留（实例已中断/未纳管）：错峰回填入院的过去时刻
        new_admit = backdated_admit_at(now, los, rnd)
        plan = planned_discharge_at(now, new_admit, los, rnd)
        delta = int((new_admit - old_admit).total_seconds())
        ctx["admitTime"] = new_admit.strftime("%Y-%m-%d %H:%M:%S")
        ctx["plannedDischargeAt"] = plan.strftime("%Y-%m-%d %H:%M:%S")
        ctx["lastStageAt"] = ctx["admitTime"]
        ctx["roundIndex"] = 0
        stat["backdated"] += 1

        if not DRY:
            # 1) 入院时间 + 相关单据时间整体平移 delta 秒
            for table, c_list in SHIFT_COLS:
                exists = [c for c in c_list if c in cols[table]]
                if not exists:
                    continue
                sets = ", ".join("%s = DATE_ADD(%s, INTERVAL %%s SECOND)" % (c, c) for c in exists)
                params = [delta] * len(exists)
                if table == "biz_admission":
                    where = "admission_id = %s and admit_time is not null"
                    params.append(aid)
                elif "admission_id" in cols[table]:
                    where = "admission_id = %s"
                    params.append(aid)
                else:
                    continue
                sql = "update %s set %s where %s" % (table, sets, where)
                try:
                    his_cur.execute(sql, params)
                except Exception as e:
                    print("  [warn] 平移 %s 失败: %s" % (table, e))
            # 2) 落一条 RUNNING 的 BILLED 实例，供住院状态机纳管
            seq += 1
            inst_id = int(time.time() * 1000) * 1000 + seq
            run_no = "SIM-INPATIENT-%s-%04d" % (now.strftime("%Y%m%d%H%M%S"), seq % 10000)
            idem = "INPATIENT:%s:%s:R" % (r["patient_id"], aid)
            next_action = "在院观察：第%d天/计划%d天" % (
                (now.date() - new_admit.date()).days + 1, los)
            try:
                sim_cur.execute("""
                    insert into sim_run_instance
                    (id, run_no, biz_type, title, patient_id, patient_name, dept_id, dept_name, doctor_name,
                     ref_no, status, stage, next_action, idempotency_key, total_sec, fail_reason, detail_json,
                     start_time, end_time, create_time, update_time)
                    values (%s,%s,'INPATIENT',%s,%s,%s,%s,%s,%s,%s,'RUNNING','BILLED',%s,%s,null,null,%s,%s,null,%s,%s)
                """, (inst_id, run_no, r["patient_name"], r["patient_id"], r["patient_name"], r["dept_id"],
                      r.get("dept_name") or "", ctx.get("doctorName") or "", str(aid), next_action, idem,
                      json.dumps(ctx, ensure_ascii=False), now, now, now))
                stat["inserted"] += 1
            except Exception as e:
                print("  [warn] 写实例失败 admission=%s: %s" % (aid, e))

    if not DRY:
        his.commit()
        sim.commit()

    print("结果：", stat)
    print("样本：")
    sample = q("""select date(admit_time) d, count(*) c from biz_admission
                  where del_flag=0 and admit_status=1 group by d order by d desc limit 15""")
    for x in sample:
        print("  ", x["d"], x["c"])
    lens = q("""select case when timestampdiff(day, admit_time, now()) < 1 then '0-1天'
                       when timestampdiff(day, admit_time, now()) < 3 then '1-3天'
                       when timestampdiff(day, admit_time, now()) < 7 then '3-7天'
                       when timestampdiff(day, admit_time, now()) < 14 then '7-14天'
                       when timestampdiff(day, admit_time, now()) < 30 then '14-30天'
                       else '>30天' end b, count(*) c
                from biz_admission where del_flag=0 and admit_status=1 group by b""")
    print("在院住院日分布:", [(x["b"], x["c"]) for x in lens])


if __name__ == "__main__":
    main()