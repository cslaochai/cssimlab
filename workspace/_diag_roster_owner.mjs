import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const units = ["19580114", "19580115"]
for (const u of units) {
  console.log("==================== unit", u)
  const [emp] = await db.query(
    `SELECT e.id, e.emp_code, e.emp_name, e.dept_id, e.dept_name, e.ward_id, e.status, e.employment_status, e.title, e.hire_date, e.leave_date
       FROM sys_employee e
      WHERE e.dept_id = ? AND e.del_flag = 0
      ORDER BY e.emp_code`, [u])
  console.log("本单元编制员工:", emp.length)
  for (const e of emp) {
    const [posts] = await db.query(
      `SELECT p.role_id, r.role_code, r.role_name, r.data_scope, p.dept_id, p.is_primary, p.effective_date, p.expire_date
         FROM sys_employee_post p JOIN sys_role r ON r.id = p.role_id
        WHERE p.employee_id = ?
        ORDER BY p.is_primary DESC`, [e.id])
    const [users] = await db.query(`SELECT user_name, status, user_type, login_count FROM sys_user WHERE emp_id = ? AND del_flag = 0`, [e.id])
    console.log(`${e.emp_code} ${e.emp_name} 职称=${e.title} 状态=${e.status}/${e.employment_status} 账号=${users.map(x => x.user_name + "(status=" + x.status + ",login=" + x.login_count + ")").join(",") || "无"}`)
    for (const p of posts) console.log(`    岗位 ${p.role_code} ${p.role_name} 科室=${p.dept_id} 主岗=${p.is_primary} ${String(p.effective_date).slice(0, 10)}~${String(p.expire_date).slice(0, 10)} scope=${p.data_scope}`)
  }
  const [head] = await db.query(
    `SELECT e.emp_code, e.emp_name, r.role_code, r.role_name, p.dept_id, p.effective_date, p.expire_date
       FROM sys_employee_post p JOIN sys_employee e ON e.id = p.employee_id JOIN sys_role r ON r.id = p.role_id
      WHERE p.dept_id = ? AND r.role_code = '10021'`, [u])
  console.log("本单元护士长岗位:", JSON.stringify(head))
}

const [menus] = await db.query("SHOW TABLES LIKE '%menu%'")
console.log("menu tables:", menus.map(r => Object.values(r)[0]).join(", "))
const [roles] = await db.query("SELECT id, role_code, role_name, role_type, staff_type, data_scope, status FROM sys_role WHERE role_code IN ('10021','10044','10056','10057','10020')")
console.log("roles:", JSON.stringify(roles, null, 1))

await db.end()
