# -*- coding: utf-8 -*-
"""422 铺底计划只读校验：连库核对 编号冲突 / 患者人群 / 医生归属 / 床位空闲 / 重复占用。不写库。"""
import json, pymysql

CONN = dict(host="192.168.88.132", port=3306, user="xz_feng", password="Feng123456!",
            database="hn_biz_his", charset="utf8mb4", connect_timeout=5, read_timeout=30)
PLAN = r"E:\work_source\his_cslk\cssimlab\tools\population_plan_422.json"

FEMALE_ONLY = {"妇科", "产科", "中医妇科"}
CHILD_ONLY = {"小儿内科", "小儿外科", "新生儿科", "急诊儿科", "中医儿科"}
NEWBORN = {"新生儿科"}

plan = json.load(open(PLAN, encoding="utf-8"))
conn = pymysql.connect(**CONN)
issues = []

def fetch(cur, sql, ids):
    if not ids:
        return {}
    ph = ",".join(str(i) for i in ids)
    cur.execute(sql.format(ph=ph))
    return {r["id"]: r for r in cur.fetchall()}

with conn.cursor(pymysql.cursors.DictCursor) as cur:
    pids = [x["patient_id"] for x in plan]
    bids = [x["bed_id"] for x in plan]
    docs = [x["doctor"] for x in plan]
    wids = [x["ward_id"] for x in plan]

    # 编号冲突
    cur.execute("SELECT admission_no FROM biz_admission WHERE admission_no IN ({})".format(
        ",".join("'" + x["adm_no"] + "'" for x in plan)))
    clash_no = {r["admission_no"] for r in cur.fetchall()}
    cur.execute("SELECT admission_id FROM biz_admission WHERE admission_id IN ({})".format(
        ",".join(str(x["adm_id"]) for x in plan)))
    clash_id = {r["admission_id"] for r in cur.fetchall()}

    # 患者现状
    cur.execute("""SELECT id, patient_name, gender, age, del_flag FROM biz_patient
                   WHERE id IN ({})""".format(",".join(map(str, pids))))
    pat = {r["id"]: r for r in cur.fetchall()}
    cur.execute("""SELECT patient_id FROM biz_admission
                   WHERE admit_status=1 AND del_flag=0 AND patient_id IN ({})""".format(
        ",".join(map(str, pids))))
    in_hosp = {r["patient_id"] for r in cur.fetchall()}

    # 医生现状
    cur.execute("""SELECT id, emp_name, dept_id, emp_type, del_flag, status FROM sys_employee
                   WHERE id IN ({})""".format(",".join(map(str, set(docs)))))
    emp = {r["id"]: r for r in cur.fetchall()}

    # 床位现状
    cur.execute("""SELECT bed_id, bed_no, ward_id, dept_id, bed_status, patient_id, del_flag
                   FROM sys_bed WHERE bed_id IN ({})""".format(",".join(map(str, bids))))
    bed = {r["bed_id"]: r for r in cur.fetchall()}

    # 病区现状
    cur.execute("""SELECT ward_id, ward_name, dept_id FROM sys_ward
                   WHERE ward_id IN ({})""".format(",".join(map(str, set(wids)))))
    ward = {r["ward_id"]: r for r in cur.fetchall()}

# 重复分配检查
dup_pat = {p for p in pids if pids.count(p) > 1}
dup_bed = {b for b in bids if bids.count(b) > 1}

for x in plan:
    tag = f"{x['dept_name']}/{x['ward_name']}/{x['adm_no']}"
    if x["adm_no"] in clash_no:
        issues.append(f"[编号冲突] admission_no 已存在: {tag}")
    if x["adm_id"] in clash_id:
        issues.append(f"[ID冲突] admission_id 已存在: {tag}")

    p = pat.get(x["patient_id"])
    if not p:
        issues.append(f"[患者缺失] {tag} patient={x['patient_id']}")
    else:
        if p["del_flag"] != 0:
            issues.append(f"[患者已删] {tag} patient={x['patient_id']}")
        if x["patient_id"] in in_hosp:
            issues.append(f"[患者在院] {tag} patient={x['patient_id']} 已有在院记录")
        if x["dept_name"] in FEMALE_ONLY and p["gender"] != 2:
            issues.append(f"[性别错配] {tag} 限女性 实际 gender={p['gender']}")
        if x["dept_name"] in CHILD_ONLY and (p["age"] is None or p["age"] > 13):
            issues.append(f"[年龄错配] {tag} 限儿童 实际 age={p['age']}")
        if x["dept_name"] in NEWBORN and (p["age"] is None or p["age"] > 13):
            issues.append(f"[新生儿错配] {tag} age={p['age']}")
        if p["gender"] != x["gender"] or p["age"] != x["age"]:
            issues.append(f"[快照不符] {tag} 计划({x['gender']},{x['age']}) 库内({p['gender']},{p['age']})")

    d = emp.get(x["doctor"])
    if not d:
        issues.append(f"[医生缺失] {tag} doctor={x['doctor']}")
    else:
        if d["emp_type"] != 1:
            issues.append(f"[医生非医师] {tag} doctor={x['doctor']} emp_type={d['emp_type']}")
        if d["del_flag"] not in (0, None):
            issues.append(f"[医生已删] {tag} doctor={x['doctor']}")
        if d["dept_id"] != x["dept_id"]:
            issues.append(f"[医生跨科] {tag} doctor={x['doctor']} 属 {d['dept_id']} 拟收 {x['dept_id']}")

    b = bed.get(x["bed_id"])
    if not b:
        issues.append(f"[床位缺失] {tag} bed={x['bed_id']}")
    else:
        if b["del_flag"] != 0:
            issues.append(f"[床位已删] {tag} bed={x['bed_id']}")
        if b["bed_status"] != 1:
            issues.append(f"[床位非空闲] {tag} bed={x['bed_id']} status={b['bed_status']}")
        if b["ward_id"] != x["ward_id"]:
            issues.append(f"[床位跨病区] {tag} bed ward={b['ward_id']} plan ward={x['ward_id']}")

    w = ward.get(x["ward_id"])
    if not w:
        issues.append(f"[病区缺失] {tag} ward={x['ward_id']}")
    elif w["dept_id"] != x["dept_id"]:
        issues.append(f"[病区跨科] {tag} ward dept={w['dept_id']} plan dept={x['dept_id']}")

for p in dup_pat:
    issues.append(f"[患者重复分配] patient={p}")
for b in dup_bed:
    issues.append(f"[床位重复占用] bed={b}")

conn.close()
print(f"计划条数: {len(plan)}  患者池: {len(set(pids))}  床位池: {len(set(bids))}  医生池: {len(set(docs))}")
if issues:
    print(f"\n发现 {len(issues)} 个问题：")
    for i in issues:
        print("  - " + i)
else:
    print("\n全部校验通过：编号无冲突、患者人群合规、医生属本科室、床位空闲且病区一致、无重复分配。")
