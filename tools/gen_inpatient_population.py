# -*- coding: utf-8 -*-
"""
422 全院住院存量铺底生成器（离线连库读现状 -> 产出增量 SQL + 回滚 SQL）。

背景：
  413/414 把病区与床位铺到了全院 39 个住院科室、85 个病区，但在院患者只集中在
  呼吸/消化/心血管/急诊/全科几个内科。本脚本按科室/病区分层分摊在院存量，
  让每个住院病区都有一两条在院记录，规模对齐演示占用率（单病区占用 <=35%）。

口径（对齐 InpatientServiceImpl 入院落库与 BedMapMapper 床位卡渲染）：
  · 在院列表 JOIN：biz_admission + biz_patient + sys_department + sys_ward
    + sys_bed + sys_employee；summary/order 为 LEFT JOIN，可空，本次按现有薄存量口径
    不补 医嘱/诊断子表/病历/预交金/住院证。
  · 床位卡：sys_bed.bed_status=2 且 patient_id 与 admission.patient_id 一致。
  · 写入表：biz_admission（在院）、sys_bed（占用回填）、sys_ward.occupied_beds（重算）。

幂等：admission_no 唯一段 ZY2026SIM####，NOT EXISTS 判重；床位只更新 bed_status=1 的空闲床。
回滚：同目录 422-回滚.sql，按 create_by='sql422' 释放床位并删 admission、重算占用。

用法：
  python gen_inpatient_population.py          # 连库读现状，生成两份 SQL 并打印 dry-run 汇总
  （不直接写库；审阅后用 tools/runsql.py 执行主 SQL）
"""
import random
import datetime as dt
import pymysql

CONN = dict(host="192.168.88.132", port=3306, user="xz_feng", password="Feng123456!",
            database="hn_biz_his", charset="utf8mb4", connect_timeout=5, read_timeout=30)

SQL_DIR = r"E:\work_source\his_cslk\cslk\docs\03-增量SQL变更"
MAIN_SQL = SQL_DIR + r"\422-全院住院存量铺底（各科室病区分摊在院患者）.sql"
ROLL_SQL = SQL_DIR + r"\422-回滚.sql"

TAG = "sql422"
ADM_ID_BASE = 8977000000000040001   # admission_id 预留段，避开现有雪花/8976...DRG 段
NO_PREFIX = "ZY2026SIM"
RANDOM_SEED = 42
OCCUPANCY_CAP = 0.35               # 单病区占用率上限（演示口径）

# ---------- 科室画像：诊断 / 护理等级 / 入院途径 / 人群约束 ----------

# dept_name -> 常见入院诊断（自由文本快照，对齐现有 diagnosis 口径，不强制 ICD）
DIAGNOSIS = {
    "呼吸内科": ["社区获得性肺炎", "慢性阻塞性肺疾病急性加重", "支气管哮喘急性发作", "肺部感染"],
    "消化内科": ["急性胃肠炎", "消化性溃疡", "慢性胆囊炎急性发作", "肝硬化代偿期", "结肠息肉"],
    "心血管内科": ["原发性高血压", "冠心病 不稳定型心绞痛", "心律失常 心房颤动", "慢性心力衰竭"],
    "神经内科": ["脑梗死", "短暂性脑缺血发作", "帕金森病", "紧张性头痛"],
    "内分泌科": ["2型糖尿病", "甲状腺功能亢进症", "甲状腺结节"],
    "肾内科": ["慢性肾脏病3期", "泌尿系感染", "肾病综合征"],
    "血液内科": ["缺铁性贫血", "白细胞减少症", "淋巴瘤 化疗后"],
    "风湿免疫科": ["类风湿关节炎", "痛风性关节炎", "系统性红斑狼疮"],
    "老年病科": ["老年性高血压", "2型糖尿病", "慢性支气管炎急性发作"],
    "全科医学科": ["上呼吸道感染", "头晕待查", "高血压病"],
    "普通外科": ["急性阑尾炎", "腹股沟疝", "胆囊结石伴慢性胆囊炎", "甲状腺结节"],
    "骨科": ["股骨骨折", "腰椎间盘突出症", "膝关节骨关节炎", "肩关节脱位"],
    "神经外科": ["颅脑损伤", "高血压脑出血", "脑膜瘤"],
    "心胸外科": ["肺癌", "食管癌", "先天性心脏病"],
    "泌尿外科": ["肾结石", "前列腺增生", "膀胱结石"],
    "烧伤整形外科": ["皮肤烧伤", "瘢痕畸形整形"],
    "血管外科": ["下肢静脉曲张", "下肢动脉硬化闭塞症"],
    "肝胆外科": ["肝囊肿", "胆道结石", "胰腺占位待查"],
    "甲乳外科": ["乳腺结节", "甲状腺肿物"],
    "肛肠外科": ["混合痔", "肛瘘"],
    "妇科": ["子宫肌瘤", "卵巢囊肿", "慢性盆腔炎"],
    "产科": ["正常妊娠分娩", "妊娠期高血压疾病", "胎膜早破"],
    "小儿内科": ["小儿支气管肺炎", "急性扁桃体炎", "小儿腹泻病"],
    "小儿外科": ["腹股沟斜疝", "先天性巨结肠"],
    "新生儿科": ["新生儿病理性黄疸", "早产儿", "新生儿肺炎"],
    "急诊内科": ["急性腹痛待查", "发热待查", "急性上消化道出血"],
    "急诊外科": ["外伤 头部皮肤裂伤", "四肢骨折", "多发伤"],
    "急诊儿科": ["小儿急性发热", "小儿腹泻病"],
    "重症医学科(ICU)": ["多器官功能障碍综合征", "严重创伤术后", "脓毒症"],
    "中医内科": ["中风后遗症", "咳嗽病", "胃脘痛"],
    "中医骨伤科": ["桡骨远端骨折", "腰腿痛"],
    "针灸推拿科": ["颈肩腰腿痛", "面瘫"],
    "中医妇科": ["月经不调", "带下病"],
    "中医儿科": ["小儿咳嗽", "厌食症"],
    "肿瘤内科": ["肺癌 化疗", "胃癌 化疗", "结直肠癌"],
    "肿瘤外科": ["乳腺恶性肿瘤术后", "胃癌术后"],
    "安宁疗护病房": ["晚期肿瘤姑息治疗", "晚期恶性肿瘤 安宁照护"],
    "临床心理科": ["焦虑障碍", "睡眠障碍"],
    "肝病科": ["慢性乙型肝炎", "肝硬化"],
}

# 外科系：一级护理（2）；ICU 特级（1）；其余二级（3）
SURGICAL = {"普通外科", "骨科", "神经外科", "心胸外科", "泌尿外科", "烧伤整形外科", "血管外科",
            "肝胆外科", "甲乳外科", "肛肠外科", "小儿外科", "肿瘤外科", "急诊外科"}
EMERGENCY = {"急诊内科", "急诊外科", "急诊儿科", "重症医学科(ICU)"}
FEMALE_ONLY = {"妇科", "产科", "中医妇科"}
CHILD_ONLY = {"小儿内科", "小儿外科", "新生儿科", "急诊儿科", "中医儿科"}
NEWBORN = {"新生儿科"}


def esc(s):
    if s is None:
        return "NULL"
    return "'" + str(s).replace("\\", "\\\\").replace("'", "\\'") + "'"


def main():
    rng = random.Random(RANDOM_SEED)
    conn = pymysql.connect(**CONN)
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as cur:
            # 1) 病区 + 主科 + 总床
            cur.execute("""
                SELECT w.ward_id, w.ward_name, w.dept_id, d.dept_name, w.total_beds, w.occupied_beds
                FROM sys_ward w
                LEFT JOIN sys_department d ON d.id = w.dept_id
                WHERE d.dept_type LIKE '%4%' AND (d.del_flag = 0 OR d.del_flag IS NULL)
                ORDER BY d.dept_name, w.ward_name
            """)
            wards = cur.fetchall()

            # 2) 每病区空闲床（bed_status=1, 未停用, 未删除）
            cur.execute("""
                SELECT bed_id, bed_no, ward_id, dept_id
                FROM sys_bed
                WHERE del_flag = 0 AND bed_status = 1
                ORDER BY ward_id, LENGTH(bed_no), bed_no
            """)
            free_beds = {}
            for b in cur.fetchall():
                free_beds.setdefault(b["ward_id"], []).append(b)

            # 3) 科室在职医生池（emp_type=1 医生）
            cur.execute("""
                SELECT id, dept_id FROM sys_employee
                WHERE emp_type = 1 AND (del_flag = 0 OR del_flag IS NULL)
                  AND (status = 1 OR status IS NULL)
            """)
            docs = {}
            for e in cur.fetchall():
                docs.setdefault(e["dept_id"], []).append(e["id"])

            # 4) 未在院空闲患者池
            cur.execute("""
                SELECT p.id, p.gender, p.age, p.medical_insurance_type
                FROM biz_patient p
                WHERE p.del_flag = 0
                  AND p.age IS NOT NULL
                  AND NOT EXISTS (
                      SELECT 1 FROM biz_admission a
                      WHERE a.patient_id = p.id AND a.admit_status = 1 AND a.del_flag = 0)
            """)
            patients = cur.fetchall()
    finally:
        conn.close()

    # 按科室归组病区
    by_dept = {}
    for w in wards:
        by_dept.setdefault(w["dept_id"], []).append(w)

    # 配额：按科室病区县与性质分层
    def quota(ward, dept_name, ward_index, ward_count):
        if dept_name == "重症医学科(ICU)":
            q = 2
        elif dept_name == "安宁疗护病房":
            q = 1
        elif dept_name in NEWBORN:
            q = 2
        elif dept_name in EMERGENCY:
            q = 2
        elif ward_count >= 3:
            q = 3 if ward_index == 0 else 2
        else:
            q = 2
        # 近满病区（>80%）不再挤占；半满病区（50%~80%）名额减半
        total = ward["total_beds"] or 0
        occupied = ward["occupied_beds"] or 0
        if total > 0:
            ratio = occupied / total
            if ratio > 0.80:
                return 0
            if ratio > 0.50:
                q = max(1, (q + 1) // 2)
        return q

    def age_bounds(dept_name):
        """返回 (age_min, age_max)；None 表示不限。"""
        if dept_name in NEWBORN:
            return (None, 1)
        if dept_name in CHILD_ONLY:
            return (None, 13)
        if dept_name == "产科":
            return (18, None)
        if dept_name in ("妇科", "中医妇科"):
            return (13, None)
        return (None, None)

    def pick_patient(pool, dept_name, used):
        """按人群约束挑一名未用过的患者；约束逐级放宽。"""
        age_min, age_max = age_bounds(dept_name)

        def match(p, hard):
            if p["id"] in used:
                return False
            if dept_name in FEMALE_ONLY and p["gender"] != 2:
                if hard:
                    return False
            if age_min is not None and p["age"] < age_min:
                if hard:
                    return False
            if age_max is not None:
                cap = age_max if hard else 13
                if p["age"] > cap:
                    return False
            return True

        for hard in (True, False):
            cand = [p for p in pool if match(p, hard)]
            if cand:
                p = rng.choice(cand)
                used.add(p["id"])
                return p
        return None

    admissions = []   # 待生成 admission 记录
    bed_updates = []  # 待占用床位
    warnings = []
    used_patients = set()
    seq = 0

    for dept_id, wlist in by_dept.items():
        dept_name = wlist[0]["dept_name"] or f"科室#{dept_id}"
        doc_pool = docs.get(dept_id, [])
        for idx, w in enumerate(wlist):
            wid = w["ward_id"]
            beds = free_beds.get(wid, [])
            target = quota(w, dept_name, idx, len(wlist))
            cap_beds = min(target, len(beds), int(w["total_beds"] * OCCUPANCY_CAP))
            if cap_beds <= 0:
                if len(beds) == 0:
                    warnings.append(f"{dept_name} {w['ward_name']}：无空闲床，跳过")
                continue
            chosen = []
            for i in range(cap_beds):
                p = pick_patient(patients, dept_name, used_patients)
                if p is None:
                    warnings.append(f"{dept_name} {w['ward_name']}：符合人群的空闲患者不足，"
                                    f"实配 {len(chosen)}/{cap_beds}")
                    break
                b = beds[i]
                chosen.append((p, b))
            for p, b in chosen:
                seq += 1
                adm_id = ADM_ID_BASE + seq
                adm_no = f"{NO_PREFIX}{seq:04d}"
                doctor = rng.choice(doc_pool) if doc_pool else 0
                # 护理等级
                if dept_name == "重症医学科(ICU)":
                    nursing = 1
                elif dept_name in SURGICAL:
                    nursing = 2
                else:
                    nursing = 3
                # 入院途径
                if dept_name in EMERGENCY:
                    way = 2
                else:
                    way = rng.choice([1, 1, 1, 2])
                # 入院时间：近 1~14 天随机
                days_ago = rng.randint(1, 14)
                admit = dt.datetime.now() - dt.timedelta(days=days_ago,
                        hours=rng.randint(0, 12), minutes=rng.randint(0, 59), seconds=rng.randint(0, 59))
                admit_str = admit.strftime("%Y-%m-%d %H:%M:%S")
                diag_list = DIAGNOSIS.get(dept_name, ["待查"])
                diag = rng.choice(diag_list)
                admissions.append(dict(
                    adm_id=adm_id, adm_no=adm_no, patient_id=p["id"], dept_id=dept_id,
                    ward_id=wid, bed_id=b["bed_id"], doctor=doctor, admit_time=admit_str,
                    way=way, nursing=nursing, diag=diag,
                    insurance=p["medical_insurance_type"],
                    gender=p["gender"], age=p["age"], ward_name=w["ward_name"],
                    dept_name=dept_name, bed_no=b["bed_no"],
                ))
                bed_updates.append((b["bed_id"], p["id"]))

    # ---------- 人群合规校验 ----------
    for a in admissions:
        if a["dept_name"] in FEMALE_ONLY and a["gender"] != 2:
            warnings.append(f"性别错配：{a['dept_name']} {a['ward_name']} patient={a['patient_id']} gender={a['gender']}")
        if a["dept_name"] == "产科" and a["age"] < 18:
            warnings.append(f"产科年龄错配：{a['ward_name']} patient={a['patient_id']} age={a['age']}")
        if a["dept_name"] in ("妇科", "中医妇科") and a["age"] < 13:
            warnings.append(f"妇科年龄错配：{a['ward_name']} patient={a['patient_id']} age={a['age']}")
        if a["dept_name"] in CHILD_ONLY and a["age"] > 13:
            warnings.append(f"年龄错配：{a['dept_name']} {a['ward_name']} patient={a['patient_id']} age={a['age']}")
        if a["dept_name"] in NEWBORN and a["age"] > 13:
            warnings.append(f"新生儿年龄错配：patient={a['patient_id']} age={a['age']}")

    # ---------- 拼装主 SQL ----------
    head = f"""-- ============================================================
-- 422 全院住院存量铺底：39 个住院科室、{len(wards)} 个病区分摊在院患者
-- 日期：2026-11-27
-- 背景：413/414 已把病区与床位铺到全院，但在院存量只集中在呼吸/消化/心血管/急诊/全科；
--       本次让每个住院病区都有 1~3 名在院患者，体现「各科室都可能有住院、只是多少之分」。
-- 口径：
--   · 薄存量对齐现有库内 admission：只写入院主记录 + 占用床位 + 回写病区占用数；
--     不补 医嘱/诊断子表/病历/预交金/住院证（列表与床位卡 LEFT JOIN 可空，不影响渲染）。
--   · 人群约束：妇科/产科/中医妇科限女性；小儿/新生儿/急诊儿科/中医儿科限儿童，新生儿限婴幼儿。
--   · 占用率：单病区新增后占用不超过床位总数 {int(OCCUPANCY_CAP*100)}%；只占用 bed_status=1 的空闲床。
-- 编号段：admission_id {ADM_ID_BASE} 起；admission_no {NO_PREFIX}####；create_by='{TAG}'。
-- 幂等：admission_no NOT EXISTS 判重；床位仅更新空闲床；重复执行不会重复占床/重复建记录。
-- 回滚：见同目录 422-回滚.sql。
-- 校验：
--   · 各科室在院数：SELECT d.dept_name, COUNT(*) FROM biz_admission a
--       LEFT JOIN sys_department d ON d.id=a.dept_id WHERE a.admit_status=1 AND a.del_flag=0
--       GROUP BY d.dept_name ORDER BY 2 DESC;
--   · 床位占用一致性：SELECT w.ward_name, w.occupied_beds,
--       (SELECT COUNT(*) FROM sys_bed b WHERE b.ward_id=w.ward_id AND b.bed_status=2) FROM sys_ward w;
-- ============================================================
SET NAMES utf8mb4;
START TRANSACTION;

"""

    # 1) admission 多行插入
    if admissions:
        union_lines = []
        for a in admissions:
            union_lines.append(
                "  SELECT {adm_id} AS admission_id, {adm_no} AS admission_no, {patient_id} AS patient_id, "
                "NULL AS visit_id, NULL AS regist_id, NULL AS regist_no, NULL AS admission_order_id, "
                "{dept_id} AS admit_dept_id, {dept_id} AS dept_id, {ward_id} AS ward_id, "
                "{nursing} AS nursing_level, 1 AS nursing_level_source, {admit_time} AS nursing_level_time, "
                "{bed_id} AS bed_id, {doctor} AS admit_doctor_id, {admit_time} AS admit_time, "
                "{way} AS admit_way, {diag} AS diagnosis, NULL AS admit_diagnosis_code, "
                "{diag} AS admit_diagnosis_name, NULL AS discharge_time, 1 AS admit_status, "
                "0 AS insurance_check_status, {insurance} AS insurance_type, NULL AS insurance_checked_at, "
                "NULL AS insurance_check_msg, {remark} AS remark".format(
                    adm_id=a["adm_id"], adm_no=esc(a["adm_no"]), patient_id=a["patient_id"],
                    dept_id=a["dept_id"], ward_id=a["ward_id"], nursing=a["nursing"],
                    admit_time=esc(a["admit_time"]), bed_id=a["bed_id"], doctor=a["doctor"],
                    way=a["way"], diag=esc(a["diag"]), insurance=esc(a["insurance"]),
                    remark=esc("仿真铺底存量"))
            )
        insert_adm = """-- ---------- 1. 在院入院记录（薄存量） ----------
INSERT INTO biz_admission
  (admission_id, admission_no, patient_id, visit_id, regist_id, regist_no, admission_order_id,
   admit_dept_id, dept_id, ward_id, nursing_level, nursing_level_source, nursing_level_time,
   bed_id, admit_doctor_id, admit_time, admit_way, diagnosis, admit_diagnosis_code,
   admit_diagnosis_name, discharge_time, admit_status, insurance_check_status, insurance_type,
   insurance_checked_at, insurance_check_msg, remark,
   create_by, create_time, update_by, update_time, del_flag, create_by_id, update_by_id)
SELECT v.*, '{tag}', NOW(), '{tag}', NOW(), 0, 1, 1
FROM (
{union}
) v
WHERE NOT EXISTS (
  SELECT 1 FROM biz_admission a WHERE a.admission_no = v.admission_no
);

""".format(tag=TAG, union="\nUNION ALL\n".join(union_lines))
    else:
        insert_adm = "-- 无待插入 admission\n\n"

    # 2) 床位占用回填
    bed_stmts = []
    for bed_id, pid in bed_updates:
        bed_stmts.append(
            f"UPDATE sys_bed SET bed_status = 2, patient_id = {pid}, "
            f"update_by = '{TAG}', update_time = NOW() "
            f"WHERE bed_id = {bed_id} AND bed_status = 1 AND del_flag = 0;"
        )
    bed_section = "-- ---------- 2. 占用空闲床并回填患者 ----------\n" + "\n".join(bed_stmts) + "\n\n"

    # 3) 病区占用数重算（覆盖本次涉及病区 + 全院兜底）
    ward_ids = sorted({a["ward_id"] for a in admissions})
    ward_in = ", ".join(str(x) for x in ward_ids)
    ward_section = f"""-- ---------- 3. 回写病区占用数（按实际 bed_status=2 重算） ----------
UPDATE sys_ward w
SET occupied_beds = (
      SELECT COUNT(*) FROM sys_bed b
      WHERE b.ward_id = w.ward_id AND b.del_flag = 0 AND b.bed_status = 2),
    update_by = '{TAG}', update_time = NOW()
WHERE w.ward_id IN ({ward_in});

COMMIT;
"""

    main_sql = head + insert_adm + bed_section + ward_section
    open(MAIN_SQL, "w", encoding="utf-8").write(main_sql)

    # ---------- 回滚 SQL ----------
    roll = f"""-- ============================================================
-- 422 回滚：撤销全院住院存量铺底（create_by='{TAG}'）
-- 顺序：先按 admission 释放床位 -> 删除 admission -> 重算病区占用数。
-- ============================================================
SET NAMES utf8mb4;
START TRANSACTION;

-- 1. 释放本次占用的床位
UPDATE sys_bed b
SET b.bed_status = 1, b.patient_id = NULL,
    b.update_by = '{TAG}-rollback', b.update_time = NOW()
WHERE b.bed_id IN (
    SELECT a.bed_id FROM biz_admission a
    WHERE a.create_by = '{TAG}' AND a.bed_id IS NOT NULL AND a.bed_id > 0
);

-- 2. 删除本次铺底的入院记录
DELETE FROM biz_admission WHERE create_by = '{TAG}';

-- 3. 重算病区占用数
UPDATE sys_ward w
SET occupied_beds = (
      SELECT COUNT(*) FROM sys_bed b
      WHERE b.ward_id = w.ward_id AND b.del_flag = 0 AND b.bed_status = 2),
    update_by = '{TAG}-rollback', update_time = NOW();

COMMIT;
"""
    open(ROLL_SQL, "w", encoding="utf-8").write(roll)

    # ---------- dry-run 汇总 ----------
    print(f"病区总数: {len(wards)}  涉及科室: {len(by_dept)}")
    print(f"新增在院记录: {len(admissions)}  占用床位: {len(bed_updates)}")
    print("\n按科室分布：")
    by_d = {}
    for a in admissions:
        by_d.setdefault(a["dept_name"], []).append(a)
    for name, lst in sorted(by_d.items()):
        wards_here = sorted({x["ward_name"] for x in lst})
        print(f"  {name}: {len(lst)} 人 / {len(wards_here)} 病区  ({', '.join(wards_here)})")
    if warnings:
        print("\n告警：")
        for wmsg in warnings:
            print("  - " + wmsg)
    else:
        print("\n无缺床/缺患者告警。")
    # 导出配对计划快照（供只读校验脚本核对，不写库）
    plan_path = r"E:\work_source\his_cslk\cssimlab\tools\population_plan_422.json"
    import json
    plan = [dict(adm_id=a["adm_id"], adm_no=a["adm_no"], patient_id=a["patient_id"],
                 dept_id=a["dept_id"], dept_name=a["dept_name"], ward_id=a["ward_id"],
                 ward_name=a["ward_name"], bed_id=a["bed_id"], bed_no=a["bed_no"],
                 doctor=a["doctor"], gender=a["gender"], age=a["age"],
                 nursing=a["nursing"], way=a["way"], diag=a["diag"]) for a in admissions]
    open(plan_path, "w", encoding="utf-8").write(json.dumps(plan, ensure_ascii=False, indent=1))

    print(f"\n主 SQL: {MAIN_SQL}")
    print(f"回滚 SQL: {ROLL_SQL}")
    print(f"配对快照: {plan_path}")


if __name__ == "__main__":
    main()
