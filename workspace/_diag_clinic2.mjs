import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const [o] = await db.query(`SELECT org_type, org_id, org_name, COUNT(*) c, MIN(schedule_date) f, MAX(schedule_date) l FROM biz_schedule WHERE schedule_date >= '2026-12-14' AND del_flag = 0 GROUP BY org_type, org_id, org_name ORDER BY c DESC LIMIT 60`)
for (const r of o) console.log(r.org_type, r.org_id, r.org_name, r.c, r.f, r.l)

console.log("---- post 列 ----")
const [pc] = await db.query("SHOW COLUMNS FROM sys_employee_post")
console.log(pc.map(x => x.Field).join(","))

await db.end()
