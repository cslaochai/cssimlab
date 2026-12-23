import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const [roles] = await db.query("SELECT id, role_code, role_name, role_type, staff_type, data_scope, status FROM sys_role WHERE del_flag = 0 ORDER BY CAST(role_code AS UNSIGNED)")
console.log("roles:", roles.length)
for (const r of roles) {
  const [[c]] = await db.query(
    `SELECT COUNT(DISTINCT e.id) c FROM sys_employee e JOIN sys_employee_post p ON p.employee_id = e.id
      WHERE p.role_id = ? AND e.del_flag = 0 AND e.status = 1`, [r.id])
  console.log(`${r.role_code} | ${r.role_name} | type=${r.role_type} staff=${r.staff_type} scope=${r.data_scope} | 在岗${c.c}`)
}
const [dt] = await db.query("SHOW TABLES LIKE '%duty%'")
console.log("duty tables:", dt.map(r => Object.values(r)[0]).join(", "))
const [cs] = await db.query("SHOW TABLES LIKE '%clinic_source%'")
console.log("clinic_source tables:", cs.map(r => Object.values(r)[0]).join(", "))
await db.end()
