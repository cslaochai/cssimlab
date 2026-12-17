# -*- coding: utf-8 -*-
"""BI 医疗质量三域仿真造数（院感 / 不良事件 / 满意度）+ DRG 权重补齐。

为什么要有这个脚本：
  BI 驾驶舱的「CMI（模拟）/ 满意率 / 不良事件上报 / 院内感染」四张卡不是没做，
  是源数据停在 2026-09，近 30 日窗口全空；DRG 权重只有 437/1504 个组有值，
  后端按「缺一个组就整指标置空」的口径返回 cmi=null。本脚本按 30 天窗口把
  这三域的真实业务链路跑一遍，并把权重字典补齐。

写法约束（与仓内其他造数脚本一致）：
  1) 业务数据一律走真实接口，不直塞业务表；操作人是该业务对应的岗位：
       院感报卡/核实 → 公卫医师（毛晨文）
       不良事件上报/处理/整改/结案 → 各病区护士长
       满意度发放/答卷回收 → 客服专员（张敏晴）
  2) 只对三类「派生时间戳」做一次 SQL 回写：不良事件的 report_time、
     满意度答卷的 fill_time 与发放单 push_time。接口只能落 now()，
     不回写的话 30 天窗口里会出现一根全挤在今天的柱子。
  3) DRG 权重是字典铺底（官方包只下发目录，权重由统筹区下发），走 SQL 更新。

用法：
  python seed_quality.py --dry-run          # 只算方案，不写
  python seed_quality.py --survey 120 --adverse 34 --infection 24
"""

import argparse
import datetime as dt
import json
import os
import random
import sys
import zlib

import pymysql

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "ward-discharge"))
sys.path.insert(0, os.path.join(HERE, "..", "edge-data-seeder"))
import his_env  # noqa: E402
import sessions  # noqa: E402

DB = dict(his_env.DB, cursorclass=pymysql.cursors.DictCursor)
API = his_env.API_BASE
TODAY = dt.date.today()
NOW = dt.datetime.now().replace(microsecond=0)
WINDOW_DAYS = 30

random.seed(20261216)


# ── 基础 ────────────────────────────────────────────────
def db():
    return pymysql.connect(**DB)


def q(sql, args=None):
    con = db()
    try:
        with con.cursor() as cur:
            cur.execute(sql, args)
            return cur.fetchall()
    finally:
        con.close()


def x(sql, args=None, many=False):
    con = db()
    try:
        with con.cursor() as cur:
            if many:
                cur.executemany(sql, args)
            else:
                cur.execute(sql, args)
            n = cur.rowcount
        con.commit()
        return n
    finally:
        con.close()


def call(path, body=None, token=None, method=None):
    return sessions.call(path, body, token, method)


def ok(resp, what):
    if resp.get("code") != 200:
        raise RuntimeError(f"{what} 失败：{resp.get('msg') or resp.get('message') or resp}")
    return resp.get("data")


def token_of(username, role_code=None, dept_id=None):
    return sessions.session(username, role_code, dept_id)


def day(offset):
    """距今 offset 天前的日期（offset=0 为今天）。"""
    return TODAY - dt.timedelta(days=offset)


def dt_at(d, h, m=0):
    return dt.datetime(d.year, d.month, d.day, h, m, 0)


# ── 1. DRG 权重补齐 ─────────────────────────────────────
def seed_drg_weights(dry=False):
    rows = q("""SELECT id, drg_code, drg_name, mdc_code, adrg_code FROM biz_drg_group
                WHERE del_flag = 0 AND weight IS NULL""")
    if not rows:
        print("· DRG 权重：无缺失，跳过")
        return 0
    plan = []
    for r in rows:
        # 确定性伪随机：同一 drg_code 每次跑出的权重一致，重跑不会漂
        h = zlib.crc32((r["drg_code"] or "").encode()) % 195
        w = round(0.55 + h / 100.0, 4)          # 0.55 ~ 2.49，均值 ≈1.52
        # 移植/心脏手术这类高资源组给到 3~6，避免整表权重扁得像一张工资表
        name = r["drg_name"] or ""
        if any(k in name for k in ("移植", "体外循环", "主动脉", "机器人")):
            w = round(3.2 + (h % 120) / 40.0, 4)
        plan.append((w, r["id"]))
    if not dry:
        x("UPDATE biz_drg_group SET weight = %s WHERE id = %s", plan, many=True)
    print(f"· DRG 权重：补齐 {len(plan)} 个组（均值 "
          f"{sum(p[0] for p in plan) / len(plan):.2f}）")
    return len(plan)


# ── 2. 院感病例 ─────────────────────────────────────────
SITES = {
    "1": ("院内获得性肺炎", ["鲍曼不动杆菌", "肺炎克雷伯菌", "铜绿假单胞菌"], "痰培养"),
    "2": ("导管相关尿路感染", ["大肠埃希菌", "屎肠球菌", "白色念珠菌"], "尿培养"),
    "4": ("手术切口感染", ["金黄色葡萄球菌", "表皮葡萄球菌"], "切口分泌物培养"),
    "5": ("导管相关血流感染", ["表皮葡萄球菌", "肺炎克雷伯菌"], "血培养"),
    "6": ("皮肤软组织感染", ["金黄色葡萄球菌"], "分泌物培养"),
    "7": ("腹腔感染", ["大肠埃希菌", "脆弱拟杆菌"], "腹腔引流液培养"),
}


def pick_admissions(depts, per_dept, min_los=4):
    """挑近 30 日出院或在院、住院天数足够的病例，按科室均分。"""
    rows = q("""SELECT a.admission_id, a.patient_id, p.patient_name, a.dept_id, d.dept_name,
                       a.admit_time, a.discharge_time
                FROM biz_admission a
                JOIN biz_patient p ON p.id = a.patient_id AND p.del_flag = 0
                JOIN sys_department d ON d.id = a.dept_id
                WHERE a.del_flag = 0 AND a.dept_id IN %s
                  AND (a.discharge_time IS NULL
                       OR a.discharge_time >= DATE_SUB(CURDATE(), INTERVAL 30 DAY))
                  AND DATEDIFF(IFNULL(a.discharge_time, NOW()), a.admit_time) >= %s
                ORDER BY a.admit_time DESC""", (tuple(depts), min_los))
    by_dept = {}
    for r in rows:
        by_dept.setdefault(r["dept_id"], []).append(r)
    picked = []
    for dep in depts:
        pool = by_dept.get(dep, [])
        random.shuffle(pool)
        picked.extend(pool[:per_dept])
    return picked


def seed_infection(count=24, dry=False):
    # 院感高发科室：呼吸/ICU/神内/普外/骨科/泌尿/血液/肿瘤
    depts = [19580003, 19580013, 19580006, 19580024, 19580014, 19580027, 19580009, 19580059]
    dept_rows = {r["id"]: r["dept_name"] for r in q(
        "SELECT id, dept_name FROM sys_department WHERE del_flag = 0 AND id IN %s", (tuple(depts),))}
    depts = [d for d in depts if d in dept_rows]
    admissions = pick_admissions(depts, per_dept=4)
    if len(admissions) < count:
        raise RuntimeError(f"可用住院病例不足：{len(admissions)} < {count}")

    tok = token_of("yinshan")   # 预防保健科公卫医师，院感报卡/核实岗位
    plan = []
    site_pool = (["1"] * 8 + ["2"] * 5 + ["4"] * 3 + ["5"] * 3 + ["6"] * 2 + ["7"] * 2 + ["9"])
    for i, adm in enumerate(admissions[:count]):
        site = site_pool[i % len(site_pool)]
        diag, pathogens, specimen = SITES.get(site, ("其他部位感染", ["未检出"], "—"))
        # 感染日：入院后 2 天起，出院前一天止，落在近 28 天内
        admit_d = adm["admit_time"].date()
        last_d = (adm["discharge_time"].date() if adm["discharge_time"] else TODAY)
        lo = max(admit_d + dt.timedelta(days=2), day(28))
        hi = min(last_d, TODAY)
        if lo > hi:
            lo = admit_d
        infect_d = lo + dt.timedelta(days=random.randint(0, max(0, (hi - lo).days)))
        plan.append(dict(adm=adm, site=site, diag=diag,
                         pathogen=random.choice(pathogens), specimen=specimen,
                         infect_date=infect_d, case_source=2,
                         leak=1 if i % 9 == 0 else 0))
    # 四态覆盖：18 确认、2 排除、4 待核实
    for idx, p in enumerate(plan):
        p["audit"] = 2 if idx < count - 6 else (3 if idx < count - 4 else None)

    if dry:
        for p in plan[:3]:
            print("   ", p["adm"]["patient_name"], p["adm"]["dept_name"], p["diag"], p["infect_date"])
        print(f"· 院感：计划 {len(plan)} 例")
        return []

    made = []
    for p in plan:
        body = dict(patientId=p["adm"]["patient_id"], visitType=2, inpId=p["adm"]["admission_id"],
                    caseSource=p["case_source"], infectionSite=p["site"], infectionDiag=p["diag"],
                    pathogen=p["pathogen"], specimen=p["specimen"],
                    infectDate=p["infect_date"].strftime("%Y-%m-%d"),
                    leakFlag=p["leak"],
                    remark="仿真造数：按住院病程回溯报卡")
        row = ok(call("/emr/infection/case/upsert", body, tok), "院感报卡")
        if p["audit"]:
            ok(call("/emr/infection/case/audit",
                    {"id": row["id"], "auditResult": p["audit"],
                     "auditRemark": "感控办核实：符合院内感染诊断标准" if p["audit"] == 2
                     else "感控办核实：为入院时已存在的社区感染，排除"},
                    tok), "院感核实")
        made.append({"id": row["id"], "caseNo": row["caseNo"], "dept": p["adm"]["dept_name"],
                     "patient": p["adm"]["patient_name"], "diag": p["diag"],
                     "infectDate": p["infect_date"].isoformat(), "audit": p["audit"]})
    print(f"· 院感：新增 {len(made)} 例（确认 {sum(1 for m in made if m['audit'] == 2)} / "
          f"排除 {sum(1 for m in made if m['audit'] == 3)} / 待核实 "
          f"{sum(1 for m in made if m['audit'] is None)}）")
    return made


# ── 3. 不良事件 ─────────────────────────────────────────
AE_TEMPLATES = {
    1: ("静脉输注头孢曲松后出现全身皮疹", "输注 10 分钟后患者诉皮肤瘙痒，躯干见散在红色斑丘疹，立即停药并予地塞米松 5mg 静推，30 分钟后皮疹消退。"),
    2: ("住院患者夜间如厕时跌倒在床旁", "22:40 患者自行下床如厕，地面湿滑致滑倒，左髋部着地。查体无畸形，急查骨盆 DR 未见骨折，予冰敷并加强陪护宣教。"),
    3: ("住院患者骶尾部发生Ⅱ期压力性损伤", "责任护士翻身时发现骶尾部 3×2cm 皮肤破损、水疱形成，Braden 评分 12 分。已启用减压床垫并每 2 小时翻身。"),
    4: ("拔针时针刺伤（暴露源 HBV 阳性）", "处置输液毕拔针时被针头刺伤右手食指，立即挤血冲洗并消毒。暴露源 HBsAg 阳性，已上报院感科并启动暴露后预防。"),
    5: ("术后切口渗血，行二次缝合", "术后第 1 天切口敷料渗血浸透，拆除部分缝线探查见皮下活动性出血点，予电凝止血后重新缝合。"),
    6: ("静脉输液外渗致局部肿胀", "输注去甲肾上腺素时外周静脉外渗，手背肿胀约 4×5cm，立即停止输液、局部封闭并抬高患肢，24 小时后肿胀消退。"),
    7: ("留置尿管非计划拔管", "患者夜间烦躁，自行拔除留置尿管，尿道口少量渗血。已重新评估并更换为双腔气囊尿管，加强约束与宣教。"),
    8: ("留置中心静脉导管相关血流感染", "患者置管第 9 天出现寒战高热 39.2℃，血培养双侧均为表皮葡萄球菌，拔除导管并予万古霉素治疗。"),
    9: ("输液泵报警未及时处理导致输注中断", "输液泵阻塞报警持续 25 分钟无人处置，化疗药输注中断，重新评估后更换通路继续输注，未影响疗效。"),
    10: ("医嘱系统短时无法保存，医嘱延迟下达", "上午 9:10-9:35 医嘱保存接口超时，3 条临时医嘱延迟下达，已电话通知信息科并手工补记。"),
    11: ("患者腕带打印模糊，身份核对受阻", "入院当日腕带条码打印不清，扫码两次失败，改用双人核对姓名+住院号完成身份确认，已更换腕带。"),
}
AE_LEVELS = {1: [3, 3, 2], 2: [2, 2, 3], 3: [2, 3, 3], 4: [3, 4], 5: [2, 3],
             6: [3, 3], 7: [2, 3], 8: [2, 2], 9: [3, 4], 10: [3, 4], 11: [4, 4]}


def seed_adverse(count=34, dry=False):
    nurses = q("""SELECT u.user_name, u.real_name, e.dept_id, d.dept_name
                  FROM sys_employee_post ep
                  JOIN sys_role r ON r.id = ep.role_id AND r.role_code = '10021'
                  JOIN sys_employee e ON e.id = ep.employee_id AND e.del_flag = 0
                  JOIN sys_user u ON u.emp_id = e.id AND u.del_flag = 0
                  JOIN sys_department d ON d.id = ep.dept_id AND d.del_flag = 0
                  WHERE ep.is_primary = 1 AND d.dept_name IN
                    ('呼吸内科','消化内科','心血管内科','神经内科','内分泌科','肾内科',
                     '血液内科','风湿免疫科','老年病科','全科医学科')
                  ORDER BY ep.dept_id""")
    if not nurses:
        raise RuntimeError("没有可用护士长岗位")
    per = max(1, count // len(nurses))
    plan = []
    types = [2, 3, 4, 6, 7, 1, 5, 8, 9, 11, 10, 3, 2, 6, 7]
    for i in range(count):
        n = nurses[i % len(nurses)]
        k = i // len(nurses)
        t = types[i % len(types)]
        title, desc = AE_TEMPLATES[t]
        lvl = AE_LEVELS[t][k % len(AE_LEVELS[t])]
        occur_d = day(random.randint(1, 28))
        occur_t = random.choice([8, 9, 10, 14, 15, 16, 20, 22])
        plan.append(dict(nurse=n, type=t, title=title, desc=desc, level=lvl,
                         occur=dt_at(occur_d, occur_t, random.choice([0, 15, 30, 45])),
                         dept=n["dept_id"], patient=None))
    plan = plan[:count]
    # 状态覆盖：1 待处理 / 2 处理中 / 3 已整改 / 4 已结案
    for i, p in enumerate(plan):
        p["status"] = 1 if i % 8 == 7 else (2 if i % 8 in (5, 6) else (3 if i % 8 in (3, 4) else 4))

    if dry:
        for p in plan[:4]:
            print("   ", p["nurse"]["dept_name"], p["title"], p["level"], p["occur"])
        print(f"· 不良事件：计划 {len(plan)} 起")
        return []

    made = []
    tokens = {}
    for p in plan:
        n = p["nurse"]
        key = (n["user_name"], n["dept_id"])
        if key not in tokens:
            tokens[key] = token_of(n["user_name"], "10021", n["dept_id"])
        tk = tokens[key]
        # 就近找一位本科室在院患者挂上，找不到就报无关联患者的隐患事件
        if p["patient"] is None:
            rows = q("""SELECT a.patient_id, p.patient_name FROM biz_admission a
                        JOIN biz_patient p ON p.id = a.patient_id
                        WHERE a.del_flag = 0 AND a.dept_id = %s AND a.discharge_time IS NULL
                        ORDER BY a.admit_time DESC LIMIT 3""", (p["dept"],))
            if rows:
                pick = random.choice(rows)
                p["patient"] = pick
        body = dict(eventType=p["type"], eventLevel=p["level"], occurDeptId=p["dept"],
                    occurTime=p["occur"].strftime("%Y-%m-%d %H:%M:%S"),
                    title=p["title"], description=p["desc"], acquiredFlag=1,
                    immediateAction="已按科室应急处置流程处理并上报质控科")
        if p["patient"]:
            body["patientId"] = p["patient"]["patient_id"]
            body["patientName"] = p["patient"]["patient_name"]
        row = ok(call("/emr/adverseEvent/upsert", body, tk), "不良事件上报")
        eid = row["id"]
        if p["status"] >= 2:
            ok(call("/emr/adverseEvent/handle",
                    {"id": eid, "remark": "科室已完成现场处置，责任护士与主管医生复盘"}, tk), "不良事件处理")
        if p["status"] >= 3:
            ok(call("/emr/adverseEvent/rectify",
                    {"id": eid, "remark": "修订科室交接班核查项，纳入当月护理质控复查"}, tk), "不良事件整改")
        if p["status"] >= 4:
            ok(call("/emr/adverseEvent/close",
                    {"id": eid, "remark": "质控科复核整改到位，准予结案"}, tk), "不良事件结案")
        made.append({"id": eid, "eventNo": row.get("eventNo"), "dept": n["dept_name"],
                     "title": p["title"], "level": p["level"], "status": p["status"],
                     "occurTime": body["occurTime"]})
    print(f"· 不良事件：新增 {len(made)} 起（待处理 "
          f"{sum(1 for m in made if m['status'] == 1)} / 处理中 "
          f"{sum(1 for m in made if m['status'] == 2)} / 已整改 "
          f"{sum(1 for m in made if m['status'] == 3)} / 已结案 "
          f"{sum(1 for m in made if m['status'] == 4)}）")
    return made


# ── 4. 满意度答卷 ───────────────────────────────────────
TEMPLATE_ID = 895000000000000901
ITEMS = {  # 题目 ID -> 满分
    895000000000000911: 5, 895000000000000912: 5, 895000000000000913: 5,
    895000000000000914: 5, 895000000000000915: 5, 895000000000000916: 5,
    895000000000000917: 10,
}
COMMENTS = [
    "医生讲解很清楚，护士也很耐心", "住院环境干净，就是等电梯有点久",
    "费用清单看得明白，没有乱收费", "希望夜间查房轻一点，影响休息",
    "整体满意，出院手续再快些更好", "", "", "主治医生很负责，感谢",
    "饭菜口味一般", "住院流程顺畅，导医帮了不少忙",
]


def seed_survey(count=120, dry=False):
    tasks = q("""SELECT t.id, t.patient_id, t.patient_name, t.dept_id, d.dept_name, t.followup_time
                 FROM biz_followup_task t
                 LEFT JOIN sys_department d ON d.id = t.dept_id
                 WHERE t.del_flag = 0 AND t.followup_status = 1 AND t.dept_id IS NOT NULL
                   AND d.dept_name IS NOT NULL AND d.dept_name NOT LIKE '%%演示%%'
                   AND NOT EXISTS (SELECT 1 FROM biz_survey_dispatch s
                                   WHERE s.source_type = 1 AND s.source_id = t.id AND s.del_flag = 0)
                 ORDER BY t.id DESC LIMIT %s""", (count,))
    if len(tasks) < count:
        raise RuntimeError(f"可用随访任务不足：{len(tasks)} < {count}")

    plan = []
    for i, t in enumerate(tasks):
        kind = "low" if i % 20 == 9 else ("mid" if i % 20 in (4, 15) else "high")
        if kind == "high":
            scores = [5, 5, 5, 4, 5, 5]
            nps = random.choice([9, 10, 10])
        elif kind == "mid":
            scores = [4, 4, 5, 4, 4, 4]
            nps = 8
        else:
            scores = [3, 3, 4, 3, 3, 3]
            nps = random.choice([5, 6])
        fill_d = day(random.randint(0, 28))
        plan.append(dict(task=t, kind=kind, scores=scores, nps=nps,
                         fill=dt_at(fill_d, random.choice([9, 10, 11, 15, 16, 17]),
                                    random.choice([5, 12, 25, 38, 47]))))

    if dry:
        for p in plan[:3]:
            print("   ", p["task"]["patient_name"], p["task"]["dept_name"], p["kind"], p["scores"])
        print(f"· 满意度：计划 {len(plan)} 份")
        return []

    tok = token_of("zhangminqing")
    made = []
    for p in plan:
        d = ok(call("/survey/dispatch/issue",
                    {"followupTaskId": p["task"]["id"], "channel": 1, "expireDays": 14}, tok), "问卷发放")
        items = []
        for idx, item_id in enumerate(list(ITEMS.keys())[:6]):
            items.append({"itemId": item_id, "score": p["scores"][idx]})
        items.append({"itemId": 895000000000000917, "score": p["nps"]})
        comment = random.choice(COMMENTS)
        if comment:
            items.append({"itemId": 895000000000000918, "textValue": comment})
        body = {"dispatchId": d["id"], "fillSource": 2, "anonymousFlag": 0,
                "commentText": comment, "items": items}
        a = ok(call("/survey/answer/submit", body, tok), "答卷回收")
        made.append({"answerId": a["id"], "dispatchId": d["id"],
                     "patient": p["task"]["patient_name"], "dept": p["task"]["dept_name"],
                     "avg": a.get("avgScore"), "score100": a.get("score100"),
                     "fill": p["fill"], "kind": p["kind"]})
    print(f"· 满意度：新增 {len(made)} 份（≥4 分 {sum(1 for m in made if m['kind'] != 'low')} / "
          f"低分 {sum(1 for m in made if m['kind'] == 'low')}）")
    return made


# ── 5. 派生时间戳回写（仅新造数据） ─────────────────────
def spread_timestamps(adverse, survey):
    if adverse:
        rows = []
        for m in adverse:
            occur = dt.datetime.strptime(m["occurTime"], "%Y-%m-%d %H:%M:%S")
            report = min(occur + dt.timedelta(hours=random.randint(1, 20)), NOW)
            rows.append((report, occur, m["id"]))
        x("UPDATE biz_adverse_event SET report_time=%s, occur_time=%s WHERE id=%s", rows, many=True)
        print(f"· 回写：{len(rows)} 条不良事件 report_time 落到发生当日")
    if survey:
        ans, dsp = [], []
        for m in survey:
            f = m["fill"]
            push = f - dt.timedelta(hours=random.randint(3, 30))
            ans.append((f, f, m["answerId"]))
            dsp.append((push, push - dt.timedelta(hours=2), m["dispatchId"]))
        x("UPDATE biz_survey_answer SET fill_time=%s, create_time=%s WHERE id=%s", ans, many=True)
        x("UPDATE biz_survey_dispatch SET push_time=%s, create_time=%s WHERE id=%s", dsp, many=True)
        print(f"· 回写：{len(ans)} 份答卷 fill_time 与发放单 push_time 铺到近 30 日")


def verify():
    tok = sessions.login("admin")
    d = ok(call("/report/bi/nationalMetrics", token=tok), "BI 国考指标")
    keys = ["cmi", "cmiSampleCount", "cmiGroupedCount", "satisfiedRatio", "avgScore",
            "surveyCount", "adverseEventCount", "infectionCount"]
    print("· BI 复核：" + "  ".join(f"{k}={d.get(k)}" for k in keys))
    return {k: d.get(k) for k in keys}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--survey", type=int, default=120)
    ap.add_argument("--adverse", type=int, default=34)
    ap.add_argument("--infection", type=int, default=24)
    ap.add_argument("--only", default="", help="只跑某几段：weight,infection,adverse,survey（逗号分隔）")
    a = ap.parse_args()
    only = set(s.strip() for s in a.only.split(",") if s.strip())

    print(f"目标环境 {API} · 窗口 {day(WINDOW_DAYS)} ~ {TODAY}")
    n_w = 0
    inf, ae, sv = [], [], []
    if not only or "weight" in only:
        n_w = seed_drg_weights(a.dry_run)
    if not only or "infection" in only:
        inf = seed_infection(a.infection, a.dry_run)
    if not only or "adverse" in only:
        ae = seed_adverse(a.adverse, a.dry_run)
    if not only or "survey" in only:
        sv = seed_survey(a.survey, a.dry_run)
    if a.dry_run:
        return
    spread_timestamps(ae, sv)
    result = dict(runAt=NOW.isoformat(), drgWeights=n_w, infection=inf, adverse=ae, survey=sv)
    out = os.path.join(HERE, "last_run.json")
    with open(out, "w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False, indent=1, default=str)
    print("· 明细已写入", out)
    verify()


if __name__ == "__main__":
    main()
