import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
const [t] = await db.query(`
  SELECT operation_room, COUNT(*) c, SUM(operation_status=3) done FROM biz_operation_apply
  WHERE DATE(planned_start_time)='2026-12-21' AND operation_status IN (1,2,3)
  GROUP BY operation_room ORDER BY operation_room+0`)
console.log("今日按间：", t.map(r => r.operation_room.replace("手术间","") + "=" + r.c + "(完成" + r.done + ")").join(" "))
const [sum] = await db.query(`SELECT operation_status s, COUNT(*) c FROM biz_operation_apply WHERE DATE(planned_start_time)='2026-12-21' GROUP BY operation_status`)
console.log("今日状态：", sum.map(r => "s" + r.s + "=" + r.c).join(" "))
const [probe] = await db.query(`SELECT id, patient_name, operation_status, schedule_remark FROM biz_operation_apply WHERE apply_doctor_name IS NOT NULL AND remark LIKE '%走查%' OR schedule_remark LIKE '%走查%'`)
console.log("走查单：", JSON.stringify(probe))
await db.end()
