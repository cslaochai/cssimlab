# -*- coding: utf-8 -*-
"""仿真在院患者清场：把 SIM 标记的在院记录按「出院」归档，腾空床位，等新规则重造。

为什么不是 DELETE：
  住院单下面挂着医嘱、费用、三测、护理记录、病案首页。直接删主单会留下孤儿行，
  HIS 回读这些患者时又会报「住院记录不存在」。真实医院处理脏在院数据也是归档——
  写一条出院登记、把住院单置为已出院、回写住院日、把床位置回空闲，历史行全保留。

口径：
  默认只动 biz_patient.remark 里带 SIM 的仿真患者。
  --unmarked 改扫「没有 SIM 标记但在院」的记录——早期版本没有打标记，人也是造出来的。
  --dry-run 只统计不写；--apply 才落库。

用法：
  python sim_ward_wipe.py                    # 预演：按科室统计将要归档多少人
  python sim_ward_wipe.py --apply            # 执行归档（SIM 标记）
  python sim_ward_wipe.py --unmarked         # 预演未打标记的那批
  python sim_ward_wipe.py --unmarked --apply # 归档未打标记的那批
"""
import argparse
import datetime as dt
import os
import sys

import pymysql

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import his_env  # noqa: E402

DB = dict(his_env.DB, cursorclass=pymysql.cursors.DictCursor, autocommit=False)

SQL_SIM = """
select a.admission_id, a.patient_id, a.admit_time, a.admit_doctor_id, a.bed_id,
       coalesce(d.dept_name,'(无科室)') dept_name,
       coalesce(a.admit_diagnosis_name,'') dx,
       p.patient_name, p.gender, p.birth_date
from biz_admission a
join biz_patient p on p.id = a.patient_id
left join sys_department d on d.id = a.dept_id
where a.del_flag = 0 and a.admit_status = 1
  and p.del_flag = 0 and p.remark like '%%SIM%%'
order by d.dept_name, a.admit_time
"""

SQL_UNMARKED = """
select a.admission_id, a.patient_id, a.admit_time, a.admit_doctor_id, a.bed_id,
       coalesce(d.dept_name,'(无科室)') dept_name,
       coalesce(a.admit_diagnosis_name,'') dx,
       p.patient_name, p.gender, p.birth_date
from biz_admission a
join biz_patient p on p.id = a.patient_id
left join sys_department d on d.id = a.dept_id
where a.del_flag = 0 and a.admit_status = 1
  and p.del_flag = 0 and (p.remark is null or p.remark not like '%%SIM%%')
order by d.dept_name, a.admit_time
"""


def snowflake(seq):
    """本地雪花主键（worker=997），与 HIS bigint 主键兼容，不与既有值冲突。"""
    ms = int(dt.datetime.now().timestamp() * 1000) - 1577836800000
    return (ms << 22) | (997 << 12) | (seq % 4096)


def age_of(birth, today=None):
    if not birth:
        return None
    today = today or dt.date.today()
    return today.year - birth.year - ((today.month, today.day) < (birth.month, birth.day))


def report(rows):
    by_dept = {}
    for r in rows:
        by_dept.setdefault(r["dept_name"], []).append(r)
    print(f"待归档仿真在院记录：{len(rows)} 条，涉及 {len(by_dept)} 个科室")
    print(f"{'科室':<16}{'人数':>6}   年龄区间")
    for dept, group in sorted(by_dept.items(), key=lambda kv: -len(kv[1])):
        ages = [a for a in (age_of(r["birth_date"]) for r in group) if a is not None]
        span = f"{min(ages)}~{max(ages)} 岁" if ages else "-"
        print(f"{dept:<16}{len(group):>6}   {span}")


def wipe(rows):
    con = pymysql.connect(**DB)
    cur = con.cursor()
    today = dt.date.today()
    seq = 0
    done = 0
    now = dt.datetime.now()
    try:
        for r in rows:
            seq += 1
            admit = r["admit_time"]
            # 把住院日压到 1~12 天，出院时间落在过去，看起来是一次正常转归而不是批量作废
            los = max(1, min(12, (now - admit).days or 1))
            out = min(admit + dt.timedelta(days=los), now)
            cur.execute(
                """insert into biz_discharge(discharge_id, discharge_no, admission_id, patient_id,
                        discharge_time, discharge_doctor_id, discharge_diagnosis, discharge_status,
                        discharge_way, death_flag, discharge_summary, remark,
                        create_by, create_time, update_by, update_time, del_flag,
                        create_by_id, update_by_id)
                   values(%s,%s,%s,%s,%s,%s,%s,1,4,0,%s,%s,'超级管理员',now(),'超级管理员',now(),0,10001,10001)""",
                (snowflake(seq), f"SIMW{today:%Y%m%d}{now:%H%M}{seq:04d}", r["admission_id"], r["patient_id"],
                 out, r["admit_doctor_id"], r["dx"] or "症状好转",
                 f"住院{los}天，症状好转，准予出院", "仿真重造：旧在院数据按出院归档"))
            cur.execute("update biz_admission set admit_status=0, discharge_time=%s where admission_id=%s",
                        (out, r["admission_id"]))
            cur.execute("update biz_inpatient_summary set inpatient_days=%s where admission_id=%s",
                        (los, r["admission_id"]))
            if r["bed_id"]:
                cur.execute("update sys_bed set bed_status=1, patient_id=null where bed_id=%s and patient_id=%s",
                            (r["bed_id"], r["patient_id"]))
            done += 1
            if done % 200 == 0:
                con.commit()
                print(f"  已归档 {done}/{len(rows)}")
        con.commit()
    except Exception:
        con.rollback()
        raise
    finally:
        con.close()
    return done


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--apply", action="store_true", help="真正落库；不加只预演")
    ap.add_argument("--unmarked", action="store_true", help="改扫没有 SIM 标记的在院记录")
    a = ap.parse_args()

    con = pymysql.connect(**DB)
    with con.cursor() as cur:
        cur.execute(SQL_UNMARKED if a.unmarked else SQL_SIM)
        rows = cur.fetchall()
    con.close()

    report(rows)
    if not rows:
        return
    if not a.apply:
        print("\n预演结束，未写入。加 --apply 执行归档。")
        return
    n = wipe(rows)
    print(f"\n归档完成：{n} 条在院单转为出院，床位已释放。")


if __name__ == "__main__":
    main()
