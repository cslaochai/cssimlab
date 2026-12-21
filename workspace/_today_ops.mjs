import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const ST = { 0: "待排", 1: "已排(占位)", 2: "术前核对", 3: "已完成", 4: "取消" }
const [rows] = await db.query(
 "SELECT id, patient_name, apply_dept_name, planned_operation_name, operation_level, operation_room, planned_start_time, planned_end_time, operation_start_time, operation_end_time, operation_status, approval_status, schedule_stage " +
 "FROM biz_operation_apply WHERE del_flag=0 AND DATE(planned_start_time)='2026-12-21' ORDER BY planned_start_time, operation_room")
console.log("今日已排台次：" + rows.length)
const byRoom = {}
for (const r of rows) {
  const room = r.operation_room || "未定"
  ;(byRoom[room] ||= []).push(r)
}
for (const room of Object.keys(byRoom).sort((a,b)=>parseInt(a)-parseInt(b))) {
  const list = byRoom[room]
  console.log("\n" + room + "  " + list.length + " 台")
  for (const r of list) {
    const t = (x) => x ? new Date(x).toTimeString().slice(0,5) : "--:--"
    console.log("  " + t(r.planned_start_time) + "-" + t(r.planned_end_time) + "  " + (r.patient_name||"") + "  " + (r.apply_dept_name||"") + "  " + (r.planned_operation_name||"") + "  [" + (ST[r.operation_status]||r.operation_status) + "]")
  }
}

const [pending] = await db.query("SELECT COUNT(*) n FROM biz_operation_apply WHERE del_flag=0 AND operation_status=0")
console.log("\n全院待排(0)总数：" + pending[0].n)
const [todayPending] = await db.query("SELECT COUNT(*) n FROM biz_operation_apply WHERE del_flag=0 AND operation_status=0 AND create_time>=CURDATE()")
console.log("今日新建待排：" + todayPending[0].n)
await db.end()
