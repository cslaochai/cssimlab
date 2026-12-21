import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const [n] = await db.query("SELECT COUNT(*) c FROM sys_employee_tech_auth")
console.log("tech_auth 总行数：", n[0].c)
const [st] = await db.query("SELECT auth_status, COUNT(*) c FROM sys_employee_tech_auth GROUP BY auth_status")
console.log("按 auth_status：", st.map(r => r.auth_status + "×" + r.c).join(", "))
const [rows] = await db.query(`SELECT employee_id, employee_name, dept_name, auth_category, tech_level, item_scope, valid_from, valid_until
  FROM sys_employee_tech_auth ORDER BY employee_id LIMIT 8`)
console.log("样例：", JSON.stringify(rows, null, 1))
const [lv] = await db.query(`SELECT auth_category, tech_level, COUNT(*) c FROM sys_employee_tech_auth WHERE auth_status=1 GROUP BY auth_category, tech_level ORDER BY auth_category, tech_level`)
console.log("已授权(status=1)：", lv.map(r => "cat" + r.auth_category + "/lv" + r.tech_level + "=" + r.c).join(", ") || "无")
await db.end()
