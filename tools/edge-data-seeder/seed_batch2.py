# -*- coding: utf-8 -*-
"""第二批：营养筛查/膳食医嘱/订餐配送 + 日间手术 造数（全部走真实接口）"""
import sys, os, json, random, datetime
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import pymysql
import sessions as S

random.seed(20261213)
DB = dict(host="192.168.88.132", user="xz_feng", password="Feng123456!",
          database="hn_biz_his", charset="utf8mb4", cursorclass=pymysql.cursors.DictCursor)
TODAY = datetime.date(2026, 12, 13)
NOW = datetime.datetime(2026, 12, 13, 10, 30)

DEPTS = {
    19580003: ("shangjie", "mengyuni", 897001001, "沈春国"),
    19580004: ("jiangjingjing", "kongxinyu", 897001008, "温玉海"),
    19580005: ("yudong", "caoyaxia", 897001015, "王勇"),
    19580006: ("jinyingwei", "xusue", 897001022, "范福"),
    19580007: ("luojingyu", "xiangmengzhen", 897001029, "杨章祥"),
    19580008: ("shenxiaomei", "hongfanglin", 897001036, "毛丹雪"),
    19580009: ("dongpingyu", "huanglanlin", 897001043, "苏源"),
    19580011: ("yuyanting", "helinzhen", 897001057, "郝英倩"),
    19580013: ("kanghua", "shenmeidan", 897001071, "肖卫才"),
    19580014: ("yaorui", "kanglinglan", 897001078, "杜金荣"),
    19580015: ("shenhuidan", "wandanying", 897001085, "谢建成"),
    19580016: ("xuruiyang", "qiandanqin", 897001092, "廖玉成"),
    19580086: ("hehongying", "qiujieqi", 897001064, "冯玉荣"),
}
NUTRI = ("leilanju", 19580093)
result = {"screen": 0, "diet": 0, "meal": 0, "consult": 0, "stats": [], "daySurgery": 0, "errors": []}


def db():
    return pymysql.connect(**DB)


def ok(r):
    return r.get("code") == 200


def sess(user, role, dept):
    return S.session(user, str(role), dept)


def admissions(dept_id, n=4):
    c = db(); cur = c.cursor()
    cur.execute("""select admission_id,patient_id,dept_id,ward_id,bed_id,admit_time
                   from biz_admission where admit_status=1 and del_flag=0 and dept_id=%s
                   order by admit_time desc limit %s""", (dept_id, n))
    rows = cur.fetchall(); c.close(); return rows


# ---------------- 营养筛查 ----------------
def seed_screen():
    c = db(); cur = c.cursor()
    cur.execute("select distinct admission_id from biz_nutrition_screen where date(screen_time)='2026-12-13'")
    done = {r["admission_id"] for r in cur.fetchall()}; c.close()
    idx = 0
    for dept, (nurse, head, doc_emp, doc_name) in DEPTS.items():
        rows = admissions(dept, 3)
        if not rows:
            continue
        try:
            t = sess(nurse, 10014, dept)
        except Exception as e:
            result["errors"].append(f"nurse {nurse}: {e}"); continue
        for a in rows:
            idx += 1
            if a["admission_id"] in done:
                continue
            st = 3 if dept == 19580011 else (2 if dept in (19580004, 19580009) else 1)
            if idx % 5 == 1:
                imp, sev, age = 2, 2, 1
            elif idx % 5 == 2:
                imp, sev, age = 1, 1, 0
            elif idx % 5 == 3:
                imp, sev, age = 0, 0, 1
            else:
                imp, sev, age = 2, 0, 0
            body = {
                "admissionId": a["admission_id"], "screenType": st,
                "impairScore": imp, "severityScore": sev, "ageScore": age,
                "heightCm": round(random.uniform(158, 178), 1),
                "weightKg": round(random.uniform(48, 82), 1),
                "weightLossPercent": round(random.uniform(0, 8), 1),
                "screenSource": 1 if idx % 4 else 2,
                "screenTime": (NOW - datetime.timedelta(days=idx % 3, hours=idx % 5)).strftime("%Y-%m-%d %H:%M:%S"),
                "remark": "入院24小时内完成营养风险筛查" if idx % 4 else "转科后复筛",
            }
            if st != 1:
                body["totalScore"] = imp + sev + age
            r = S.call("/patient/inpatient/nutrition/screenUpsert", body, token=t)
            if ok(r):
                result["screen"] += 1
            else:
                result["errors"].append(f"screen {a['admission_id']}: {r.get('message')}")


# ---------------- 膳食方案 + 订餐 ----------------
DIETS = ["NORMAL", "SOFT", "DIABETES", "LOW_SALT", "HALF_LIQUID", "HIGH_PROTEIN", "KIDNEY", "GOUT"]
def seed_diet():
    made = []
    c = db(); cur = c.cursor()
    cur.execute("select distinct admission_id from biz_diet_plan where date(create_time)='2026-12-13' and del_flag=0")
    done = {r["admission_id"] for r in cur.fetchall()}; c.close()
    dept_list = list(DEPTS.items())
    pick = []
    for dept, cfg in dept_list:
        for a in admissions(dept, 2):
            if a["admission_id"] not in done:
                pick.append((dept, cfg, a))
    random.shuffle(pick)
    for i, (dept, cfg, a) in enumerate(pick[:20]):
        nurse, head, doc_emp, doc_name = cfg
        try:
            t = sess(head, 10021, dept)
        except Exception:
            try:
                t = sess(nurse, 10014, dept)
            except Exception as e:
                result["errors"].append(f"diet login {dept}: {e}"); continue
        body = {"admissionId": a["admission_id"], "dietCode": DIETS[i % len(DIETS)],
                "startTime": (NOW - datetime.timedelta(hours=i)).strftime("%Y-%m-%d %H:%M:%S"),
                "remark": "按营养筛查结果下达膳食医嘱"}
        r = S.call("/patient/inpatient/diet/planUpsert", body, token=t)
        if ok(r):
            result["diet"] += 1
            made.append((dept, r["data"]["id"]))
        else:
            result["errors"].append(f"diet {a['admission_id']}: {r.get('message')}")
    # 营养科接收（留 3 条待接收）
    tn = sess(NUTRI[0], 10031, NUTRI[1])
    for i, (dept, pid) in enumerate(made):
        if i % 7 == 0:
            continue
        r = S.call("/patient/inpatient/diet/planConfirm", {"ids": [pid], "accept": True}, token=tn)
        if not ok(r):
            result["errors"].append(f"confirm {pid}: {r.get('message')}")
    # 停餐 1 条（检查禁食）
    if made:
        dept, pid = made[-1]
        tstop = sess(DEPTS[dept][1], 10021, dept)
        r = S.call("/patient/inpatient/diet/planStop",
                   {"id": pid, "stopTime": NOW.strftime("%Y-%m-%d %H:%M:%S"), "reason": "明日胃镜检查，遵医嘱禁食"}, token=tstop)
        if not ok(r):
            result["errors"].append(f"stop {pid}: {r.get('message')}")
    # 生成今日订餐
    r = S.call("/patient/inpatient/diet/mealGenerate",
               {"mealDate": TODAY.isoformat(), "overwrite": False}, token=tn)
    if ok(r):
        result["meal"] = r["data"].get("generatedCount", 0)
    else:
        result["errors"].append(f"mealGenerate: {r.get('message')}")
        return
    # 推进状态：已配餐 / 已配送 / 已签收
    q = S.call("/patient/inpatient/diet/mealListPage",
               {"pageNum": 1, "pageSize": 200, "mealDate": TODAY.isoformat()}, token=tn)
    ids = [x["id"] for x in (q.get("data", {}) or {}).get("records", [])]
    if ids:
        third = max(1, len(ids) // 3)
        for target, part in ((1, ids), (2, ids[:2 * third]), (3, ids[:third])):
            rr = S.call("/patient/inpatient/diet/mealStatus", {"ids": part, "deliverStatus": target, "signBy": "配餐员"}, token=tn)
            if not ok(rr):
                result["errors"].append(f"mealStatus {target}: {rr.get('message')}")


# ---------------- 营养会诊 ----------------
def seed_consult():
    c = db(); cur = c.cursor()
    cur.execute("""select s.admission_id,s.dept_id from biz_nutrition_screen s
                   join biz_admission a on a.admission_id=s.admission_id
                   where a.admit_status=1 and s.risk_flag=1
                   and s.admission_id not in (select admission_id from biz_consultation where consult_category=2)
                   order by s.id desc limit 6""")
    highs = cur.fetchall(); c.close()
    tn = sess(NUTRI[0], 10031, NUTRI[1])
    for i, h in enumerate(highs):
        cfg = DEPTS.get(h["dept_id"])
        if not cfg:
            continue
        nurse, head, doc_emp, doc_name = cfg
        try:
            th = sess(head, 10021, h["dept_id"])
        except Exception as e:
            result["errors"].append(f"head {head}: {e}"); continue
        r = S.call("/patient/inpatient/nutrition/consultApply",
                   {"admissionId": h["admission_id"], "toDeptId": NUTRI[1], "consultType": 2,
                    "isUrgent": 1 if i == 0 else 0, "doctorId": doc_emp,
                    "reason": "NRS2002 评分≥3 分，存在营养风险，请营养科会诊制定营养支持方案"}, token=th)
        if not ok(r):
            result["errors"].append(f"consultApply {h['admission_id']}: {r.get('message')}"); continue
        result["consult"] += 1
        cid = None
        q = S.call("/patient/inpatient/nutrition/consultListPage",
                   {"pageNum": 1, "pageSize": 5, "admissionId": h["admission_id"]}, token=tn)
        recs = (q.get("data") or {}).get("records") or []
        pend = [x for x in recs if x.get("consultStatus") == 1]
        if pend:
            cid = pend[0].get("consultationId")
        if cid:
            S.call("/patient/inpatient/nutrition/consultAccept", {"consultationId": cid, "remark": "营养科已接诊"}, token=tn)
            if i % 2 == 0:
                S.call("/patient/inpatient/nutrition/consultFinish",
                       {"consultationId": cid, "conclusion": "建议经口营养补充，每日额外补充乳清蛋白 20g，2 周后复查 NRS2002"},
                       token=tn)


# ---------------- 营养指标 ----------------
def seed_stats():
    tn = sess(NUTRI[0], 10031, NUTRI[1])
    for m in ("2026-09", "2026-10", "2026-11", "2026-12"):
        r = S.call("/patient/inpatient/nutrition/generateStats", {"statMonth": m, "scopeType": 1}, token=tn)
        result["stats"].append((m, r.get("code")))
    r = S.call("/patient/inpatient/nutrition/generateStats", {"statMonth": "2026-12", "scopeType": 2}, token=tn)
    result["stats"].append(("2026-12-dept", r.get("code")))


# ---------------- 日间手术 ----------------
DS_ITEMS = {  # item_id: (dept_id, level, doctor_id, doctor_name)
    892000000000000602: (19580020, 3, 897001120, "徐宝信"),
    892000000000000601: (19580013, 2, 897001071, "肖卫才"),
    892000000000000603: (19580030, 3, 897001197, "郭长峰"),
    892000000000000604: (19580013, 2, 897001071, "肖卫才"),
    892000000000000701: (19580013, 2, 897001072, "罗向永"),
}


def pick_patients(n=24, min_age=18, max_age=80):
    c = db(); cur = c.cursor()
    cur.execute("""select id,patient_no,patient_name,gender,age from biz_patient
                   where del_flag=0 and age between %s and %s and patient_name not like %s
                   and id not in (select patient_id from biz_day_surgery_apply)
                   order by rand() limit 600""", (min_age, max_age, "%验证%"))
    rows = cur.fetchall(); c.close()
    good = [r for r in rows if 2 <= len(r["patient_name"]) <= 4
            and all('\u4e00' <= ch <= '\u9fa5' for ch in r["patient_name"])]
    return good[:n]


def seed_day_surgery(reset=False):
    # 按岗位真实账号走完整闭环：医生开单/评估/安排/完成/取消，病区护士离院/随访
    # 医生账号直接取 DS_ITEMS 的 doctor_id → sys_user.user_name；护士取同科室 10014 账号
    DS_NURSE = {19580013: "kanghua", 19580020: "hemengyi", 19580030: "momeinan"}
    DS_DOC_USER = {897001071: "xiaoweicai", 897001072: "luoxiangyong",
                   897001120: "xubaoxin", 897001197: "guozhangfeng"}
    if reset:
        c = db(); cur = c.cursor()
        cur.execute("""select id from biz_day_surgery_apply
                       where date(create_time) >= '2026-12-01' and del_flag=0
                         and (remark='日间手术预约登记' or create_by='超级管理员')""")
        for r in cur.fetchall():
            cur.execute("update biz_day_surgery_apply set del_flag=1 where id=%s", (r["id"],))
            cur.execute("update biz_day_surgery_follow set del_flag=1 where apply_id=%s", (r["id"],))
        c.commit(); c.close()
    pats = pick_patients(30)
    if len(pats) < 20:
        result["errors"].append(f"患者不足: {len(pats)}")
        return
    today = datetime.date.today()
    # (目标状态, 计划日偏移, 手术时刻)
    spec = ([(1, 6, None)] * 2 + [(1, 4, None)] * 2 +
            [(2, 3, None)] * 3 +
            [(3, 1, 9)] * 2 + [(3, 2, 10)] +
            [(4, 0, 8), (4, 0, 9)] + [(4, 0, 10)] +
            [(5, -1, 8), (5, -2, 9), (5, -3, 8), (5, -4, 9), (5, -5, 8), (5, -6, 9)] +
            [(6, 2, None)])
    made = []
    for i, (target, dayoff, hour) in enumerate(spec):
        item_id = list(DS_ITEMS.keys())[i % 5]
        dept, level, doc_id, doc_name = DS_ITEMS[item_id]
        p = pats[i]
        doc_user = DS_DOC_USER[doc_id]
        nurse_user = DS_NURSE[dept]
        try:
            td = sess(doc_user, 10013, dept)
            tn = sess(nurse_user, 10014, dept)
        except Exception as e:
            result["errors"].append(f"ds login {doc_user}/{nurse_user}@{dept}: {e}"); continue
        pdate = today + datetime.timedelta(days=dayoff)
        body = {"itemId": item_id, "patientId": p["id"], "deptId": dept, "doctorId": doc_id,
                "planSurgeryDate": pdate.isoformat(), "remark": "日间手术预约登记"}
        r = S.call("/patient/daySurgery/applyUpsert", body, token=td)
        if not ok(r):
            result["errors"].append(f"ds apply {p['patient_name']}: {r.get('message')}"); continue
        made.append((r["data"]["id"], target, pdate, hour, doc_name, i, td, tn))
        result["daySurgery"] += 1

    for aid, target, pdate, hour, doc_name, i, td, tn in made:
        if target in (1, 6):
            continue
        if S.call("/patient/daySurgery/evaluate", {"id": aid, "evalResult": 1,
                "evalRemark": "心肺功能可耐受，凝血及感染筛查无禁忌，准予日间手术"}, token=td).get("code") != 200:
            result["errors"].append(f"ds eval {aid}"); continue
        if target == 2:
            continue
        surg = datetime.datetime.combine(pdate, datetime.time(hour or 9, 0)) + datetime.timedelta(minutes=20 * (i % 3))
        r = S.call("/patient/daySurgery/arrange", {"id": aid, "surgeryTime": surg.strftime("%Y-%m-%d %H:%M:%S"),
                    "operatingRoom": f"日间手术室{1 + i % 3}", "seqNo": i % 5 + 1,
                    "anesthesiaType": 1 if i % 2 else 2, "surgeon": doc_name}, token=td)
        if not ok(r):
            result["errors"].append(f"ds arrange {aid}: {r.get('message')}"); continue
        if target == 3:
            continue
        end = surg + datetime.timedelta(minutes=55 + 10 * (i % 3))
        r = S.call("/patient/daySurgery/finishSurgery", {"id": aid, "surgeryEndTime": end.strftime("%Y-%m-%d %H:%M:%S")}, token=td)
        if not ok(r):
            result["errors"].append(f"ds finish {aid}: {r.get('message')}"); continue
        if target == 4:
            continue
        dis = end + datetime.timedelta(hours=4, minutes=30)
        r = S.call("/patient/daySurgery/discharge", {"id": aid, "leaveType": 1,
                    "dischargeTime": dis.strftime("%Y-%m-%d %H:%M:%S"),
                    "dischargeRemark": "生命体征平稳，切口干燥，交代注意事项后离院"}, token=tn)
        if not ok(r):
            result["errors"].append(f"ds discharge {aid}: {r.get('message')}"); continue
        if target == 5 and i % 2 == 0:
            r = S.call("/patient/daySurgery/follow", {"id": aid, "followType": 1, "result": 1,
                       "content": "术后 24 小时电话随访，无发热、无出血，进食及活动正常"}, token=tn)
            if not ok(r):
                result["errors"].append(f"ds follow {aid}: {r.get('message')}")
    # 取消 1 例（待评估的，由开单医生取消）
    wait = [x for x in made if x[1] == 1]
    if wait:
        S.call("/patient/daySurgery/cancel", {"id": wait[0][0], "content": "患者临时出差，改期手术"}, token=wait[0][6])


if __name__ == "__main__":
    what = sys.argv[1] if len(sys.argv) > 1 else "all"
    if what in ("all", "screen"):
        seed_screen()
    if what in ("all", "diet"):
        seed_diet()
    if what in ("all", "consult"):
        seed_consult()
    if what in ("all", "stats"):
        seed_stats()
    if what in ("all", "ds"):
        seed_day_surgery("reset" in sys.argv)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "seed_batch2_result.json"), "w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False, indent=2)