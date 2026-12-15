# -*- coding: utf-8 -*-
"""急诊留观超时收尾：把 HIS 里「一直挂着没人管」的留观单按真实转归办结。

背景（2026-12-15 实测）：HIS 留观 134 条，最长 90 小时，责任医师全是一个人。
根因不是没床位（急诊病区空床 90、全院空床 1047），而是仿真进程每次重启都把在途实例
标成 INTERRUPTED，HIS 侧的单据没人收尾——134 条正好等于 133 条 INTERRUPTED/ABORTED
+ 1 条 RUNNING 的 OBSERVED 实例。

这里不碰仿真侧实例表，只认 HIS 事实：状态=3 的在观单，按「留观时长 + 分诊级别」定转归：
  · 已过收尾线（默认 6 小时）        → 按级别走：I/II 级收住院，III/IV 级离院
  · 已过硬上限（默认 24 小时）       → 一律办结：危重收住院，其余离院（超长留观必须给结论）
  · 转住院优先住专科病区，床位是硬约束，取不到空闲床就按离院办，不硬塞

全程走 HIS 真实接口（/emergency/admit、/emergency/updateStatus）：
入院登记、留观床交还、诊查费出账、挂号/队列回写都由 HIS 落账，脚本不改库、不绕过门禁。

用法：
  python obs_sweep.py --dry-run            # 只看方案，不写任何数据
  python obs_sweep.py --limit 20           # 先办 20 条验证链路
  python obs_sweep.py                      # 办到清空（每批最多 --batch 条）
  python obs_sweep.py --overdue-hours 6 --hard-hours 24
"""
import argparse
import datetime as dt
import hashlib
import json
import os
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(HERE, "..", "edge-data-seeder"))
import sessions  # noqa: E402

# 急诊三科：留观单按科室落给本科室的急诊医生（10019 是本科室数据范围，跨科会被 HIS 拒）
ER_DOCTORS = {
    19580048: ("zhouhaiyong", "周海永"),   # 急诊内科
    19580049: ("linyanling", "林艳玲"),    # 急诊外科
    19580051: ("wujiehui", "吴洁慧"),      # 急诊儿科
}
ER_WARD_DEPTS = {19580048, 19580049, 19580051}

_token = {}


def doc_token(dept_id):
    if dept_id in _token:
        return _token[dept_id]
    user = ER_DOCTORS.get(dept_id, ER_DOCTORS[19580048])[0]
    dept = dept_id if dept_id in ER_DOCTORS else 19580048
    tok = sessions.session(user, "10019", dept)
    _token[dept_id] = tok
    return tok


def call(path, body=None, token=None):
    return sessions.call(path, body, token)


def parse_ts(v):
    if not v:
        return None
    for fmt in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%dT%H:%M:%S"):
        try:
            return dt.datetime.strptime(v[:19], fmt)
        except ValueError:
            continue
    return None


def hours_in(v):
    t = parse_ts(v)
    return None if t is None else (dt.datetime.now() - t).total_seconds() / 3600.0


def observations():
    """HIS 在观单（状态=3），按留观开始时间正序——先来的先办。"""
    tok = doc_token(19580048)
    rows, page = [], 1
    while True:
        r = call("/emergency/list", {"emergencyStatus": 3, "pageNum": page, "pageSize": 100}, tok)
        if r.get("code") != 200:
            raise RuntimeError("读留观列表失败：" + str(r.get("message")))
        data = r.get("data") or {}
        recs = data.get("records") or []
        rows.extend(recs)
        if len(recs) < 100 or page >= 5:
            break
        page += 1
    rows.sort(key=lambda x: x.get("observationStartTime") or "")
    return tok, rows


def wards(tok):
    r = call("/emergency/wardSelectList", token=tok)
    return r.get("data") or [] if r.get("code") == 200 else []


def ward_hint(diagnosis):
    """诊断 → 该收进哪个专科。留观转住院要收对口病区，不能心梗收到甲乳外科。"""
    d = diagnosis or ""
    rules = (
        ("急性冠脉综合征", "心血管内科"), ("心梗", "心血管内科"), ("心衰", "心血管内科"),
        ("脑血管", "神经内科"), ("脑梗", "神经内科"), ("意识障碍", "神经内科"),
        ("呼吸衰竭", "呼吸内科"), ("肺炎", "呼吸内科"), ("发热待查", "呼吸内科"),
        ("急腹症", "普通外科"), ("胆囊", "肝胆外科"), ("胰腺", "肝胆外科"),
        ("泌尿系结石", "泌尿外科"), ("肾绞痛", "泌尿外科"),
        ("多发伤", "骨科"), ("骨折", "骨科"), ("扭伤", "骨科"),
        ("消化道出血", "消化内科"), ("腹泻", "消化内科"),
        ("糖尿病", "内分泌科"), ("酮症", "内分泌科"),
        ("中毒", "重症医学科"),
    )
    for key, dept in rules:
        if key in d:
            return dept
    return None


def free_bed(tok, hint=None):
    """取一张空闲床：优先诊断对口的专科病区，其次任意专科病区，最后才退回急诊病区
    （急诊病区是留观床，留观转住院再收回急诊病区等于原床换名字）。"""
    exact = other = er = None
    for w in wards(tok):
        ward_id = w.get("wardId")
        name = w.get("wardName") or ""
        dept_id = int(w.get("deptId") or 0)
        r = call(f"/emergency/bedSelectList?wardId={ward_id}&bedStatus=1", token=tok)
        beds = [b for b in (r.get("data") or []) if int(b.get("bedStatus") or 0) == 1]
        if not beds:
            continue
        bed = beds[0]
        bed["wardName"] = name
        if hint and hint in name and exact is None:
            exact = bed
        elif dept_id in ER_WARD_DEPTS:
            er = er or bed
        elif other is None:
            other = bed
    return exact or other or er


def decide(rec, overdue_h, hard_h, allow_death=False):
    """按滞留时长 + 分诊级别定转归；返回 (动作, 理由)。同一条单每次跑结果一致（按 id 定权重）。"""
    h = hours_in(rec.get("observationStartTime")) or 0
    level = int(rec.get("triageLevel") or 3)
    if h < overdue_h:
        return None, f"留观 {h:.1f} 小时，未到收尾线（{overdue_h}h）"
    roll = int(hashlib.md5(str(rec.get("id")).encode()).hexdigest()[:4], 16) % 100
    if h >= hard_h:
        # 超长留观：必须有结论。危重收住院；轻症离院；病情恶化才走死亡（默认不开，见 --allow-death）
        if level <= 2:
            return "admit", f"超长留观 {h:.1f}h（{hard_h}h 上限），I/II 级收住院"
        if allow_death and roll < 3:
            return "die", f"超长留观 {h:.1f}h，病情恶化抢救无效"
        if roll < 40:
            return "admit", f"超长留观 {h:.1f}h，收住院进一步治疗"
        return "discharge", f"超长留观 {h:.1f}h，症状稳定予离院"
    if level <= 2:
        return "admit", f"留观 {h:.1f}h（超 {overdue_h}h），危重收住院"
    if roll < 20:
        return "admit", f"留观 {h:.1f}h（超 {overdue_h}h），收住院"
    return "discharge", f"留观 {h:.1f}h（超 {overdue_h}h），稳定予离院"


def close(rec, action, reason, tok):
    rec_id = int(rec["id"])
    if action == "admit":
        bed = free_bed(tok, ward_hint(rec.get("diagnosis")))
        if bed is None:
            # 没床就转离院办结，不把留观继续挂着
            action, reason = "discharge", reason + "；无空闲住院床，改按离院办结"
        else:
            body = dict(id=rec_id, wardId=bed["wardId"], bedId=bed["bedId"],
                        diagnosis=rec.get("diagnosis") or "急诊留观后收住院")
            r = call("/emergency/admit", body, tok)
            if r.get("code") == 200:
                return True, f"{reason} → 转住院（{bed.get('wardName')} {bed.get('bedNo')}）", r
            action, reason = "discharge", reason + f"；转住院被拒（{r.get('message')}），改按离院办结"
    if action == "die":
        r = call("/emergency/updateStatus", dict(id=rec_id, status=6), tok)
        ok = r.get("code") == 200
        return ok, (reason + " → 急诊死亡（状态 6）") if ok else f"死亡登记被拒：{r.get('message')}", r
    r = call("/emergency/updateStatus", dict(id=rec_id, status=5), tok)
    ok = r.get("code") == 200
    return ok, (reason + " → 离院") if ok else f"离院被拒：{r.get('message')}", r


def run(dry=False, limit=None, batch=None, overdue_h=6.0, hard_h=24.0, allow_death=False):
    tok, rows = observations()
    print(f"HIS 在观 {len(rows)} 条，收尾线 {overdue_h}h，硬上限 {hard_h}h")
    plan = []
    for rec in rows:
        action, reason = decide(rec, overdue_h, hard_h, allow_death)
        if action:
            plan.append((rec, action, reason))
    print(f"本次判定需办结 {len(plan)} 条（未到线 {len(rows) - len(plan)} 条）")
    todo = plan[:limit] if limit else plan
    if batch:
        todo = todo[:batch]
    for rec, action, reason in todo[:15]:
        h = hours_in(rec.get("observationStartTime")) or 0
        print(f"  {rec.get('emergencyNo')}\t{rec.get('patientName')}\t{rec.get('triageLevel')}级\t{h:.1f}h\t{action}\t{reason}")
    if len(todo) > 15:
        print(f"  … 其余 {len(todo) - 15} 条同理")
    if dry:
        return

    ok = fail = 0
    results = []
    for i, (rec, action, reason) in enumerate(todo, 1):
        h = hours_in(rec.get("observationStartTime")) or 0
        try:
            t = doc_token(int(rec.get("deptId") or 19580048))
            good, msg, resp = close(rec, action, reason, t)
        except Exception as e:  # 单条失败不影响整批，留下痕迹下次再来
            good, msg, resp = False, f"异常：{e}", {}
        if good:
            ok += 1
        else:
            fail += 1
        print(f"[{i}/{len(todo)}] {'OK  ' if good else 'FAIL'} {rec.get('emergencyNo')}\t{rec.get('patientName')}\t{h:.1f}h\t{msg}")
        results.append(dict(emergencyNo=rec.get("emergencyNo"), patient=rec.get("patientName"),
                            level=rec.get("triageLevel"), hours=round(h, 1), action=action,
                            ok=good, message=msg))
        time.sleep(0.15)
    left = len(rows) - ok
    print(f"\n完成：办结 {ok}，失败 {fail}，预计剩在观 {max(left, 0)} 条")
    out = os.path.join(HERE, "last_obs_sweep.json")
    json.dump(dict(at=dt.datetime.now().strftime("%Y-%m-%d %H:%M:%S"), before=len(rows),
                   ok=ok, fail=fail, overdue_h=overdue_h, hard_h=hard_h, results=results),
              open(out, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print(f"明细：{out}")


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--limit", type=int)
    ap.add_argument("--batch", type=int)
    ap.add_argument("--overdue-hours", type=float, default=6.0, help="留观超过多少小时开始收尾")
    ap.add_argument("--hard-hours", type=float, default=24.0, help="留观超过多少小时必须给结论")
    ap.add_argument("--allow-death", action="store_true",
                    help="超长留观允许按死亡办结。默认关：急诊死亡在 HIS 没有死亡登记簿入口（登记簿挂住院单），"
                         "造出来的死亡只有状态没有登记，宁可按离院办")
    a = ap.parse_args()
    run(dry=a.dry_run, limit=a.limit, batch=a.batch,
        overdue_h=a.overdue_hours, hard_h=a.hard_hours, allow_death=a.allow_death)
