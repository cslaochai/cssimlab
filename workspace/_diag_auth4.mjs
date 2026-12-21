import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const [lv] = await db.query(`SELECT auth_category, tech_level, COUNT(*) c FROM sys_employee_tech_auth WHERE auth_status=2 GROUP BY auth_category, tech_level ORDER BY auth_category, tech_level`)
console.log("已授权(status=2) 分布：", lv.map(r => "cat" + r.auth_category + " lv" + r.tech_level + "×" + r.c).join(" | "))

const [sur] = await db.query(`SELECT dept_id, dept_name, MAX(tech_level) maxlv, COUNT(*) c FROM sys_employee_tech_auth
 WHERE auth_status=2 AND auth_category=1 GROUP BY dept_id, dept_name ORDER BY dept_id`)
console.log("\n手术授权(cat=1) 按科室：")
for (const r of sur) console.log(`  ${r.dept_id} ${r.dept_name}  最高=${r.maxlv} 人数=${r.c}`)

const [an] = await db.query(`SELECT employee_id, employee_name, dept_name, tech_level FROM sys_employee_tech_auth
 WHERE auth_status=2 AND auth_category=3 ORDER BY tech_level DESC LIMIT 40`)
console.log("\n麻醉授权(cat=3) 样例（按等级降序）：", an.map(r => r.employee_name + "(" + r.employee_id + ")lv" + r.tech_level).join(", "))
await db.end()
