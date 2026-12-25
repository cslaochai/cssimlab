import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
const [g] = await db.query(`SELECT auth_category, tech_level, 
   SUM(item_scope IS NULL OR item_scope='') blank, SUM(item_scope IS NOT NULL AND item_scope<>'') scoped, COUNT(*) total
   FROM sys_employee_tech_auth WHERE auth_status=2 GROUP BY auth_category, tech_level ORDER BY auth_category, tech_level`)
for (const r of g) console.log("cat" + r.auth_category + " L" + r.tech_level + "  空白" + r.blank + "  限项" + r.scoped + "  共" + r.total)
const [s] = await db.query(`SELECT employee_name, auth_category, tech_level, item_scope FROM sys_employee_tech_auth WHERE auth_status=2 AND item_scope<>'' LIMIT 5`)
console.log("\n限项样例：", JSON.stringify(s))
await db.end()
