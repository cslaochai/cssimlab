import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const DEPTS = { 19580013: "普通外科", 19580014: "骨科", 19580020: "肝胆外科", 19580017: "泌尿外科", 19580087: "甲乳外科", 19580016: "心胸外科", 19580088: "肛肠外科", 19580015: "神经外科", 19580018: "烧伤整形外科", 19580019: "血管外科", 19580060: "肿瘤外科", 19580027: "小儿外科" }
const ids = Object.keys(DEPTS).map(Number)

const [rows] = await db.query(
  "SELECT a.admission_id, a.dept_id, a.admit_time, a.admit_status, p.patient_name, p.gender, p.age, a.diagnosis, a.admit_diagnosis_name " +
  "FROM biz_admission a LEFT JOIN biz_patient p ON p.id = a.patient_id " +
  "WHERE a.del_flag = 0 AND a.dept_id IN (" + ids.join(",") + ") ORDER BY a.dept_id, a.admit_time")

const byDept = {}
for (const r of rows) { (byDept[r.dept_id] ||= []).push(r) }

console.log("科室 | 在院(admit_status=1) | 合计")
for (const id of ids) {
  const l = byDept[id] || []
  const w = l.filter(r => Number(r.admit_status) === 1)
  console.log(DEPTS[id] + "(" + id + ")  在院=" + w.length + "  合计=" + l.length)
}

const fmt = (t) => t ? new Date(t).toISOString().slice(0, 16).replace("T", " ") : "-"
console.log("\n===== 在院患者明细（老→新） =====")
for (const id of ids) {
  const w = (byDept[id] || []).filter(r => Number(r.admit_status) === 1)
  console.log("\n[" + DEPTS[id] + "] " + w.length + " 人")
  if (!w.length) continue
  for (const r of w) {
    const g = r.gender === 1 ? "男" : r.gender === 2 ? "女" : "?"
    console.log("  " + r.patient_name + " " + g + " " + (r.age ?? "?") + "岁 | 入院 " + fmt(r.admit_time) + " | 诊断=" + (r.diagnosis || "-") + " | 入院诊断=" + (r.admit_diagnosis_name || "-"))
  }
}

const [ops] = await db.query(
  "SELECT id, admission_id, patient_name, apply_dept_id, planned_operation_name, operation_room, planned_start_time, planned_end_time, operation_status, create_time " +
  "FROM biz_operation_apply WHERE del_flag = 0 AND create_time >= DATE_SUB(CURDATE(), INTERVAL 2 DAY) ORDER BY id DESC LIMIT 300")
console.log("\n===== 近3天手术申请 count=" + ops.length + " =====")
for (const o of ops) {
  console.log("  #" + o.id + " " + o.patient_name + " " + o.planned_operation_name + " room=" + (o.operation_room || "-") + " " + fmt(o.planned_start_time) + "~" + fmt(o.planned_end_time) + " status=" + o.operation_status + " 创建=" + fmt(o.create_time))
}

await db.end()
