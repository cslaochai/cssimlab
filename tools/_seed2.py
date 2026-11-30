import pymysql

c = pymysql.connect(host='192.168.88.132', user='xz_feng', password='Feng123456!',
                    database='hn_biz_his', charset='utf8mb4', autocommit=False)
cur = c.cursor()

try:
    # 先撤销上一轮误插的那条岗位绑定（挂到了别的员工身上）
    cur.execute("DELETE FROM sys_employee_post WHERE id=9210000000000001203 AND employee_id=897001457 AND role_id=37")
    print('undo wrong binding:', cur.rowcount)

    cur.execute("SELECT MAX(id) FROM sys_department")
    dept_id = cur.fetchone()[0] + 1
    cur.execute("SELECT MAX(id) FROM sys_employee")
    emp_id = cur.fetchone()[0] + 1
    cur.execute("SELECT MAX(id) FROM sys_user")
    user_id = cur.fetchone()[0] + 1
    cur.execute("SELECT MAX(id) FROM sys_employee_post")
    post_id = cur.fetchone()[0] + 1

    dept_code = '10000704W'
    emp_code = 'E493101'
    user_name = 'qujianguo'
    real_name = '瞿建国'
    role_id = 37
    parent_id = 19580042

    cur.execute("INSERT INTO sys_department SELECT * FROM sys_department LIMIT 0")  # 只为拿到列顺序，不实际插入
