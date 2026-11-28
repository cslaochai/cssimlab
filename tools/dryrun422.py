# -*- coding: utf-8 -*-
"""422 事务演练：在事务内逐条执行主 SQL，验证语法/约束后 ROLLBACK，不真正落库。"""
import re, pymysql

CONN = dict(host="192.168.88.132", port=3306, user="xz_feng", password="Feng123456!",
            database="hn_biz_his", charset="utf8mb4", autocommit=False)
SQL = r"E:\work_source\his_cslk\cslk\docs\03-增量SQL变更\422-全院住院存量铺底（各科室病区分摊在院患者）.sql"

text = open(SQL, encoding="utf-8-sig").read()
stmts = [s.strip() for s in re.split(r";\s*(?:\n|$)", text)]
stmts = [s for s in stmts if s and not all(ln.strip().startswith("--") or not ln.strip() for ln in s.splitlines())]
# 去掉脚本自带事务控制，由外层连接统一管控
stmts = [s for s in stmts if s.upper().replace(" ", "") not in ("STARTTRANSACTION;", "COMMIT;", "COMMIT")]

conn = pymysql.connect(**CONN)
try:
    with conn.cursor() as c:
        for i, s in enumerate(stmts, 1):
            c.execute(s)
            head = " ".join(s.split())[:120]
            print(f"[{i}/{len(stmts)}] affected={c.rowcount}  {head}")
    conn.rollback()
    print("\nROLLBACK 完成：演练未写入任何数据。")
except Exception as e:
    conn.rollback()
    print(f"\nROLLBACK：演练失败 -> {e}")
    raise
finally:
    conn.close()
