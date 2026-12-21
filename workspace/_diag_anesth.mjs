import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const pool = "897001347,897001348,897001349,897001350,897001460,897001461,897001462,897001463,897001470,897001471,897001472,897001473,897001474,897001475,897001476,897001477,897001478,897001479,897001480,897001481,897001482,897001483,897001484,897001485,897001486,897001487,897001488,897001489,897001490,897001491".split(",")
const [a] = await db.query(`SELECT employee_id, employee_name, tech_level FROM sys_employee_tech_auth WHERE auth_status=2 AND auth_category=3`)
const map = new Map(a.map(r => [String(r.employee_id), r]))
console.log("池内已有麻醉授权：", pool.filter(id => map.has(id)).map(id => id + "→lv" + map.get(id).tech_level).join(", ") || "无")
console.log("池内无授权：", pool.filter(id => !map.has(id)).length + " 人")
console.log("表内麻醉授权但有术式范围的：", a.filter(r => true).length)
// 今日已排台的麻醉是谁
const [t] = await db.query(`SELECT anesthetist_id, anesthetist_name, COUNT(*) c FROM biz_operation_apply WHERE operation_status>=1 AND DATE(planned_start_time)='2026-12-21' GROUP BY anesthetist_id, anesthetist_name`)
console.log("今日台次麻醉：", t.map(r => r.anesthetist_name + "(" + r.anesthetist_id + ")").join(", "))
await db.end()
