# -*- coding: utf-8 -*-
"""住院日循环：先把急诊留观收口，再出一批到期患者，最后按空床收治新患者。

顺序（等同真实医院的日间节奏）：
  0) 留观：留观超过 6 小时的单按级别给转归（危重收住院、其余离院），超 24 小时一律办结。
           留观是住院的上游，上游不开口，下游再腾床也没意义。
  1) 出院：住满科室标准住院日、无在途医嘱、近 2 天无诊疗活动的患者
           → 补记住院日费用 → 医生签出院评估 → 结算 → 出院 → 退床
  2) 收治：空床补位 → 入院登记 → 入院记录 + 首次病程 → 住院日费用 → 每日三测

用法：
  python ward_daily.py --dry            # 只看出院/收治计划
  python ward_daily.py                  # 跑一轮，在院维持在 --target
  python ward_daily.py --target 650 --days 7
建议每天固定跑一次（早班后），病房就会保持"有人出院、有人入院"。
"""
import argparse
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import obs_sweep as obs   # noqa: E402
import ward_admit as wa   # noqa: E402
import ward_sweep as sw   # noqa: E402


def snapshot():
    q = sw.q
    cur_in = q("select count(*) c from biz_admission where del_flag=0 and admit_status=1")[0]["c"]
    beds = q("""select sum(case when bed_status=2 then 1 else 0 end) used, count(*) total
                from sys_bed where del_flag=0""")[0]
    used, total = int(beds["used"] or 0), int(beds["total"] or 0)
    los = q("""select round(avg(datediff(now(), admit_time)), 1) avg_los,
                      max(datediff(now(), admit_time)) max_los
               from biz_admission where del_flag=0 and admit_status=1""")[0]
    return dict(in_hospital=cur_in, bed_used=used, bed_total=total,
                bed_rate=round(used * 100.0 / max(1, total), 1),
                avg_los=float(los["avg_los"] or 0), max_los=int(los["max_los"] or 0))


def main(target=700, days_back=7, dry=False):
    before = snapshot()
    print("== 开始 ==", json.dumps(before, ensure_ascii=False))

    print("\n[0/3] 留观收口")
    try:
        obs.run(dry=dry, overdue_h=6, hard_h=24)
    except Exception as e:
        # 留观收口失败不该挡住住院日循环：HIS 没起、急诊科账号没开会走到这里
        print("留观收尾跳过：", e)

    print("\n[1/3] 出 院")
    sw.run(repair=True, dry=dry)
    after_dc = snapshot()
    print("出院后：", json.dumps(after_dc, ensure_ascii=False))

    print("\n[2/3] 收 治")
    if dry:
        print(f"（dry-run）将补到在院 {target} 人")
    else:
        wa.run(to=target, days_back=days_back)

    end = snapshot()
    print("\n== 结束 ==", json.dumps(end, ensure_ascii=False))
    out = dict(before=before, after_discharge=after_dc, after_admit=end,
               discharged=max(0, before["in_hospital"] - after_dc["in_hospital"]),
               admitted=max(0, end["in_hospital"] - after_dc["in_hospital"]))
    with open(os.path.join(HERE, "last_daily.json"), "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=1)
    print(json.dumps(out, ensure_ascii=False))


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--target", type=int, default=700)
    ap.add_argument("--days", type=int, default=7, help="入院时间回填到最近几天")
    ap.add_argument("--dry", action="store_true")
    a = ap.parse_args()
    main(target=a.target, days_back=a.days, dry=a.dry)