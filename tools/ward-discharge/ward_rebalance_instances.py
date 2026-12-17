# -*- coding: utf-8 -*-
"""
补齐 ward_rebalance.py 第一轮「入院时间已回填、但新 RUNNING 实例因 next_action 超长写入失败」的缺口。

只做一件事：给「在院且没有 RUNNING INPATIENT 实例」的患者落一条 RUNNING/BILLED 实例，
入院时间直接读 HIS 已回填的 admit_time（不再平移任何时间），计划住院日按与第一轮相同的
确定性种子重算，计划出院时刻按 admit_time + los 确定性给出。

幂等：已有 RUNNING INPATIENT 实例的跳过。用法：python ward_rebalance_instances.py [--dry-run]
"""
import sys
import json
import random
import time
from datetime import datetime, timedelta

import pymysql

import ward_sweep as sw
from his_env import DB
from ward_rebalance import planned_los_days, std_days

DRY = "--dry-run" in sys.argv


def plan_discharge(now, admit_at, los, rnd):
    day = admit_at.date() + timedelta(days=los)
    if rnd.random() < 0.70:
        minute_of_day = 8 * 60 + rnd.randint(0, 210)
    else:
        minute_of_day = 14 * 60 + rnd.randint(0, 150)
    plan = datetime.combine(day, datetime.min.time()) + timedelta(minutes=minute_of_day)
    if plan <= now:
        if plan.date() == now.date() and now.hour < 17:
            plan = now + timedelta(minutes=rnd.randint(30, 90))
            if plan.hour >= 17:
                plan = now.replace(hour=17, minute=20, second=0, microsecond=0)
        else:
            tomorrow = now.date() + timedelta(days=1)
            minute_of_day = (8 * 60 + rnd.randint(0, 210)) if rnd.random() < 0.7 else (14 * 60 + rnd.randint(0, 150))
            plan = datetime.combine(tomorrow, datetime.min.time()) + timedelta(minutes=minute_of_day)
    return plan


def main():
    now = datetime.now().replace(microsecond=0)
    q = sw.q
    conn_kw = {k: v for k, v in DB.items() if k != "cursorclass"}
    sim = pymysql.connect(host=conn_kw["host"], port=conn_kw["port"], user=conn_kw["user"],
                          password=conn_kw["password"], database="hn_simlab", charset="utf8mb4",
                          cursorclass=pymysql.cursors.DictCursor, autocommit=False)
    sim_cur = sim.cursor()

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

    def running_instance(admission_id):
        sim_cur.execute("""select id from sim_run_instance
                           where biz_type='INPATIENT' and status='RUNNING' and ref_no=%s limit 1""",
                        (str(admission_id),))
        return sim_cur.fetchone()

    def latest_ctx(admission_id):
        sim_cur.execute("""select detail_json from sim_run_instance
                           where biz_type='INPATIENT' and ref_no=%s order by id desc limit 1""",
                        (str(admission_id),))
        r = sim_cur.fetchone()
        if not r or not r["detail_json"]:
            return {}
        try:
            return json.loads(r["detail_json"]) or {}
        except Exception:
            return {}

    seq = 0
    inserted = 0
    skipped = 0
    failed = 0
    stamp = now.strftime("%Y%m%d%H%M%S")
    for r in rows:
        aid = r["admission_id"]
        if running_instance(aid) is not None:
            skipped += 1
            continue
        old_admit = r["admit_time"]
        admit_at = old_admit if isinstance(old_admit, datetime) else now - timedelta(hours=1)
        rnd = random.Random(int(aid))
        los = planned_los_days(r["dept_name"], rnd)
        plan = plan_discharge(now, admit_at, los, random.Random(int(aid) ^ 0x77AA))

        ctx = latest_ctx(aid)
        ins = r.get("medical_insurance_type") or ""
        age_days = (now.date() - r["birth_date"]).days if r.get("birth_date") else ctx.get("ageDays", 0)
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
            "ageDays": age_days,
            "gender": r.get("gender") or ctx.get("gender", 0),
            "diagnosisName": r.get("diagnosis") or r.get("admit_diagnosis_name") or ctx.get("diagnosisName", ""),
            "diagnosisCode": r.get("admit_diagnosis_code") or ctx.get("diagnosisCode", ""),
            "doctorId": r.get("admit_doctor_id") or ctx.get("doctorId", 0),
            "insured": bool(ins) and ins not in ("自费", "0", "1"),
            "insuranceType": ins,
            "admitTime": admit_at.strftime("%Y-%m-%d %H:%M:%S"),
            "plannedLosDays": los,
            "plannedDischargeAt": plan.strftime("%Y-%m-%d %H:%M:%S"),
            "lastStageAt": admit_at.strftime("%Y-%m-%d %H:%M:%S"),
            "roundIndex": 0,
            "certReady": True,
            "failStreak": 0,
            "lastAttemptAt": "",
            "note": "存量在院患者错峰入院修复（ward_rebalance.py）",
        })
        stay_day = (now.date() - admit_at.date()).days + 1
        next_action = "在院观察：第%d天/计划%d天" % (stay_day, los)
        inserted += 1
        if DRY:
            continue
        seq += 1
        inst_id = int(time.time() * 1000) * 1000 + seq
        run_no = "SIM-IP-%s-%04d" % (stamp, seq)
        idem = "INPATIENT:%s:%s:R" % (r["patient_id"], aid)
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
        except Exception as e:
            failed += 1
            inserted -= 1
            if failed <= 10:
                print("  [warn] admission=%s: %s" % (aid, e))
    if not DRY:
        sim.commit()
    print("结果：inserted=%d skipped=%d failed=%d" % (inserted, skipped, failed))
    run_cnt = q("select count(*) c, count(distinct ref_no) d from hn_simlab.sim_run_instance where biz_type='INPATIENT' and status='RUNNING'")[0]
    print("RUNNING 实例：%s 条 / 覆盖 %s 人" % (run_cnt["c"], run_cnt["d"]))


if __name__ == "__main__":
    main()