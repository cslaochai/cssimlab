import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
for (const role of ["10041","10042","10055","10036"]) {
  const [r] = await db.query(`
    SELECT p.role_code, p.dept_id, e.id emp_id, e.emp_name, u.username
    FROM sys_employee_post p JOIN sys_employee e ON e.id = p.employee_id
    LEFT JOIN sys_user u ON u.employee_id = e.id
    WHERE p.role_code = ? AND p.post_status = 1 LIMIT 6`, [role])
  console.log(role, JSON.stringify(r))
}
await db.end()
