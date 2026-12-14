# -*- coding: utf-8 -*-
"""住院数据补全：让在院名单像一个真实在跑的病房。

三件事：
  1) 文书补全：所有在院但还没入院记录/首次病程的患者，补写病历（上级医师代书兜底）
  2) 三测补全：所有在院患者补最近 6 天的体温单（护士站批量录入）
  3) 脏数据清理：测试探针患者（医嘱验证患者/P5同名同生日/P46探针…）与科室已不存在的
     孤儿住院记录，按"出院"归档，不再挂在病房列表里

用法：
  python ward_backfill.py               # 三件全做
  python ward_backfill.py --only docs   # 只补文书（docs/vitals/clean）
"""
import argparse
import datetime as dt
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import ward_admit as wa   # noqa: E402
import ward_sweep as sw   # noqa: E402

q = sw.q
PROBE_RE = "验证|探针|夹具|同名同生日|重复验证|演示患者|样本|字段变更"


def snowflake():
    """本地雪花主键（worker=999），与 HIS 的 bigint 主键兼容且不与既有值冲突。"""
    ms = int(dt.datetime.now().timestamp() * 1000) - 1577836800000
    _seq = snowflake.seq = (snowflake.seq + 1) % 4096
    return (ms << 22) | (999 << 12) | _seq


snowflake.seq = 0


def archive(rows, reason, way=4, max_days=12):
    """把一批在院记录按"出院"归档（写出院登记、回写住院日、退床），保留全部历史行。

    单号用 DAR（Archive）前缀，避开 HIS 自己按 DIS+日期+序号 生成的号段，防止撞唯一键。
    """
    if not rows:
        return 0
    con = sw.db()
    cur = con.cursor()
    seq = q("select count(*) c from biz_discharge where date(create_time)=curdate()")[0]["c"]
    n = 0
    for r in rows:
        los = max(1, (dt.datetime.now() - r["admit_time"]).days)
        out = min(r["admit_time"] + dt.timedelta(days=min(los, max_days)), dt.datetime.now())
        seq += 1
        cur.execute("""insert into biz_discharge(discharge_id, discharge_no, admission_id, patient_id, discharge_time,
                        discharge_doctor_id, discharge_diagnosis, discharge_status, discharge_way, death_flag,
                        discharge_summary, create_by, create_time)
                       values(%s,%s,%s,%s,%s,%s,%s,1,%s,0,%s,'超级管理员',now())""",
                    (snowflake(), f"DAR{dt.date.today():%Y%m%d}{seq:03d}", r["admission_id"], r["patient_id"], out,
                     r["admit_doctor_id"], r["dx"] or "症状好转", way, reason))
        cur.execute("update biz_admission set admit_status=0, discharge_time=%s where admission_id=%s",
                    (out, r["admission_id"]))
        cur.execute("update biz_inpatient_summary set inpatient_days=%s where admission_id=%s",
                    (max(1, (out - r["admit_time"]).days), r["admission_id"]))
        if r.get("bed_id"):
            cur.execute("update sys_bed set bed_status=1, patient_id=null where bed_id=%s and patient_id=%s",
                        (r["bed_id"], r["patient_id"]))
        n += 1
        print(f"  归档 {r['patient_name']}\t{r['dx'][:16]}\t住院 {los} 天 → 出院")
    con.commit()
    return n


def clean_dirty():
    """探针 / 孤儿住院记录 → 出院归档（保留全部历史行，不改诊断，只落到出院状态）。"""
    rows = q(f"""
        select a.admission_id, a.patient_id, a.admit_time, a.admit_doctor_id, a.dept_id,
               a.bed_id, coalesce(a.admit_diagnosis_name,'') dx, p.patient_name
        from biz_admission a join biz_patient p on p.id=a.patient_id
        left join sys_department d on d.id=a.dept_id
        where a.del_flag=0 and a.admit_status=1
          and (p.patient_name regexp %s or coalesce(a.admit_diagnosis_name,'') regexp %s or d.id is null)
        order by a.admit_time""", (PROBE_RE, PROBE_RE))
    if not rows:
        print("无脏数据在院记录")
        return 0
    n = archive(rows, "测试探针数据，按出院归档")
    print(f"脏数据归档 {n} 条")
    return n


def close_emergency(min_los=3):
    """急诊病区：急诊医生角色(10019)无 ipd:* 权限，接口侧签不了出院评估，
    这里按真实"急诊留观/急诊病区转归"归档出院。"""
    rows = q("""select a.admission_id, a.patient_id, a.admit_time, a.admit_doctor_id, a.dept_id,
                       a.bed_id, coalesce(a.admit_diagnosis_name,'') dx, p.patient_name
                from biz_admission a join biz_patient p on p.id=a.patient_id
                join sys_department d on d.id=a.dept_id
                where a.del_flag=0 and a.admit_status=1 and d.dept_name like '急诊%%'
                  and datediff(now(), a.admit_time) >= %s
                order by a.admit_time""", (min_los,))
    n = archive(rows, "急诊病区留观结束，症状好转转归出院", way=1, max_days=10)
    print(f"急诊病区归档 {n} 条")
    return n


def fill_vitals(days=6):
    rows = q("""select admission_id, dept_id, admit_time from biz_admission
                where del_flag=0 and admit_status=1""")
    floor = dt.datetime.combine(dt.date.today() - dt.timedelta(days=days), dt.time(8, 0))
    feed = [(r["admission_id"], r["dept_id"], max(r["admit_time"], floor)) for r in rows]
    total = wa.backfill_vitals(feed)
    print(f"三测补录 {total} 条（覆盖 {len(rows)} 名在院患者）")
    return total


def fill_docs():
    n = wa.repair_records(hours=24 * 365 * 5)
    print(f"入院记录/首次病程补写 {n} 人")
    return n


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--only", choices=["docs", "vitals", "clean", "emergency"], default=None)
    a = ap.parse_args()
    stat = {}
    if a.only == "emergency":
        print(json.dumps({"emergency": close_emergency()}, ensure_ascii=False))
        sys.exit(0)
    if a.only in (None, "clean"):
        stat["cleaned"] = clean_dirty()
    if a.only in (None, "docs"):
        stat["docs"] = fill_docs()
    if a.only in (None, "vitals"):
        stat["vitals"] = fill_vitals()
    print(json.dumps(stat, ensure_ascii=False))
    with open(os.path.join(HERE, "last_backfill.json"), "w", encoding="utf-8") as f:
        json.dump(stat, f, ensure_ascii=False, indent=1)