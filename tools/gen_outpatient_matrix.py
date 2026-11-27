"""生成门诊多科室仿真铺底：科室矩阵 YAML + 分诊护士岗位 SQL 数据源。"""
import pymysql, json

CONN = dict(host="192.168.88.132", port=3306, user="xz_feng", password="Feng123456!",
            database="hn_biz_his", charset="utf8mb4")

EXCLUDE = {19580050}  # 重症医学科(ICU) 不做门诊排班

def rows(sql):
    conn = pymysql.connect(**CONN)
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as c:
            c.execute(sql)
            return c.fetchall()
    finally:
        conn.close()

depts = rows("""
SELECT d.id, d.dept_name,
 (SELECT COUNT(*) FROM sys_clinic_room r WHERE r.dept_id=d.id AND r.status=1 AND r.del_flag=0) rooms
FROM sys_department d
WHERE d.node_type='2' AND d.status=1 AND d.del_flag=0 AND FIND_IN_SET('1', d.dept_type)
ORDER BY d.sort_order, d.id
""")

out = []
for d in depts:
    if d["id"] in EXCLUDE or d["rooms"] < 1:
        continue
    doctors = rows(f"""
      SELECT u.user_name, u.real_name, p.employee_id
      FROM sys_employee_post p JOIN sys_user u ON u.emp_id=p.employee_id AND u.status=1 AND u.del_flag=0
      JOIN sys_employee e ON e.id=p.employee_id AND e.status=1
      WHERE p.dept_id={d['id']} AND e.dept_id=p.dept_id AND p.role_id=2
      GROUP BY p.employee_id, u.user_name, u.real_name ORDER BY p.employee_id
    """)
    if not doctors:
        continue
    rooms = rows(f"""SELECT id,name FROM sys_clinic_room WHERE dept_id={d['id']} AND status=1 AND del_flag=0 ORDER BY id""")
    nurse = rows(f"""
      SELECT u.user_name, u.real_name, p.employee_id
      FROM sys_employee_post p JOIN sys_user u ON u.emp_id=p.employee_id AND u.status=1 AND u.del_flag=0
      WHERE p.dept_id={d['id']} AND p.role_id=3 ORDER BY p.employee_id LIMIT 1
    """)
    out.append(dict(dept=d, doctors=doctors, rooms=rooms, nurse=nurse[0] if nurse else None))

print(json.dumps(out, ensure_ascii=False, indent=1))
