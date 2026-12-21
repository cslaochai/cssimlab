import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const [cols] = await db.query("SHOW COLUMNS FROM biz_operation_apply")
console.log(cols.map(c => c.Field + ":" + c.Type).join(" | "))

const [a] = await db.query("SELECT operation_status, COUNT(*) n FROM biz_operation_apply WHERE del_flag=0 GROUP BY operation_status")
console.log("\n状态分布：", a.map(r => r.operation_status + "=" + r.n).join(", "))

const [b] = await db.query("SELECT planned_date, operation_status, COUNT(*) n FROM biz_operation_apply WHERE del_flag=0 AND create_time >= DATE_SUB(CURDATE(), INTERVAL 1 DAY) GROUP BY planned_date, operation_status ORDER BY planned_date DESC")
console.log("\n近1天 按planned_date×状态：")
for (const r of b) console.log("  planned_date=" + (r.planned_date ? new Date(r.planned_date).toISOString().slice(0,10) : "NULL") + " status=" + r.operation_status + " n=" + r.n)

const [c] = await db.query("SELECT create_by, COUNT(*) n FROM biz_operation_apply WHERE del_flag=0 AND create_time >= CURDATE() GROUP BY create_by")
console.log("\n今天创建者：")
for (const r of c) console.log("  " + r.create_by + " -> " + r.n)

const [d] = await db.query("SELECT apply_dept_id, COUNT(*) n FROM biz_operation_apply WHERE del_flag=0 AND create_time >= CURDATE() GROUP BY apply_dept_id")
console.log("\n今天申请科室：")
for (const r of d) console.log("  " + r.apply_dept_id + " -> " + r.n)

await db.end()
