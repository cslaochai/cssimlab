import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const [c] = await db.query("SELECT create_by, apply_doctor_name, COUNT(*) n FROM biz_operation_apply WHERE del_flag=0 AND create_time >= CURDATE() GROUP BY create_by, apply_doctor_name")
console.log("今天创建者 × 申请人：")
for (const r of c) console.log("  create_by=" + r.create_by + " applyDoctor=" + r.apply_doctor_name + " -> " + r.n)

const [d] = await db.query("SELECT apply_dept_id, apply_dept_name, COUNT(*) n FROM biz_operation_apply WHERE del_flag=0 AND create_time >= CURDATE() GROUP BY apply_dept_id, apply_dept_name")
console.log("\n今天申请科室：")
for (const r of d) console.log("  " + r.apply_dept_id + " " + r.apply_dept_name + " -> " + r.n)

const [e] = await db.query("SELECT id, patient_name, planned_operation_name, operation_status, approval_status, schedule_stage, operation_room, planned_start_time, planned_end_time, operation_start_time, operation_end_time FROM biz_operation_apply WHERE del_flag=0 AND operation_status IN (1,2) ORDER BY id DESC")
console.log("\nstatus=1/2 的单：")
for (const r of e) console.log("  #" + r.id + " " + r.patient_name + " " + r.planned_operation_name + " status=" + r.operation_status + " approval=" + r.approval_status + " stage=" + r.schedule_stage + " room=" + r.operation_room + " plan=" + r.planned_start_time + "~" + r.planned_end_time)

const [f] = await db.query("SELECT DATE(planned_start_time) d, COUNT(*) n FROM biz_operation_apply WHERE del_flag=0 AND planned_start_time IS NOT NULL GROUP BY DATE(planned_start_time) ORDER BY d DESC LIMIT 10")
console.log("\n按计划日期统计：")
for (const r of f) console.log("  " + new Date(r.d).toISOString().slice(0,10) + " -> " + r.n)

await db.end()
