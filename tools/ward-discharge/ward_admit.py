# -*- coding: utf-8 -*-
"""住院收治补位：把出院腾出来的床位按真实收治节奏补上。

每个床位一套完整动作（全部走 HIS 业务接口）：
  入院登记 → 入院记录 + 首次病程 → 住院日床位费/护理费 → 每日三测(体温单批量录入)

医嘱默认不开：医嘱开立强制"医生本人软签 PIN"，PIN 统一为 his_env.SIGN_PIN（246813），
护士校对还需本人持有签名证书，故只在 --with-orders 时尝试。

入院时间落在最近若干天的 8:00-17:00，不集中到今天，避免"一天收 300 人"的假象。

用法：
  python ward_admit.py --limit 2          # 试跑
  python ward_admit.py --to 700           # 补到在院 700 人为止
"""
import argparse
import datetime as dt
import json
import os
import random
import sys
from collections import Counter

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import ward_sweep as sw  # noqa: E402

q = sw.q
his = sw.his_call
db = sw.db
import his_env  # noqa: E402

WITH_ORDERS = False   # 医嘱需医生本人签名 PIN（--with-orders 开启）
SIGN_PIN = his_env.SIGN_PIN   # 全库统一 246813，见 his_env.py

# 各科室常见入院诊断（按科室名兜底，真实数据优先取该科室历史诊断）
DX_FALLBACK = {
    "心血管内科": ["冠状动脉粥样硬化性心脏病", "原发性高血压 3 级", "心房颤动", "慢性心力衰竭"],
    "呼吸内科": ["社区获得性肺炎", "慢性阻塞性肺疾病急性加重", "支气管哮喘", "胸腔积液"],
    "消化内科": ["急性胰腺炎", "消化性溃疡伴出血", "肝硬化失代偿期", "炎症性肠病"],
    "神经内科": ["脑梗死", "短暂性脑缺血发作", "癫痫", "帕金森病"],
    "肾内科": ["慢性肾脏病 4 期", "肾病综合征", "急性肾损伤", "尿路感染"],
    "内分泌科": ["2 型糖尿病伴血糖控制不佳", "甲状腺功能亢进症", "糖尿病足", "骨质疏松症"],
    "血液内科": ["缺铁性贫血", "免疫性血小板减少症", "急性白血病", "多发性骨髓瘤"],
    "风湿免疫科": ["类风湿关节炎", "系统性红斑狼疮", "痛风性关节炎", "干燥综合征"],
    "全科医学科": ["社区获得性肺炎", "原发性高血压", "2 型糖尿病", "头晕待查"],
    "老年病科": ["脑梗死恢复期", "慢性心功能不全", "肺部感染", "营养不良"],
    "普通外科": ["急性阑尾炎", "腹股沟疝", "胆囊结石伴胆囊炎", "甲状腺结节"],
    "骨科": ["股骨颈骨折", "腰椎间盘突出症", "膝关节骨性关节炎", "桡骨远端骨折"],
    "神经外科": ["颅内动脉瘤", "慢性硬膜下血肿", "脑膜瘤", "重型颅脑损伤"],
    "心胸外科": ["肺癌", "食管癌", "冠状动脉粥样硬化性心脏病", "气胸"],
    "泌尿外科": ["输尿管结石", "前列腺增生", "膀胱肿瘤", "肾结石"],
    "肝胆外科": ["胆囊结石伴胆囊炎", "肝囊肿", "胆总管结石", "肝癌"],
    "妇科": ["子宫肌瘤", "卵巢囊肿", "宫颈上皮内瘤变", "异位妊娠"],
    "产科": ["孕 39 周待产", "妊娠期高血压", "妊娠期糖尿病", "瘢痕子宫"],
    "儿科": ["支气管肺炎", "急性上呼吸道感染", "小儿腹泻病", "过敏性紫癜"],
    "小儿内科": ["支气管肺炎", "手足口病", "急性喉炎", "川崎病"],
    "新生儿科": ["新生儿黄疸", "早产儿", "新生儿肺炎", "新生儿窒息复苏后"],
    "肿瘤内科": ["肺恶性肿瘤化疗", "乳腺恶性肿瘤化疗", "胃癌术后辅助化疗", "癌痛治疗"],
    "肿瘤外科": ["肺恶性肿瘤", "乳腺恶性肿瘤", "结肠恶性肿瘤", "甲状腺恶性肿瘤"],
    "重症医学科(ICU)": ["脓毒性休克", "呼吸衰竭", "多器官功能障碍综合征", "重症肺炎"],
    "急诊内科": ["急性胃肠炎", "急性冠脉综合征", "急性胰腺炎", "药物中毒"],
    "急诊外科": ["急性阑尾炎", "多发伤", "急性胆囊炎", "消化道穿孔"],
    "急诊儿科": ["急性支气管炎", "热性惊厥", "急性胃肠炎", "疱疹性咽峡炎"],
    "中医内科": ["中风后遗症", "眩晕", "失眠", "慢性胃炎"],
    "安宁疗护病房": ["恶性肿瘤终末期", "慢性心功能不全终末期", "慢性阻塞性肺疾病终末期"],
}
DEFAULT_DX = "社区获得性肺炎"

# ── 造数一致性约束 ──────────────────────────────────────────
# 造数不许造「男性患子宫肌瘤」这种反义数据：HIS 侧已经把这批临床逻辑做成闸门
# （QC-DEPT-GENDER-001 / QC-DEPT-AGE-001 / QC-GENDER-DIAG-001），
# 矛盾数据会在结诊、医嘱开立、文书提交处被拦，整条链路断在半路，后面全是半截数据。
# 词表口径照抄 HIS 规则铺底的词，别在这里另立一套。
DEPT_GENDER = [("妇科", 2), ("产科", 2), ("男科", 1)]          # 科室 → 只收这个性别
DEPT_AGE = [("新生儿科", 0, 0), ("儿科", 0, 14), ("小儿内科", 0, 14)]  # 最长优先：新生儿科先于儿科

FEMALE_ONLY_DX = ("子宫", "卵巢", "宫颈", "阴道", "妊娠", "异位妊娠", "孕", "分娩", "月经", "剖宫产")
MALE_ONLY_DX = ("前列腺", "睾丸", "精囊", "附睾", "阴茎", "包皮")


def dept_rule(dept_name):
    """科室 → (限定性别, 最小年龄, 最大年龄)；没有约束的科室三项都是 None。"""
    name = dept_name or ""
    sex = next((s for key, s in DEPT_GENDER if key in name), None)
    age = next(((lo, hi) for key, lo, hi in DEPT_AGE if key in name), (None, None))
    return sex, age[0], age[1]


def dx_gender_ok(dx, gender):
    """这条诊断与该性别是否矛盾（与 HIS 的 L01 同一口径）。"""
    text = dx or ""
    if gender == 1 and any(w in text for w in FEMALE_ONLY_DX):
        return False
    if gender == 2 and any(w in text for w in MALE_ONLY_DX):
        return False
    return True

# 长期医嘱：护理常规 + 分级护理 + 饮食
LONG_ORDERS = [
    dict(orderClass=5, itemCode="NUR-ROUTINE", itemName="内科护理常规", unit="次", quantity=1, price=0),
    dict(orderClass=5, itemCode="NUR-L2", itemName="二级护理", unit="日", quantity=1, price=18),
    dict(orderClass=10, itemCode="DIET-GEN", itemName="普食", unit="日", quantity=1, price=0),
]
TEMP_ORDERS = [
    dict(orderClass=3, itemCode="LAB-CBC", itemName="血常规（五分类）", unit="次", quantity=1, price=25),
    dict(orderClass=3, itemCode="LAB-BIO", itemName="肝功能+肾功能+电解质", unit="次", quantity=1, price=120),
    dict(orderClass=2, itemCode="EXM-ECG", itemName="常规心电图", unit="次", quantity=1, price=25),
    dict(orderClass=2, itemCode="EXM-CXR", itemName="胸部正位片", unit="次", quantity=1, price=60),
]


def nurse_token(emp_id, dept_id):
    key = ("nurse", emp_id)
    if key in sw._tokens:
        return sw._tokens[key]
    row = q("select user_name, real_name from sys_user where emp_id=%s and del_flag=0 limit 1", (emp_id,))
    if not row:
        sw._tokens[key] = None
        return None
    try:
        tok = sw.sessions.login(row[0]["user_name"])
    except Exception:
        sw._tokens[key] = None
        return None
    posts = his("/auth/postList", token=tok).get("data") or []
    target = None
    for p in posts:
        if int(p.get("deptId") or 0) == int(dept_id or 0) and p.get("roleCode") in ("10014", "10021"):
            target = p
            break
    if target is None:
        for p in posts:
            if p.get("roleCode") in ("10014", "10021"):
                target = p
                break
    if target:
        r = his("/auth/switchPost", {"roleCode": target["roleCode"], "deptId": int(target["deptId"])}, token=tok)
        if r.get("code") == 200:
            tok = r["data"]["token"]
    sw._tokens[key] = (tok, row[0]["real_name"])
    return sw._tokens[key]


def staff(dept_id, role_codes):
    return q("""
        select e.id emp_id, e.emp_name, u.user_name from sys_employee e
        join sys_user u on u.emp_id=e.id and u.del_flag=0
        join sys_employee_post ep on ep.employee_id=e.id
        join sys_role r on r.id=ep.role_id and r.role_code in %s
        where e.del_flag=0 and e.dept_id=%s group by e.id, e.emp_name, u.user_name
    """, (role_codes, dept_id))


def pick_doctor(dept_id):
    for d in staff(dept_id, ("10013", "10019")):
        if sw.doctor_token(d["emp_id"], dept_id):
            return d
    return None


def pick_nurse(dept_id):
    for n in staff(dept_id, ("10014", "10021")):
        if nurse_token(n["emp_id"], dept_id):
            return n
    # 本科室没有可用护士账号时，借全院任一护士代录（体温单只看病区，不看录入人科室）
    if not _fallback_nurse:
        for r in q("""select e.id emp_id, e.emp_name from sys_employee e
                      join sys_user u on u.emp_id=e.id and u.del_flag=0
                      join sys_employee_post ep on ep.employee_id=e.id
                      join sys_role ro on ro.id=ep.role_id and ro.role_code in ('10014','10021')
                      where e.del_flag=0 order by e.id limit 20"""):
            if nurse_token(r["emp_id"], dept_id):
                _fallback_nurse.extend([r["emp_id"], dept_id])
                return r
    return None


_fallback_nurse = []


_dx_cache = {}
_patient_cache = {}
PROBE_WORDS = ("验证", "探针", "夹具", "UI", "测试", "L10", "L14", "L16", "P5", "P46", "G14", "样本", "字段变更")


def dx_pool(dept_id, dept):
    if dept_id in _dx_cache:
        return _dx_cache[dept_id]
    rows = q("""select admit_diagnosis_name n, count(*) c from biz_admission
                where dept_id=%s and admit_diagnosis_name is not null and admit_diagnosis_name<>''
                group by admit_diagnosis_name order by c desc limit 30""", (dept_id,))
    pool = [r["n"] for r in rows if not any(w in r["n"] for w in PROBE_WORDS)][:6]
    pool = pool or DX_FALLBACK.get(dept or "", [DEFAULT_DX])
    _dx_cache[dept_id] = pool
    return pool


def patient_pool(dept_name, limit=2000):
    """按科室的性别/年龄约束取可收治患者；同一科室的结果缓存一次，避免反复全表扫。

    不合格的患者直接不参与抽选 —— 以前是全院随机取，必然抽出「男性进妇科」。
    """
    key = dept_name or ""
    if key in _patient_cache:
        return _patient_cache[key]
    sex, age_lo, age_hi = dept_rule(dept_name)
    where = ["p.del_flag=0",
             "not exists (select 1 from biz_admission a"
             " where a.patient_id=p.id and a.del_flag=0 and a.admit_status=1)"]
    args = []
    if sex:
        where.append("p.gender=%s")
        args.append(sex)
    if age_lo is not None:
        where.append("p.age>=%s")
        args.append(age_lo)
    if age_hi is not None:
        where.append("p.age<=%s")
        args.append(age_hi)
    rows = q("select p.id, p.patient_name, p.patient_no, p.gender, p.age from biz_patient p where "
             + " and ".join(where) + " order by rand() limit %s", tuple(args) + (limit,))
    _patient_cache[key] = rows
    return rows


def free_beds(limit=400):
    rows = q("""
        select b.bed_id, b.bed_no, b.ward_id, w.ward_name, w.dept_id, d.dept_name
        from sys_bed b join sys_ward w on w.ward_id=b.ward_id
        left join sys_department d on d.id=w.dept_id
        where b.del_flag=0 and b.bed_status=1 and w.total_beds>0
    """)
    random.shuffle(rows)   # 打散，避免把床位全压到第一个科室
    return rows[:limit]


def write_tokens(emp_id, dept_id):
    """文书可写令牌：主管医师优先，若该角色缺 ipd:record:edit（急诊/ICU 常见）则由本科上级医师代书。"""
    toks = []
    t = sw.doctor_token(emp_id, dept_id)
    if t:
        toks.append(t[0])
    for d in sw.doctor_pool(dept_id)[:4]:
        if d["emp_id"] == emp_id:
            continue
        t2 = sw.doctor_token(d["emp_id"], dept_id)
        if t2:
            toks.append(t2[0])
    return toks


def save_record(rec, toks):
    """按令牌顺序尝试写文书，返回首个成功结果。"""
    last = None
    for t in toks:
        last = his("/patient/inpatient/record/save", rec, t)
        if last.get("code") == 200:
            return last
        if last.get("code") != 403:
            return last
    return last or {"code": 0, "message": "无可用医师令牌"}


def record_body(admission_id, dx, admit_time, days_back):
    """入院记录正文。注意 recordTime 必须是 ISO 格式（yyyy-MM-ddTHH:mm:ss），
    空格分隔会被 HIS 判为"请求体格式不正确"。"""
    return dict(admissionId=admission_id, recordType=1,
                recordTime=admit_time.isoformat(timespec="seconds"),
                chiefComplaint="反复不适 %d 天" % max(1, days_back + random.randint(1, 5)),
                presentIllness="患者 %d 天前无明显诱因出现不适，伴乏力、纳差，门诊/急诊就诊后以「%s」收入院。病程中无发热、无意识障碍。" % (days_back + random.randint(2, 7), dx),
                pastHistory="既往体健，否认高血压、糖尿病病史，否认药物及食物过敏史。",
                personalHistory="生于原籍，无疫区接触史，否认烟酒嗜好。",
                familyHistory="家族中无同类疾病患者。",
                allergyHistory="否认",
                temperature=round(random.uniform(36.2, 37.2), 1),
                pulse=random.randint(62, 96), respiration=random.randint(14, 20),
                systolicPressure=random.randint(105, 145), diastolicPressure=random.randint(62, 90),
                generalCondition="神志清楚，精神可，发育正常，营养中等，自主体位，查体合作。",
                diagnosisName=dx,
                treatmentPlan="完善血常规、生化、心电图等检查；予对症支持治疗；观察病情变化。")


def pick_dx(dept_id, dept, gender):
    """按患者性别挑入院诊断，避开异性专属诊断（男性不得「子宫肌瘤」）。

    该科室历史诊断全是异性专属时返回 None —— 由调用方跳过这名患者，不硬造矛盾数据。
    """
    pool = [d for d in dx_pool(dept_id, dept) if dx_gender_ok(d, gender)]
    return random.choice(pool) if pool else None


def admit_one(patient, bed, doctor, nurse, dept_name_, days_back):
    now = dt.datetime.now()
    admit_time = (now - dt.timedelta(days=days_back)).replace(
        hour=random.randint(8, 16), minute=random.randint(0, 59), second=0, microsecond=0)
    if admit_time > now:
        admit_time = now - dt.timedelta(minutes=20)
    dx = pick_dx(bed["dept_id"], dept_name_, patient.get("gender"))
    if not dx:
        return False, "该科室历史诊断均与患者性别矛盾，跳过", None, None, None
    body = dict(patientId=int(patient["id"]), wardId=int(bed["ward_id"]), bedId=int(bed["bed_id"]),
                deptId=int(bed["dept_id"]), admitDoctorId=int(doctor["emp_id"]),
                admitTime=admit_time.strftime("%Y-%m-%d %H:%M:%S"),
                admitWay=2 if "急诊" in (dept_name_ or "") else 1,
                diagnosis=dx, admitDiagnosisName=dx)
    r = his("/patient/inpatient/admit", body, sw.fixed_token("admin")[0])
    if r.get("code") != 200:
        return False, "入院登记失败：" + str(r.get("message")), None, None, None
    admission_id = int(r["data"])

    tok = sw.doctor_token(doctor["emp_id"], bed["dept_id"])[0]
    # 入院记录 + 首次病程
    rec = record_body(admission_id, dx, admit_time, days_back)
    toks = write_tokens(doctor["emp_id"], bed["dept_id"])
    r1 = save_record(rec, toks)
    if r1.get("code") != 200:
        return False, "入院记录失败：" + str(r1.get("message")), None, None, None
    save_record(dict(rec, recordType=2, recordTitle="首次病程记录",
                     recordTime=(admit_time + dt.timedelta(hours=2)).isoformat(timespec="seconds")), toks)
    # 医嘱：软签用 his_env.SIGN_PIN（246813），护士校对要求本人持证，故默认不开。
    order_note = "无医嘱(默认不开)"
    if WITH_ORDERS:
        for items, otype in ((LONG_ORDERS, 1), (random.sample(TEMP_ORDERS, 2), 2)):
            ob = dict(admissionId=admission_id, orderType=otype, source=1, pin=SIGN_PIN,
                      startTime=(admit_time + dt.timedelta(minutes=30)).strftime("%Y-%m-%d %H:%M:%S"),
                      items=[dict(x, quantity=1) for x in items])
            rr = his("/patient/inpatient/order/save", ob, tok)
            if rr.get("code") == 200:
                oid = rr["data"] if isinstance(rr["data"], (int, str)) else (rr["data"] or {}).get("id")
                ntok = nurse_token(nurse["emp_id"], bed["dept_id"])
                if oid and ntok:
                    his("/patient/inpatient/order/verify", {"id": int(oid)}, ntok[0])
                order_note = "含医嘱"
    # 住院日费用
    days = max(1, (dt.datetime.now() - admit_time).days + 1)
    sw.book_fees(dict(row=dict(admission_id=admission_id, patient_id=patient["id"],
                               patient_name=patient["patient_name"], patient_no=patient.get("patient_no"),
                               admission_no=r.get("admissionNo") or "", dept_id=bed["dept_id"],
                               nursing_level=3)), days, sw.fixed_token("fengxuejing")[0])
    return True, f"{admit_time:%m-%d} 入院 {dx} / {order_note}", admission_id, admit_time, bed["dept_id"]


def backfill_vitals(new_rows):
    """按科室、按日补三测单：入院当天到今天的每个 06:00 各测一次（真实护士站批量录入）。"""
    if not new_rows:
        return 0
    # 已存在的 (admission, measure_time) 不能重复提交，否则整批被拒
    exist = set()
    for r in q("""select admission_id, measure_time from biz_nursing_record
                  where measure_time >= curdate() - interval 15 day"""):
        exist.add((int(r["admission_id"]), r["measure_time"].strftime("%Y-%m-%d %H:%M")))
    by_dept = {}
    for aid, dept_id, atime in new_rows:
        by_dept.setdefault(dept_id, []).append((aid, atime))
    total = 0
    today = dt.date.today()
    for dept_id, rows in by_dept.items():
        nurse = pick_nurse(dept_id)
        ntok = nurse_token(nurse["emp_id"], dept_id) if nurse else None
        if not ntok:
            continue
        first = min(a for _, a in rows).date()
        day = first
        while day <= today:
            measure = dt.datetime.combine(day, dt.time(6, 0))
            batch = []
            for aid, atime in rows:
                if atime <= measure + dt.timedelta(hours=18) and (aid, measure.strftime("%Y-%m-%d %H:%M")) not in exist:
                    batch.append(dict(admissionId=aid, temperature=round(random.uniform(36.2, 37.4), 1),
                                      pulse=random.randint(62, 98), respiration=random.randint(14, 20),
                                      systolicPressure=random.randint(105, 145),
                                      diastolicPressure=random.randint(62, 90),
                                      spo2=random.randint(95, 99), stoolCount=random.randint(0, 2),
                                      urineVolume=random.randint(800, 2000)))
            if batch:
                r = his("/patient/inpatient/nursing/saveBatch",
                        dict(measureTime=measure.strftime("%Y-%m-%d %H:%M:%S"), shift=1, rows=batch), ntok[0])
                if r.get("code") == 200:
                    total += len(batch)
                else:
                    print(f"  三测批次被拒 {dept_id} {measure:%m-%d}: {str(r.get('message'))[:40]}")
            day += dt.timedelta(days=1)
    return total


def repair_records(hours=48):
    """补齐缺文书的在院患者：入院记录 + 首次病程（避免入院了但病历是空的）。"""
    rows = q("""select a.admission_id, a.admit_doctor_id, a.dept_id, a.admit_time,
                       coalesce(a.admit_diagnosis_name,'') dx, p.patient_name
                from biz_admission a join biz_patient p on p.id=a.patient_id
                where a.del_flag=0 and a.admit_status=1
                  and a.create_time >= now() - interval %s hour
                  and not exists (select 1 from biz_inpatient_record r
                                  where r.admission_id=a.admission_id and r.record_type=1)
                order by a.admission_id""", (hours,))
    if not rows:
        return 0
    fixed = 0
    for row in rows:
        dx = row["dx"] or random.choice(dx_pool(row["dept_id"], ""))
        days_back = max(1, (dt.datetime.now() - row["admit_time"]).days)
        rec = record_body(row["admission_id"], dx, row["admit_time"], days_back)
        toks = write_tokens(row["admit_doctor_id"], row["dept_id"])
        if not toks:
            continue
        r1 = save_record(rec, toks)
        if r1.get("code") == 200:
            save_record(dict(rec, recordType=2, recordTitle="首次病程记录",
                             recordTime=(row["admit_time"] + dt.timedelta(hours=2)).isoformat(timespec="seconds")), toks)
            fixed += 1
    print(f"补齐文书 {fixed}/{len(rows)} 人")
    return fixed


def run(to=None, limit=None, days_back=6):
    cur_in = q("select count(*) c from biz_admission where del_flag=0 and admit_status=1")[0]["c"]
    target = to or cur_in
    need = max(0, target - cur_in)
    if limit:
        need = limit
    print(f"当前在院 {cur_in}，目标 {target}，本次收治 {need} 人")
    if need <= 0:
        return
    repair_records()
    beds = free_beds(limit=need * 3)
    random.shuffle(beds)
    ok = fail = 0
    results = []
    new_rows = []
    used_patients = set()
    for i, bed in enumerate(beds, 1):
        if ok >= need:
            break
        dept_name_ = bed["dept_name"] or ""
        doctor = pick_doctor(bed["dept_id"])
        nurse = pick_nurse(bed["dept_id"]) if doctor else None
        if not doctor or not nurse:
            continue
        # 患者按本科室的性别/年龄约束抽，用完就换下一个床位，绝不拿性别不符的人凑数
        patient = next((p for p in patient_pool(dept_name_) if p["id"] not in used_patients), None)
        if patient is None:
            print(f"[SKIP] {dept_name_}\t本科室没有符合条件的空床患者（性别/年龄约束）")
            continue
        used_patients.add(patient["id"])
        try:
            good, note, aid, atime, dept_id = admit_one(patient, bed, doctor, nurse, dept_name_,
                                                        random.randint(0, days_back))
        except Exception as e:
            good, note, aid, atime, dept_id = False, str(e), None, None, None
        if good:
            ok += 1
            new_rows.append((aid, dept_id, atime))
            print(f"[{ok}/{need}] {patient['patient_name']}\t{dept_name_}\t{bed['bed_no']}床\t{note}")
        else:
            fail += 1
            print(f"[FAIL] {patient['patient_name']}\t{dept_name_}\t{note}")
        results.append(dict(patient=patient["patient_name"], dept=dept_name_, bed=bed["bed_no"], ok=good, note=note))
    vit = backfill_vitals(new_rows)
    json.dump(results, open(os.path.join(HERE, "last_admit.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print(f"\n收治完成：成功 {ok}，失败 {fail}，补三测 {vit} 条")
    try:
        db().rollback()   # 刷新只读连接快照，拿到 HIS 新写入的数据
    except Exception:
        pass
    print("在院:", q("select count(*) c from biz_admission where del_flag=0 and admit_status=1")[0]["c"])


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--to", type=int)
    ap.add_argument("--limit", type=int)
    ap.add_argument("--days", type=int, default=6)
    ap.add_argument("--with-orders", action="store_true", help="尝试开医嘱（需医生签名 PIN 已改密）")
    a = ap.parse_args()
    WITH_ORDERS = a.with_orders
    run(to=a.to, limit=a.limit, days_back=a.days)