# -*- coding: utf-8 -*-
"""HIS 联调环境参数：全目录唯一配置入口，改参数只改这个文件。

原先各脚本各自写死 PIN / 库地址，ward_admit.py 里还留着旧口令 123456，
导致同一个仓库里两套签名口令，跑起来一半成功一半报"仍是系统下发的初始口令"。
现统一到此，其余脚本一律 import，不再出现字面量。

签名 PIN 事实（2026-12-14 实测确认）：
  - 全库统一 246813，来源 simlab-web/src/main/resources/application.yml 的 simlab.biz.sign-pin，
    建库脚本 CertSeeder 按此值初始化，注释写"全库签名 PIN 已统一为 246813"。
  - 123456 是系统下发的初始口令，已被全库改密；再用它会报"当前签名 PIN 不正确"。
  - 医嘱开立、护士校对、出院评估签名都校验此 PIN，且要求本人持有有效签名证书。

可用环境变量覆盖（不改代码即可换环境）：
  CS_SIM_HIS_BASE  后端地址，默认 http://localhost:8080/api
  HIS_SIGN_PIN     签名 PIN，默认 246813
  HIS_DEMO_PASSWORD 演示账号口令，默认 123456
  HIS_DB_HOST / HIS_DB_PORT / HIS_DB_USER / HIS_DB_PASSWORD / HIS_DB_NAME

用法：
  python his_env.py            # 打印当前生效参数
  python his_env.py --check    # 顺带探一次医生/护士证书与 PIN 状态
"""
import os

# ── 接口 ─────────────────────────────────────────────────
API_BASE = os.environ.get("CS_SIM_HIS_BASE", "http://localhost:8080/api")

# ── 凭据 ─────────────────────────────────────────────────
SIGN_PIN = os.environ.get("HIS_SIGN_PIN", "246813")      # 全库统一签名 PIN
DEMO_PASSWORD = os.environ.get("HIS_DEMO_PASSWORD", "123456")  # 演示账号登录口令

# ── 业务库（只读查询；写操作一律走接口） ──────────────────
DB = dict(
    host=os.environ.get("HIS_DB_HOST", "192.168.88.132"),
    port=int(os.environ.get("HIS_DB_PORT", "3306")),
    user=os.environ.get("HIS_DB_USER", "xz_feng"),
    password=os.environ.get("HIS_DB_PASSWORD", "Feng123456!"),
    database=os.environ.get("HIS_DB_NAME", "hn_biz_his"),
    charset="utf8mb4",
    cursorclass=None,       # 由 ward_sweep 注入 DictCursor，这里不引入 pymysql 依赖
)


def describe():
    """返回当前生效参数（口令脱敏）。"""
    dp = DB.copy()
    dp["password"] = "***" if dp.get("password") else ""
    return dict(API_BASE=API_BASE, SIGN_PIN=SIGN_PIN,
                DEMO_PASSWORD="***" if DEMO_PASSWORD else "", DB=dp)


def check():
    """用一名医生 + 一名护士实探签名状态，确认 PIN 与证书是否可用（不写任何数据）。"""
    import sys
    here = os.path.dirname(os.path.abspath(__file__))
    sys.path.insert(0, here)
    import ward_sweep as sw

    rows = sw.q("""select e.id emp_id, e.emp_name, r.role_code from sys_employee e
                   join sys_sign_cert c on c.emp_id=e.id and c.cert_status=1
                   join sys_employee_post ep on ep.employee_id=e.id
                   join sys_role r on r.id=ep.role_id and r.role_code in ('10013','10014','10021')
                   where e.del_flag=0 group by e.id, e.emp_name, r.role_code
                   order by field(r.role_code,'10013','10014','10021') limit 2""")
    if not rows:
        print("✗ 没有任何持证医生/护士")
        return
    for r in rows:
        tok = sw.doctor_token(r["emp_id"], None) if r["role_code"] != "10014" else None
        if tok is None:
            # 护士岗位直接登录
            u = sw.q("select user_name from sys_user where emp_id=%s and del_flag=0 limit 1", (r["emp_id"],))
            tok = (sw.fixed_token(u[0]["user_name"])[0], r["emp_name"]) if u else (None, None)
        if not tok[0]:
            print(f"✗ {r['emp_name']} 登录失败")
            continue
        pre = sw.his_call("/emr/signCert/preCheck", token=tok[0]).get("data") or {}
        print(f"{'✓' if pre.get('signable') else '✗'} {r['emp_name']}（{r['role_code']}）"
              f" 证书={pre.get('certStatusText')} 可签={pre.get('signable')}"
              f" 需改初始口令={pre.get('pinMustChange')} 使用 PIN={SIGN_PIN}")


if __name__ == "__main__":
    import argparse
    import json
    ap = argparse.ArgumentParser()
    ap.add_argument("--check", action="store_true", help="实探签名证书与 PIN 状态")
    a = ap.parse_args()
    print(json.dumps(describe(), ensure_ascii=False, indent=1))
    if a.check:
        check()