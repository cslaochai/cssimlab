import json, re

data = json.load(open("matrix.json", encoding="utf-8"))
lines = []
for i, item in enumerate(data, 1):
    d, nurse = item["dept"], item["nurse"]
    lines.append(
        f"  SELECT {8870000000000000000 + i} AS id, {nurse['employee_id']} AS emp_id, {d['id']} AS dept_id, "
        f"'{d['dept_name']}({nurse['real_name']})' AS note")

sql = """-- 416-门诊多科室仿真铺底（每科一名门诊分诊护士）
-- 背景：签到/分诊接口要求 opd:triage:add/edit，该权限只授给「门诊分诊护士(10020)」；
--       10020 是 data_scope=3（本科室）角色，跨科室分诊会被 DeptScopeService 拒。
--       测试库原来只有发热门诊/肠道门诊/心血管内科三个分诊护士，仿真因此只能开一个科室。
-- 做法：给每个开诊科室的一名在职护士追加一条 10020 岗位（不动原护士岗位，is_primary=0）。
-- 幂等：同员工同角色同科室已存在则跳过；ID 段 8870... 为仿真预留段。
-- 回滚：416-回滚.sql
-- 校验：SELECT COUNT(DISTINCT dept_id) FROM sys_employee_post WHERE role_id=9 AND create_by='sql416';

INSERT INTO sys_employee_post
  (id, employee_id, role_id, dept_id, is_primary, effective_date, create_by, create_time,
   update_by, update_time, create_by_id, update_by_id)
SELECT v.id, v.emp_id, 9, v.dept_id, 0, CURDATE(), 'sql416', NOW(), 'sql416', NOW(), 1, 1
FROM (
""" + "\nUNION ALL\n".join(lines) + """
) v
WHERE NOT EXISTS (
  SELECT 1 FROM sys_employee_post p
   WHERE p.employee_id = v.emp_id AND p.role_id = 9 AND p.dept_id = v.dept_id
);
"""
open(r"E:\work_source\his_cslk\cslk\docs\03-增量SQL变更\416-门诊多科室仿真铺底（每科一名门诊分诊护士）.sql", "w", encoding="utf-8").write(sql)
print("ok", len(lines))
