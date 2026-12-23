import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

for (const u of ["19580039", "19580068", "19580069", "19580072", "19580074", "19580061"]) {
  const [[d]] = await db.query("SELECT dept_name FROM sys_department WHERE id = ?", [u])
  const [s] = await db.query(
    `SELECT create_by, COUNT(*) c, MIN(create_time) f, MAX(create_time) l FROM biz_schedule
      WHERE org_type = 1 AND org_id = ? AND del_flag = 0 AND schedule_date >= '2026-12-14' GROUP BY create_by`, [u])
  const [n] = await db.query(
    `SELECT e.emp_name, r.role_code FROM sys_employee e JOIN sys_employee_post p ON p.employee_id = e.id JOIN sys_role r ON r.id = p.role_id
      WHERE e.dept_id = ? AND e.del_flag = 0`, [u])
  const roleCount = {}
  for (const x of n) roleCount[x.role_code] = (roleCount[x.role_code] || 0) + 1
  console.log(`${d.dept_name}(${u}) 员工${n.length} 角色=${JSON.stringify(roleCount)} 写入人=${JSON.stringify(s)}`)
}
await db.end()
