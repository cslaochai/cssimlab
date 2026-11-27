"""按科室矩阵生成：application.yml 的 journey.depts 片段 + 分诊护士岗位铺底 SQL。"""
import json, io, sys

data = json.load(open("matrix.json", encoding="utf-8"))

yaml_lines = []
sql_values = []
for item in data:
    d = item["dept"]
    doc = item["doctors"][0]
    room = item["rooms"][0]
    nurse = item["nurse"]
    yaml_lines.append(f"""      - id: {d['id']}
        name: {d['dept_name']}
        triage-username: {nurse['user_name']}
        clinics:
          - doctor-id: {doc['employee_id']}
            doctor-name: {doc['real_name']}
            username: {doc['user_name']}
            room-id: {room['id']}
            room-name: {room['name']}
            total-source: 120""")
    sql_values.append((nurse["employee_id"], d["id"], d["dept_name"], nurse["real_name"]))

open("journey-depts.yml", "w", encoding="utf-8").write("\n".join(yaml_lines) + "\n")

# SQL：为每个开诊科室补一条「门诊分诊护士」岗位（role_id=9），幂等
sql = """-- 门诊多科室仿真铺底：每个开诊科室一名门诊分诊护士
-- 背景：签到/分诊接口要求 opd:triage:add/edit，该权限只授给「门诊分诊护士(10020)」；
--       而 10020 是 data_scope=3（本科室）的角色，跨科室分诊会被 DeptScopeService 拒。
--       原来测试库只有发热门诊/肠道门诊/心血管内科三个分诊护士，仿真只能开一个科室的门诊。
-- 做法：给每个开诊科室的一名在职护士追加一条 10020 岗位（不改原护士岗位，is_primary=0）。
-- 幂等：同员工同角色同科室已存在则跳过。

INSERT INTO sys_employee_post
  (employee_id, role_id, dept_id, is_primary, effective_date,
   create_by, create_time, update_by, update_time, create_by_id, update_by_id)
SELECT v.emp_id, 9, v.dept_id, 0, CURDATE(), 'sql416', NOW(), 'sql416', NOW(), 1, 1
FROM (
"""
rows = "\nUNION ALL\n".join(
    f"  SELECT {emp} AS emp_id, {dept} AS dept_id, '{name}({person})' AS note"
    for emp, dept, name, person in sql_values)
sql += rows + """
) v
WHERE NOT EXISTS (
  SELECT 1 FROM sys_employee_post p
   WHERE p.employee_id = v.emp_id AND p.role_id = 9 AND p.dept_id = v.dept_id
);

-- 校验：应等于开诊科室数（42）
-- SELECT COUNT(DISTINCT dept_id) FROM sys_employee_post WHERE role_id = 9;
"""
open("416-triage-posts.sql", "w", encoding="utf-8").write(sql)
print("depts", len(data), "sql rows", len(sql_values))
