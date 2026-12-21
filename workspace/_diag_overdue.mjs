import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
const [rows] = await db.query(`
  SELECT operation_status s, COUNT(*) c, MIN(planned_start_time) mn, MAX(planned_end_time) mx
  FROM biz_operation_apply WHERE DATE(planned_start_time)='2026-12-21'
  GROUP BY operation_status ORDER BY s`)
for (const r of rows) console.log("s" + r.s + " " + r.c + "  " + r.mn + " ~ " + r.mx)
const [over] = await db.query(`
  SELECT operation_room, patient_name, operation_status, planned_start_time, planned_end_time, operation_start_time, operation_end_time
  FROM biz_operation_apply WHERE DATE(planned_start_time)='2026-12-21' AND operation_status IN (1,2)
    AND planned_end_time < NOW() ORDER BY planned_start_time`)
console.log("\n已过计划结束但未收台的：" + over.length)
for (const r of over) console.log("  " + r.operation_room + " " + r.patient_name + " s" + r.operation_status + " 计划 " + r.planned_start_time.toISOString().slice(11,16) + "-" + r.planned_end_time.toISOString().slice(11,16) + " 实际开台 " + (r.operation_start_time ? r.operation_start_time.toISOString().slice(11,16) : "无"))
await db.end()
