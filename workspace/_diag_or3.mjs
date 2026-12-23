import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const [c] = await db.query("SHOW COLUMNS FROM biz_inpatient_operation")
console.log("biz_inpatient_operation 列:", c.map(x => x.Field).join(", "))

const [c2] = await db.query("SHOW COLUMNS FROM sys_operation_room")
console.log("sys_operation_room 列:", c2.map(x => x.Field).join(", "))
const [r] = await db.query("SELECT * FROM sys_operation_room WHERE del_flag=0 LIMIT 3")
console.log(JSON.stringify(r, null, 1))

try {
  const [d] = await db.query(`SELECT operate_date, COUNT(*) n, COUNT(DISTINCT room_id) rooms FROM biz_inpatient_operation
    WHERE operate_date BETWEEN '2026-12-14' AND '2026-12-27' GROUP BY operate_date ORDER BY operate_date`)
  console.log("每日台次/间数:", JSON.stringify(d))
} catch (e) { console.log("按 operate_date 失败:", e.message) }

await db.end()
