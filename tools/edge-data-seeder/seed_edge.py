# -*- coding: utf-8 -*-
"""HIS 边缘业务造数（第一批）：会诊 / 转科 / 请假离院 / 危重通知 / 出院带药。

走真实登录 + 真实接口，用各科室医生/护士身份写入，数据落在今天。
"""
import json, os, random, sys
from datetime import datetime, timedelta
import pymysql
import sessions
from sessions import call
from make_signature import png_signature

W = os.path.dirname(os.path.abspath(__file__))
random.seed(20261213)
NOW = datetime.now()
TODAY = NOW.strftime("%Y-%m-%d")
SIG_FILE = os.path.join(W, "signature.txt")
if not os.path.exists(SIG_FILE):
    open(SIG_FILE, "w").write(png_signature())
SIG = open(SIG_FILE).read().strip()
PIN = os.environ.get("HIS_SIGN_PIN", "246813")   # 全库统一签名 PIN，与 ward-discharge/his_env.py 同源

DB = dict(host=os.environ.get("CS_SIM_DB_HOST", "192.168.88.132"),
          port=int(os.environ.get("CS_SIM_DB_PORT", "3306")),
          user=os.environ.get("CS_SIM_DB_USER", "xz_feng"),
          password=os.environ.get("CS_SIM_DB_PASSWORD", "Feng123456!"),
          database=os.environ.get("CS_SIM_DB_NAME", "hn_biz_his"),
          charset="utf8mb4", cursorclass=pymysql.cursors.DictCursor)

# 科室 -> 医生 / 护士（医生均有有效签名证书）
DEPTS = {
    19580003: dict(name="呼吸内科", doctor="shenchunguo", nurse="shangjie"),
    19580004: dict(name="消化内科", doctor="wenyuhai", nurse="jiangjingjing"),
    19580005: dict(name="心血管内科", doctor="wangyong", nurse="yudong"),
    19580006: dict(name="神经内科", doctor="fanfu", nurse="jinyingwei"),
    19580007: dict(name="内分泌科", doctor="yangzhangxiang", nurse="luojingyu"),
    19580008: dict(name="肾内科", doctor="maodanxue", nurse="shenxiaomei"),
    19580009: dict(name="血液内科", doctor="suyuan", nurse="dongpingyu"),
    19580011: dict(name="老年病科", doctor="haoyingqian", nurse="yuyanting"),
    19580013: dict(name="普通外科", doctor="xiaoweicai", nurse="kanghua"),
    19580014: dict(name="骨科", doctor="dujinrong", nurse="yaorui"),
    19580015: dict(name="神经外科", doctor="songruiyi", nurse="shenhuidan"),
    19580016: dict(name="心胸外科", doctor="liaoyucheng", nurse="xuruiyang"),
    19580086: dict(name="全科医学科", doctor="fengyurong", nurse="hehongying"),
}
ICU = 19580050
NUTRITION = 19580093

CONSULT_REASON = {
    19580003: "反复咳嗽咳痰伴发热，抗感染治疗效果不佳，请呼吸内科协助诊治",
    19580004: "反复上腹痛伴反酸嗳气，胃镜提示胃溃疡，请消化内科会诊",
    19580005: "胸闷心悸反复发作，心电图提示 ST-T 改变，请心血管内科会诊",
    19580006: "突发头晕伴右侧肢体乏力，请神经内科会诊评估",
    19580007: "血糖控制不佳，反复低血糖，请内分泌科会诊调整方案",
    19580008: "血肌酐进行性升高，少尿，请肾内科会诊",
    19580009: "血常规三系减少，请血液内科会诊",
    19580011: "高龄患者多病共存，用药复杂，请老年病科会诊",
    19580013: "腹痛伴恶心呕吐，腹部压痛明显，请普通外科会诊排除急腹症",
    19580014: "腰背部疼痛伴活动受限，请骨科会诊评估",
    19580015: "头痛伴喷射性呕吐，请神经外科会诊",
    19580016: "胸闷气促，心脏彩超提示瓣膜病变，请心胸外科会诊",
    19580086: "多处不适、诊断不明，请全科医学科会诊协助评估",
    19580050: "病情突然加重，意识障碍，请 ICU 会诊评估转入",
    19580093: "进食差两周、体重下降 4kg，请营养科评估营养风险并制定营养支持方案",
}
CONSULT_CONCLUSION = {
    19580003: "考虑肺部感染，建议完善胸部 CT，调整为头孢哌酮舒巴坦抗感染，加强化痰与氧疗。",
    19580004: "考虑胃溃疡活动期，建议规范 PPI 治疗 8 周，完善幽门螺杆菌检测。",
    19580005: "考虑冠心病不稳定型心绞痛，建议查心肌酶谱、动态心电图，加用硝酸酯类药物。",
    19580006: "考虑急性脑梗死，建议急诊头颅 MRI，启动抗血小板及他汀治疗。",
    19580007: "考虑 2 型糖尿病血糖控制不佳，建议调整胰岛素方案，加强血糖监测。",
    19580008: "考虑急性肾损伤，建议停用肾毒性药物，补液并监测尿量及肾功能。",
    19580009: "考虑再生障碍性贫血可能，建议骨髓穿刺活检明确诊断。",
    19580011: "老年综合征，建议综合评估跌倒、营养及多重用药风险，调整用药。",
    19580013: "腹膜炎体征明显，建议急诊腹部 CT，必要时剖腹探查。",
    19580014: "考虑腰椎间盘突出，建议腰椎 MRI，卧床休息、镇痛对症处理。",
    19580015: "考虑颅内占位伴颅内压增高，建议头颅增强 MRI，脱水降颅压。",
    19580016: "考虑心脏瓣膜病，建议完善经食道超声，评估手术指征。",
    19580086: "暂无明确专科定位，建议完善基础检查，动态观察。",
    19580050: "病情危重，建议转 ICU 监护治疗。",
    19580093: "NRS2002 评分 4 分，存在营养风险，建议肠内营养联合口服营养补充。",
}
TRANSFER_REASON = {
    19580003: "肺部感染加重伴呼吸衰竭，需呼吸内科进一步诊治",
    19580004: "消化道出血，需消化内科内镜下止血",
    19580005: "反复胸痛、心律失常，需心血管内科专科治疗",
    19580006: "急性脑卒中，需神经内科溶栓评估",
    19580007: "血糖波动大，需内分泌科调整治疗",
    19580008: "肾功能衰竭，需肾内科透析治疗",
    19580009: "全血细胞减少，需血液内科进一步检查",
    19580011: "高龄多病共存，需老年病科综合治疗",
    19580013: "腹痛加重伴腹膜炎体征，需普通外科手术评估",
    19580014: "外伤后骨折，需骨科手术复位固定",
    19580015: "颅内占位，需神经外科手术治疗",
    19580016: "心脏瓣膜病变，需心胸外科手术评估",
    19580086: "诊断不明，需全科医学科综合评估",
}

stats = {"ok": 0, "fail": 0, "fail_detail": []}


def ok(module, msg=""):
    stats["ok"] += 1
    print(f"  [OK] {module} {msg}")


def fail(module, msg):
    stats["fail"] += 1
    stats["fail_detail"].append(f"{module}: {msg}")
    print(f"  [FAIL] {module} {msg}")


def db():
    return pymysql.connect(**DB)


def load_dept_admissions(dept_id):
    token = sessions.session(DEPTS[dept_id]["doctor"], "10013", dept_id)
    r = call(f"/patient/inpatient/listPage?pageNum=1&pageSize=200&admitStatus=1&deptId={dept_id}", None, token)
    if r.get("code") != 200:
        raise RuntimeError(f"加载 {dept_id} 在院患者失败: {r.get('message')}")
    return r["data"]["records"]


class Pool:
    def __init__(self):
        self.data = {d: load_dept_admissions(d) for d in DEPTS}
        self.used = set()

    def take(self, dept_id):
        for row in self.data[dept_id]:
            if row["admissionId"] not in self.used:
                self.used.add(row["admissionId"])
                return row
        raise RuntimeError(f"科室 {dept_id} 在院患者不足")

    def peek(self, dept_id):
        for row in self.data[dept_id]:
            if row["admissionId"] not in self.used:
                return row
        return None

    def take_old(self, dept_id, hours=12):
        """只取入院超过 N 小时的患者，用于需要补登过去时间的场景。"""
        cutoff = NOW - timedelta(hours=hours)
        for row in self.data[dept_id]:
            if row["admissionId"] in self.used:
                continue
            try:
                at = datetime.strptime(row["admitTime"], "%Y-%m-%d %H:%M:%S")
            except Exception:
                continue
            if at <= cutoff:
                self.used.add(row["admissionId"])
                return row
        raise RuntimeError(f"科室 {dept_id} 没有入院超过 {hours} 小时的在院患者")


def consult_id_by_no(no):
    with db() as conn, conn.cursor() as cur:
        cur.execute("select consultation_id from biz_consultation where consultation_no=%s", (no,))
        r = cur.fetchone()
        return r["consultation_id"] if r else None


def make_consult(module, src_dept, target_dept, status, pool, category=1, urgent=0, remark=""):
    """status: pending / accepted / finished / cancelled"""
    doc = sessions.session(DEPTS[src_dept]["doctor"], "10013", src_dept)
    ad = pool.take(src_dept)
    body = dict(admissionId=int(ad["admissionId"]), toDeptId=target_dept, consultType=2,
                consultCategory=category, isUrgent=urgent,
                reason=CONSULT_REASON[target_dept], remark=remark)
    r = call("/patient/inpatient/consultation/save", body, doc)
    if r.get("code") != 200:
        fail(module, f"save {ad['patientName']} -> {r.get('message')}")
        return
    cid = consult_id_by_no(r["data"])
    if not cid:
        fail(module, f"查不到会诊单 {r['data']}")
        return
    if status == "cancelled":
        rc = call("/patient/inpatient/consultation/cancel", {"consultationId": int(cid), "cancelReason": "患者病情变化，暂不需要会诊"}, doc)
        ok(module, f"{ad['patientName']} 已取消") if rc.get("code") == 200 else fail(module, rc.get("message"))
        return
    if status in ("accepted", "finished"):
        if target_dept == NUTRITION:
            fail(module, "营养科无医生账号，无法应答")
            return
        tdoc = sessions.session("yuanfengzhi" if target_dept == ICU else DEPTS[target_dept]["doctor"], "10013", target_dept)
        ra = call("/patient/inpatient/consultation/accept", {"consultationId": int(cid), "remark": "已阅病历，同意会诊"}, tdoc)
        if ra.get("code") != 200:
            fail(module, f"accept {ra.get('message')}")
            return
        if status == "finished":
            rf = call("/patient/inpatient/consultation/finish", {"consultationId": int(cid), "conclusion": CONSULT_CONCLUSION[target_dept]}, tdoc)
            if rf.get("code") != 200:
                fail(module, f"finish {rf.get('message')}")
                return
    ok(module, f"{ad['patientName']} {src_dept}->{target_dept} {status}")


def seed_consultations(pool):
    print("== 会诊管理 ==")
    srcs = list(DEPTS)
    plan = []
    # 12 待应答（其中 3 条营养会诊、2 条急会诊）
    for i in range(12):
        s = srcs[i % len(srcs)]
        t = NUTRITION if i < 3 else srcs[(i + 2) % len(srcs)]
        plan.append((s, t, "pending", 2 if i < 3 else 1, 1 if i in (4, 9) else 0))
    # 10 已应答
    for i in range(10):
        s = srcs[i % len(srcs)]
        t = srcs[(i + 3) % len(srcs)]
        plan.append((s, t, "accepted", 1, 0))
    # 12 已完成
    for i in range(12):
        s = srcs[i % len(srcs)]
        t = srcs[(i + 1) % len(srcs)]
        plan.append((s, t, "finished", 1, 0))
    # 2 已取消
    for i in range(2):
        s = srcs[i]
        t = srcs[(i + 2) % len(srcs)]
        plan.append((s, t, "cancelled", 1, 0))
    for s, t, st, cat, urg in plan:
        try:
            make_consult("会诊", s, t, st, pool, cat, urg)
        except Exception as e:
            fail("会诊", str(e))


def free_bed(dept_id, used_beds):
    with db() as conn, conn.cursor() as cur:
        cur.execute("""select bed_id, bed_no, ward_id from sys_bed
                       where dept_id=%s and bed_status=1 and del_flag=0 order by bed_id""", (dept_id,))
        for b in cur.fetchall():
            if b["bed_id"] not in used_beds:
                used_beds.add(b["bed_id"])
                return b
    return None


def make_transfer(module, src_dept, target_dept, accepted, pool, used_beds):
    doc = sessions.session(DEPTS[src_dept]["doctor"], "10013", src_dept)
    ad = pool.take(src_dept)
    bed = free_bed(target_dept, used_beds)
    if not bed:
        fail(module, f"{DEPTS[target_dept]['name']} 无空闲床位")
        return
    body = dict(admissionId=int(ad["admissionId"]), toDeptId=target_dept, toWardId=int(bed["ward_id"]),
                toBedId=int(bed["bed_id"]), transferType=1, transferReason=TRANSFER_REASON[target_dept])
    r = call("/patient/inpatient/transferRecord/save", body, doc)
    if r.get("code") != 200:
        fail(module, f"save {ad['patientName']} {r.get('message')}")
        return
    if accepted:
        lst = call(f"/patient/inpatient/transferRecord/listPage?pageNum=1&pageSize=5&admissionId={ad['admissionId']}", None, doc)
        rec = (lst.get("data") or {}).get("records") or []
        if not rec:
            fail(module, "转科单查询不到")
            return
        tid = int(rec[0]["id"])
        tdoc = sessions.session(DEPTS[target_dept]["doctor"], "10013", target_dept)
        ra = call("/patient/inpatient/transferRecord/accept", {"transferId": tid, "remark": "已备床，同意接收"}, tdoc)
        if ra.get("code") != 200:
            fail(module, f"accept {ra.get('message')}")
            return
    ok(module, f"{ad['patientName']} {src_dept}->{target_dept} {'已接收' if accepted else '待接收'}")


def seed_transfers(pool):
    print("== 转科管理 ==")
    srcs = list(DEPTS)
    used_beds = set()
    for i in range(6):
        s = srcs[i % len(srcs)]
        t = srcs[(i + 2) % len(srcs)]
        try:
            make_transfer("转科", s, t, False, pool, used_beds)
        except Exception as e:
            fail("转科", str(e))
    for i in range(6):
        s = srcs[(i + 1) % len(srcs)]
        t = srcs[(i + 4) % len(srcs)]
        try:
            make_transfer("转科", s, t, True, pool, used_beds)
        except Exception as e:
            fail("转科", str(e))


LEAVE_REASONS = [
    ("家中老人无人照料，需回家安排", "长沙市岳麓区家中"),
    ("孩子学校临时有事，需家长到场", "长沙市雨花区学校"),
    ("回家取换洗衣物及生活用品", "长沙市开福区家中"),
    ("参加家属重要事务，当日往返", "长沙市天心区"),
    ("居所水管维修，需本人回去处理", "长沙市望城区家中"),
    ("陪同家属办理医保手续", "长沙市芙蓉区医保中心"),
]
COMPANIONS = [("张建国", 1, "13873120011"), ("李秀兰", 2, "13873120012"), ("王芳", 2, "13873120013"),
              ("刘志强", 1, "13873120014"), ("陈美华", 2, "13873120015"), ("赵国庆", 1, "13873120016")]


def make_leave(module, dept, status, pool):
    doc = sessions.session(DEPTS[dept]["doctor"], "10013", dept)
    ad = pool.take_old(dept, 12) if status in ("left", "returned") else pool.take(dept)
    reason, dest = random.choice(LEAVE_REASONS)
    cname, crel, cphone = random.choice(COMPANIONS)
    if status == "returned":
        exp_leave = NOW - timedelta(hours=5)
        exp_return = NOW - timedelta(hours=1)
    elif status == "left":
        exp_leave = NOW - timedelta(hours=2)
        exp_return = NOW + timedelta(hours=4)
    else:
        exp_leave = NOW + timedelta(hours=2)
        exp_return = NOW + timedelta(hours=6)
    body = dict(admissionId=int(ad["admissionId"]), leaveType=random.choice([1, 1, 2]), reason=reason,
                destination=dest, companionName=cname, companionRelation=crel, companionPhone=cphone,
                expectedLeaveTime=exp_leave.strftime("%Y-%m-%d %H:%M:%S"),
                expectedReturnTime=exp_return.strftime("%Y-%m-%d %H:%M:%S"), remark="")
    r = call("/patient/inpatient/leave/upsert", body, doc)
    if r.get("code") != 200:
        fail(module, f"upsert {ad['patientName']} {r.get('message')}")
        return
    lid = int(r["data"])
    if status == "pending":
        ok(module, f"{ad['patientName']} 待审批")
        return
    if status == "cancelled":
        rc = call("/patient/inpatient/leave/cancel", {"id": lid, "cancelReason": "患者决定不外出"}, doc)
        ok(module, f"{ad['patientName']} 已取消") if rc.get("code") == 200 else fail(module, rc.get("message"))
        return
    if status == "rejected":
        rr = call("/patient/inpatient/leave/approve", {"id": lid, "allow": False, "rejectReason": "患者病情不稳定，不宜离院", "pin": PIN}, doc)
        ok(module, f"{ad['patientName']} 已拒绝") if rr.get("code") == 200 else fail(module, rr.get("message"))
        return
    ra = call("/patient/inpatient/leave/approve", {"id": lid, "allow": True, "doctorAdvice": "病情稳定，同意外出，请按时返回并保持电话畅通", "pin": PIN}, doc)
    if ra.get("code") != 200:
        fail(module, f"approve {ra.get('message')}")
        return
    if status == "approved":
        ok(module, f"{ad['patientName']} 已批准")
        return
    # left / returned
    actual_leave = (NOW - timedelta(minutes=30)).strftime("%Y-%m-%d %H:%M:%S") if status == "left" else (NOW - timedelta(hours=4)).strftime("%Y-%m-%d %H:%M:%S")
    rc = call("/patient/inpatient/leave/confirmLeave", {"id": lid, "confirmName": cname, "confirmRelation": crel,
                                                       "confirmPhone": cphone, "confirmSignature": SIG,
                                                       "actualLeaveTime": actual_leave}, doc)
    if rc.get("code") != 200:
        fail(module, f"confirmLeave {rc.get('message')}")
        return
    if status == "left":
        ok(module, f"{ad['patientName']} 已离院")
        return
    rb = call("/patient/inpatient/leave/confirmBack", {"id": lid, "returnNote": "已按时返回病区，生命体征平稳"}, doc)
    ok(module, f"{ad['patientName']} 已返回") if rb.get("code") == 200 else fail(module, rb.get("message"))


def seed_leaves(pool):
    print("== 患者请假离院 ==")
    plan = [("pending", 6), ("approved", 4), ("left", 3), ("returned", 1), ("rejected", 1), ("cancelled", 1)]
    depts = list(DEPTS)
    idx = 0
    for status, n in plan:
        for _ in range(n):
            d = depts[idx % len(depts)]
            idx += 1
            try:
                make_leave("请假", d, status, pool)
            except Exception as e:
                fail("请假", str(e))


CRITICAL_SCENE = {
    19580003: ("重症肺炎、II 型呼吸衰竭", "患者高热、气促，血气分析提示 PaO2 52mmHg、PaCO2 68mmHg，指脉氧 88%，病情危重。"),
    19580004: ("上消化道大出血、失血性休克", "呕血约 800ml，血压 78/45mmHg，血红蛋白 62g/L，四肢湿冷。"),
    19580005: ("急性左心衰竭、冠心病", "患者突发端坐呼吸，双肺满布湿啰音，BNP 3860pg/ml，血压 85/50mmHg。"),
    19580006: ("急性大面积脑梗死", "突发意识障碍，右侧肢体偏瘫，NIHSS 22 分，头颅 CT 示大面积低密度灶。"),
    19580007: ("糖尿病酮症酸中毒", "血糖 32mmol/L，血酮 5.8mmol/L，pH 7.05，深大呼吸。"),
    19580008: ("急性肾衰竭、高钾血症", "无尿 12 小时，血钾 6.9mmol/L，心电图示 T 波高尖。"),
    19580009: ("急性重型再生障碍性贫血", "全血细胞严重减少，血小板 8×10^9/L，皮肤大片瘀斑，合并发热。"),
    19580011: ("高龄重症肺炎、多器官功能不全", "89 岁患者，意识模糊，血氧 85%，合并心肾功能不全。"),
    19580013: ("急性弥漫性腹膜炎", "腹痛剧烈，全腹压痛反跳痛，体温 39.2℃，白细胞 21.6×10^9/L，考虑消化道穿孔。"),
    19580014: ("股骨颈骨折、肺部感染", "高龄患者卧床，出现呼吸困难、血氧下降，合并多基础疾病。"),
    19580015: ("重型颅脑损伤、脑疝", "昏迷，双侧瞳孔不等大，GCS 5 分，头颅 CT 示硬膜下血肿。"),
    19580016: ("急性心脏压塞", "胸闷气促，血压 80/50mmHg，心超示大量心包积液。"),
    19580086: ("多器官功能衰竭", "高龄患者多病共存，出现呼吸循环衰竭，病情危重。"),
}
WARN = "可能出现呼吸循环衰竭、感染性休克、多器官功能不全，甚至危及生命。"
MEASURES = "予心电监护、吸氧、抗感染、液体复苏及对症支持治疗，必要时转 ICU。"


def make_critical(module, dept, status, pool):
    doc = sessions.session(DEPTS[dept]["doctor"], "10013", dept)
    ad = pool.take(dept)
    diag, desc = CRITICAL_SCENE[dept]
    body = dict(admissionId=int(ad["admissionId"]), noticeType=random.choice([1, 1, 2]),
                consciousnessStatus=random.choice([1, 1, 2]), clinicalDiagnosis=diag,
                conditionDesc=desc, warningMatters=WARN, doctorMeasures=MEASURES,
                notifyTime=(NOW - timedelta(minutes=10)).strftime("%Y-%m-%d %H:%M:%S"),
                remark="已口头告知患者家属")
    r = call("/patient/criticalNotice/upsert", body, doc)
    if r.get("code") != 200:
        fail(module, f"upsert {ad['patientName']} {r.get('message')}")
        return
    nid = int(r["data"])
    if status == "draft":
        ok(module, f"{ad['patientName']} 草稿")
        return
    ri = call("/patient/criticalNotice/issue", {"id": nid, "pin": PIN}, doc)
    if ri.get("code") != 200:
        fail(module, f"issue {ri.get('message')}")
        return
    if status == "issued":
        ok(module, f"{ad['patientName']} 已签发")
        return
    if status == "voided":
        rv = call("/patient/criticalNotice/voidById", {"id": nid, "voidReason": "诊断更正，重新开具通知单"}, doc)
        ok(module, f"{ad['patientName']} 已作废") if rv.get("code") == 200 else fail(module, rv.get("message"))
        return
    ra = call("/patient/criticalNotice/acknowledge", {"id": nid, "signerName": "患者家属", "signerRelation": 1,
                                                      "signerIdCard": "430104196203150011", "signerPhone": "13873120021",
                                                      "signerSignature": SIG}, doc)
    ok(module, f"{ad['patientName']} 已签收") if ra.get("code") == 200 else fail(module, ra.get("message"))


def seed_criticals(pool):
    print("== 病危重通知 ==")
    plan = [("draft", 4), ("issued", 4), ("acked", 3), ("voided", 1)]
    depts = list(DEPTS)
    idx = 0
    for status, n in plan:
        for _ in range(n):
            d = depts[idx % len(depts)]
            idx += 1
            try:
                make_critical("危重", d, status, pool)
            except Exception as e:
                fail("危重", str(e))


DRUGS = [
    ("阿托伐他汀钙片", "20mg*7片", "20mg", "片", 14, "每晚 1 次，口服", 14, "出院后继续调脂治疗，1 个月后复查肝功能"),
    ("苯磺酸氨氯地平片", "5mg*14片", "5mg", "片", 28, "每日 1 次，口服", 28, "监测血压，低盐饮食"),
    ("阿莫西林克拉维酸钾片", "0.457g*12片", "0.457g", "片", 36, "每日 2 次，口服", 6, "抗感染治疗，餐后服用"),
    ("奥美拉唑肠溶胶囊", "20mg*14粒", "20mg", "粒", 28, "每日 1 次，早餐前服", 14, "抑酸护胃"),
    ("布洛芬缓释胶囊", "0.3g*20粒", "0.3g", "粒", 20, "必要时 1 粒，口服", 7, "疼痛时服用，避免空腹"),
    ("二甲双胍缓释片", "0.5g*30片", "0.5g", "片", 60, "每日 2 次，随餐服", 30, "监测血糖，定期复查肾功能"),
]


def make_discharge(module, dept, dispensed, pool):
    nurse = sessions.session(DEPTS[dept]["nurse"], "10014", dept)
    ad = pool.take(dept)
    d = random.choice(DRUGS)
    body = dict(admissionId=int(ad["admissionId"]), drugName=d[0], spec=d[1], dosage=d[2], unit=d[3],
                quantity=d[4], usageText=d[5], days=d[6], remark=d[7])
    r = call("/patient/dischargeDrug/upsert", body, nurse)
    if r.get("code") != 200:
        fail(module, f"upsert {ad['patientName']} {r.get('message')}")
        return
    if dispensed:
        did = int(r["data"]["id"])
        rd = call("/patient/dischargeDrug/dispense", {"ids": [did]}, nurse)
        if rd.get("code") != 200:
            fail(module, f"dispense {rd.get('message')}")
            return
    ok(module, f"{ad['patientName']} {d[0]} {'已发药' if dispensed else '待发药'}")


def seed_discharge(pool):
    print("== 出院带药 ==")
    depts = list(DEPTS)
    for i in range(12):
        try:
            make_discharge("带药", depts[i % len(depts)], False, pool)
        except Exception as e:
            fail("带药", str(e))
    for i in range(8):
        try:
            make_discharge("带药", depts[(i + 3) % len(depts)], True, pool)
        except Exception as e:
            fail("带药", str(e))


def seed_fix(pool):
    """补齐上一轮受校验规则拦下的 3 条离院、2 条危重签收。"""
    print("== 补齐 ==")
    depts = list(DEPTS)
    for i, d in enumerate([19580015, 19580016, 19580086]):
        try:
            make_leave("请假", d, "left", pool)
        except Exception as e:
            fail("请假", str(e))


def main():
    modules = set(sys.argv[1:]) or {"consult", "transfer", "leave", "critical", "discharge"}
    pool = Pool()
    if "fix" in modules:
        seed_fix(pool)
        modules.discard("fix")
    if "consult" in modules:
        seed_consultations(pool)
    if "transfer" in modules:
        seed_transfers(pool)
    if "leave" in modules:
        seed_leaves(pool)
    if "critical" in modules:
        seed_criticals(pool)
    if "discharge" in modules:
        seed_discharge(pool)
    print("\n==== 汇总 ====")
    print(f"成功 {stats['ok']} 条，失败 {stats['fail']} 条")
    if stats["fail_detail"]:
        print("失败明细：")
        for x in stats["fail_detail"]:
            print(" -", x)
    with open(os.path.join(W, f"seed_result_{TODAY}.json"), "w", encoding="utf-8") as f:
        json.dump(stats, f, ensure_ascii=False, indent=2)


if __name__ == "__main__":
    main()

