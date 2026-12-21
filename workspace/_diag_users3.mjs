import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
const [roles] = await db.query("SELECT id, role_code, role_name FROM sys_role WHERE role_code IN ('10041','10042','10055','10036')")
console.log("roles:", JSON.stringify(roles))
for (const r of roles) {
  const [p] = await db.query(`
    SELECT p.dept_id, e.id emp_id, e.emp_name, u.user_name
    FROM sys_employee_post p JOIN sys_employee e ON e.id = p.employee_id
    LEFT JOIN sys_user u ON u.emp_id = e.id
    WHERE p.role_id = ? LIMIT 8`, [r.id])
  console.log(r.role_code, r.role_name, JSON.stringify(p))
}
await db.end()
