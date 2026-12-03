#!/usr/bin/env python3
"""把「科室排班员」（role_code=10038）挂到每个科室的护士长名下，并回写 application.yml。

口径：门诊排班在真实医院是护士长/科主任做的事，分诊护士只负责签到叫号。
之前是拿分诊护士兼岗才跑通权限，现在改成护士长兼岗，岗位还是每科一个。

做三件事：
  1. 每个科室挑一名护士长（role_code=10021，本科室，优先 is_primary=1），补 10038 岗位；
  2. 把之前挂在分诊护士名下的 10038 岗位删掉（只删仿真补的那批，不动原有的王永邦）；
  3. 回写 application.yml 的 depts[].scheduler-username。

幂等，可重复执行。用法：python tools/add_dept_scheduler_posts.py
"""
import os
import re
import sys

import pymysql
import yaml

YML = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..",
                   "source", "back_end", "simlab-web", "src", "main", "resources", "application.yml")
DB = dict(host="192.168.88.132", port=3306, user="xz_feng", password="Feng123456!",
          database="hn_biz_his", charset="utf8mb4", connect_timeout=5)
SCHEDULER_ROLE = 28    # 科室排班员
HEAD_NURSE = "10021"   # 护士长


def dept_matrix():
    cfg = yaml.safe_load(open(YML, encoding="utf-8"))
    out = []
    for d in cfg["cs-sim"]["journey"].get("depts") or []:
        out.append((int(d["id"]), d.get("name", ""), d.get("triage-username"),
                    d.get("scheduler-username")))
    return out


def pick_head_nurse(cur, dept_id):
    cur.execute(
        "select u.user_name, u.real_name, p.is_primary from sys_employee_post p"
        " join sys_user u on u.emp_id=p.employee_id"
        " join sys_role r on r.id=p.role_id"
        " where r.role_code=%s and p.dept_id=%s and u.del_flag=0"
        " order by p.is_primary desc, u.id asc", (HEAD_NURSE, dept_id))
    rows = cur.fetchall()
    return rows[0] if rows else None


def main():
    conn = pymysql.connect(**DB)
    cur = conn.cursor()
    cur.execute("select max(id) from sys_employee_post")
    next_id = int(cur.fetchone()[0] or 0) + 1

    matrix = dept_matrix()
    bound = {}      # dept_id -> (username, real_name)
    for dept_id, dept_name, triage_user, _old in matrix:
        pick = pick_head_nurse(cur, dept_id)
        if not pick:
            print(f"[跳过] {dept_name}({dept_id}) 没有护士长账号，保留原排班员")
            continue
        user_name, real_name, _prim = pick
        cur.execute("select emp_id from sys_user where user_name=%s", (user_name,))
        emp_id = cur.fetchone()[0]
        cur.execute("select count(*) from sys_employee_post where employee_id=%s and role_id=%s and dept_id=%s",
                    (emp_id, SCHEDULER_ROLE, dept_id))
        if cur.fetchone()[0] == 0:
            cur.execute(
                "insert into sys_employee_post(id, employee_id, role_id, dept_id, is_primary,"
                " effective_date, expire_date, create_by, create_time, update_by, update_time,"
                " create_by_id, update_by_id)"
                " values(%s,%s,%s,%s,0,'2026-01-01','2036-01-01','sim',now(),'sim',now(),0,0)",
                (next_id, emp_id, SCHEDULER_ROLE, dept_id))
            next_id += 1
            print(f"[新增岗位] {dept_name}({dept_id}) {real_name}({user_name}) 科室排班员")
        bound[dept_id] = (user_name, real_name)

    # 回收之前挂在分诊护士名下的排班员岗位（只删这批，王永邦那条是原有数据，不动）
    removed = 0
    for dept_id, dept_name, triage_user, _old in matrix:
        if not triage_user:
            continue
        cur.execute("select emp_id from sys_user where user_name=%s", (triage_user,))
        row = cur.fetchone()
        if not row:
            continue
        cur.execute("delete from sys_employee_post where employee_id=%s and role_id=%s and dept_id=%s",
                    (row[0], SCHEDULER_ROLE, dept_id))
        removed += cur.rowcount
    conn.commit()
    print(f"回收分诊护士的排班员岗位 {removed} 条")

    # 回写 yml
    lines = open(YML, encoding="utf-8").read().split("\n")
    out, cur_dept, changed = [], None, 0
    for ln in lines:
        m = re.match(r"^      - id: (\d+)$", ln)
        if m:
            cur_dept = int(m.group(1))
        if re.match(r"^        scheduler-username:", ln) and cur_dept in bound:
            out.append("        scheduler-username: " + bound[cur_dept][0])
            changed += 1
            continue
        out.append(ln)
    open(YML, "w", encoding="utf-8", newline="\n").write("\n".join(out))
    print(f"yml 回写 scheduler-username {changed} 处")

    cur.execute("select count(distinct dept_id), count(*) from sys_employee_post where role_id=%s",
                (SCHEDULER_ROLE,))
    print("当前科室排班员：%s 个科室 / %s 条岗位" % cur.fetchone())
    conn.close()


if __name__ == "__main__":
    main()
