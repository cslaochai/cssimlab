import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })

const D1 = "2026-12-21", D2 = "2027-01-03"
const warn = []

/* 1) 人力缺口/富余：按 biz_staff_plan_rule 的 min/max 对比每日实际在岗人数 */
const [ruleRows] = await db.query(`SELECT r.org_id, r.org_name, r.staff_type, r.min_staff, r.max_staff,
    r.max_week_hours, r.max_consecutive_work_days, r.max_consecutive_night_days, r.shift_id shift_id0
  FROM biz_staff_plan_rule r WHERE r.del_flag=0 AND r.org_type=1
    AND (r.create_by='ai-roster-setup' OR r.org_id IN (SELECT id FROM sys_department WHERE dept_name IN ('门诊治疗室','门诊输液室')))`)
const [actual] = await db.query(`SELECT org_id, schedule_date, staff_type, shift_id, COUNT(*) n
  FROM biz_schedule WHERE del_flag=0 AND duty_status=1 AND schedule_date BETWEEN ? AND ? GROUP BY org_id, schedule_date, staff_type, shift_id`, [D1, D2])
const aMap = new Map(actual.map((r) => [`${r.org_id}#${r.schedule_date}#${r.staff_type}#${r.shift_id}`, Number(r.n)]))
const days = []
const p2 = (n) => String(n).padStart(2, "0")
const li = (d) => `${d.getFullYear()}-${p2(d.getMonth() + 1)}-${p2(d.getDate())}`
for (let d = new Date(D1 + "T00:00:00"); d <= new Date(D2 + "T00:00:00"); d.setDate(d.getDate() + 1)) days.push(li(d))
for (const r of ruleRows) for (const ds of days) {
  const got = aMap.get(`${r.org_id}#${ds}#${r.staff_type}#${r.shift_id0}`) || 0
  if (got < Number(r.min_staff)) warn.push({ level: 2, type: "STAFF_GAP", dept: r.org_name, date: ds, detail: `岗位${r.staff_type} 应${r.min_staff}人 实${got}人` })
  else if (r.max_staff && got > Number(r.max_staff)) warn.push({ level: 2, type: "STAFF_OVER", dept: r.org_name, date: ds, detail: `岗位${r.staff_type} 上限${r.max_staff} 实${got}` })
}

/* 2) 单周工时 / 连续上班 / 连续夜班 */
const [per] = await db.query(`SELECT b.employee_id, b.employee_name, b.org_name, b.staff_type, b.schedule_date,
    SUM(b.work_minutes) minutes, MAX(b.work_minutes) mx,
    SUM(CASE WHEN s.is_night=1 THEN 1 ELSE 0 END) nights
  FROM biz_schedule b LEFT JOIN biz_shift s ON s.id=b.shift_id
  WHERE b.del_flag=0 AND b.duty_status=1 AND b.schedule_date BETWEEN ? AND ?
  GROUP BY b.employee_id, b.employee_name, b.org_name, b.staff_type, b.schedule_date`, [D1, D2])
const wk = new Map()
for (const r of per) {
  const d = new Date(r.schedule_date + "T00:00:00")
  const wd = d.getDay() === 0 ? 7 : d.getDay()
  const mon = new Date(d); mon.setDate(d.getDate() - (wd - 1))
  const k = `${r.employee_id}#${li(mon)}`
  const o = wk.get(k) || { name: r.employee_name, dept: r.org_name, min: 0, days: new Set() }
  o.min += Number(r.minutes); o.days.add(r.schedule_date); wk.set(k, o)
}
for (const [k, o] of wk) if (o.min > 48 * 60) warn.push({ level: 1, type: "WEEK_HOURS", dept: o.dept, date: k.split("#")[1], detail: `${o.name} 周工时 ${(o.min / 60).toFixed(1)}h > 48h` })

const byEmp = new Map()
for (const r of per) { const a = byEmp.get(r.employee_id) || []; a.push(r.schedule_date); byEmp.set(r.employee_id, a) }
for (const [id, list] of byEmp) {
  const ds = [...new Set(list)].sort()
  let run = 1, nightRun = 0, maxNight = 0
  const nightSet = new Set(per.filter((r) => r.employee_id === id && Number(r.nights) > 0).map((r) => r.schedule_date))
  for (let i = 1; i <= ds.length; i++) {
    const prev = new Date(ds[i - 1] + "T00:00:00"), next = ds[i] ? new Date(ds[i] + "T00:00:00") : null
    if (next && (next - prev) / 86400000 === 1) run++; else { if (run > 5) warn.push({ level: 1, type: "WORK_STREAK", dept: per.find((r) => r.employee_id === id).org_name, date: ds[i - 1], detail: `${per.find((r) => r.employee_id === id).employee_name} 连上 ${run} 天 > 5` }); run = 1 }
  }
  let nr = 0
  for (const d of ds) { if (nightSet.has(d)) { nr++; maxNight = Math.max(maxNight, nr) } else nr = 0 }
  if (maxNight > 2) warn.push({ level: 1, type: "NIGHT_STREAK", dept: per.find((r) => r.employee_id === id).org_name, date: "-", detail: `${per.find((r) => r.employee_id === id).employee_name} 连续夜班 ${maxNight} 天` })
}

/* 3) 漏排：有在编人员但两周内 0 排班的科室 */
const [nosched] = await db.query(`SELECT d.dept_name, COUNT(DISTINCT e.id) ppl
  FROM sys_department d JOIN sys_employee_post p ON p.dept_id=d.id
  JOIN sys_employee e ON e.id=p.employee_id AND e.del_flag=0 AND e.status=1
  WHERE d.del_flag=0 AND NOT EXISTS (SELECT 1 FROM biz_schedule b WHERE b.employee_id=e.id AND b.del_flag=0 AND b.duty_status=1 AND b.schedule_date BETWEEN ? AND ?)
  GROUP BY d.dept_name HAVING ppl>=3 ORDER BY ppl DESC`, [D1, D2])
for (const n of nosched) warn.push({ level: 2, type: "NOT_SCHEDULED", dept: n.dept_name, date: "-", detail: `${n.ppl} 人在编，两周内无人排班` })

const byType = {}
for (const w of warn) (byType[w.type] ||= []).push(w)
console.log(`排班体检 ${D1} ~ ${D2}`)
console.log(`告警(level1)=${warn.filter((w) => w.level === 1).length}  提示(level2)=${warn.filter((w) => w.level === 2).length}\n`)
for (const [t, arr] of Object.entries(byType)) {
  console.log(`■ ${t}  ${arr.length} 条`)
  const seen = new Map()
  for (const w of arr) { const k = w.dept + "|" + w.detail.replace(/[0-9.]+人|[0-9.]+h|连上 [0-9]+ 天|连续夜班 [0-9]+ 天/g, ""); seen.set(k, (seen.get(k) || 0) + 1) }
  for (const a of arr.slice(0, 8)) console.log(`   ${a.dept} ${a.date} ${a.detail}`)
  if (arr.length > 8) console.log(`   …（其余 ${arr.length - 8} 条同类型）`)
  console.log()
}
await db.end()
