import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })

const BY = "ai-roster-setup"
const DRY = process.argv.includes("--dry")
const D1 = new Date("2026-12-21T00:00:00"), D2 = new Date("2027-01-03T00:00:00")
const SH_MAIN = "890000000000000012"  // 护理主班 08:00-17:30 570
const SH_DAY = "890000000000000011"   // 护理白班 08:00-16:00 480
const PER_DAY = { main: 1, day: 4 }   // 每天 5 人在岗（原配置只有 1+1）
const localIso = (d) => { const p = (n) => String(n).padStart(2, "0"); return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}` }
const wd = (d) => { const x = d.getDay(); return x === 0 ? 7 : x }

const [[{ m }]] = await db.query(`SELECT IFNULL(MAX(id),0) m FROM biz_schedule`)
let nextId = BigInt(m) + 1n
let total = 0
const report = []

await db.beginTransaction()
try {
  for (const dept of ["门诊治疗室", "门诊输液室"]) {
    const [[dp]] = await db.query(`SELECT id FROM sys_department WHERE dept_name=? AND del_flag=0 LIMIT 1`, [dept])
    const [ppl] = await db.query(`SELECT DISTINCT e.id, e.emp_code, e.emp_name,
        MAX(CASE WHEN r.role_code='10021' THEN 1 ELSE 0 END) is_head
      FROM sys_employee_post p JOIN sys_employee e ON e.id=p.employee_id AND e.del_flag=0 AND e.status=1
      JOIN sys_role r ON r.id=p.role_id WHERE p.dept_id=? GROUP BY e.id, e.emp_code, e.emp_name`, [dp.id])
    const head = ppl.find((p) => Number(p.is_head) === 1)
    const nurses = ppl.filter((p) => Number(p.is_head) !== 1).sort((a, b) => String(a.emp_code).localeCompare(String(b.emp_code)))
    if (!DRY) await db.query(`DELETE FROM biz_schedule WHERE org_id=? AND schedule_date BETWEEN ? AND ?`, [dp.id, localIso(D1), localIso(D2)])
    const wkCnt = new Map()
    let rows = 0
    for (let d = new Date(D1); d <= D2; d.setDate(d.getDate() + 1)) {
      const ds = localIso(d), wkd = wd(d)
      const wk = localIso(new Date(d.getFullYear(), d.getMonth(), d.getDate() - (wkd - 1)))
      const isWorkday = wkd <= 5
      // 主班：工作日护士长，周末由护士轮
      let mainPick = null
      if (isWorkday && head) mainPick = head
      else {
        const cand = [...ppl].filter((p) => (wkCnt.get(wk + "#" + p.id) || 0) < 5).sort((a, b) => (wkCnt.get(wk + "#" + a.id) || 0) - (wkCnt.get(wk + "#" + b.id) || 0))
        mainPick = cand[0] || null
      }
      const used = new Set([mainPick?.id])
      const dayPicks = []
      const pool = [...nurses, head].filter((p) => p && p.id !== mainPick?.id)
      const sorted = pool.filter((p) => (wkCnt.get(wk + "#" + p.id) || 0) < 5).sort((a, b) => (wkCnt.get(wk + "#" + a.id) || 0) - (wkCnt.get(wk + "#" + b.id) || 0))
      for (const p of sorted) { if (dayPicks.length >= PER_DAY.day) break; if (!used.has(p.id)) { dayPicks.push(p); used.add(p.id) } }
      const assign = []
      if (mainPick) assign.push({ p: mainPick, shift: SH_MAIN, st: "08:00", et: "17:30", min: 570 })
      for (const p of dayPicks) assign.push({ p, shift: SH_DAY, st: "08:00", et: "16:00", min: 480 })
      for (const a of assign) {
        if (!DRY) await db.query(`INSERT INTO biz_schedule (id, schedule_date, week_day, org_type, org_id, org_name, dept_id, dept_name,
          employee_id, emp_code, employee_name, employee_post_id, staff_type, shift_id, start_time, end_time,
          duty_status, publish_status, attend_mode, clinic_flag, work_minutes, schedule_source, create_by, update_by, del_flag, remark)
          VALUES (?,?,?,1,?,?,?,?,?,?,?,?,2,?,?,?,1,2,1,1,?,2,?,?,0,?)`,
          [nextId.toString(), ds, wkd, dp.id, dept, dp.id, dept, a.p.id, a.p.emp_code, a.p.emp_name, null,
            a.shift, a.st, a.et, a.min, BY, BY, "门诊护理按每人每周5班重铺"])
        nextId += 1n; rows++; total++
        wkCnt.set(wk + "#" + a.p.id, (wkCnt.get(wk + "#" + a.p.id) || 0) + 1)
      }
      // 休班占位：当天未排的人记 duty_status=2
      if (!DRY) for (const p of ppl) {
        if (used.has(p.id)) continue
        await db.query(`INSERT INTO biz_schedule (id, schedule_date, week_day, org_type, org_id, org_name, dept_id, dept_name,
          employee_id, emp_code, employee_name, staff_type, shift_id, duty_status, publish_status, attend_mode, clinic_flag, work_minutes, schedule_source, create_by, update_by, del_flag, remark)
          VALUES (?,?,?,1,?,?,?,?,?,?,?,2,0,2,2,1,1,0,2,?,?,0,?)`,
          [nextId.toString(), ds, wkd, dp.id, dept, dp.id, dept, p.id, p.emp_code, p.emp_name, BY, BY, "休"])
        nextId += 1n; total++
      }
    }
    const perPerson = {}
    for (const p of ppl) perPerson[p.emp_name] = [...wkCnt.entries()].filter(([k]) => k.endsWith("#" + p.id)).map(([, v]) => v)
    report.push({ dept, people: ppl.length, head: head?.emp_name, rows, perPerson })
  }
  if (DRY) { await db.rollback(); console.log("[DRY] 回滚") } else { await db.commit(); console.log("✔ 已提交") }
} catch (e) { await db.rollback(); console.error("✘", e.message); process.exit(1) }

for (const r of report) {
  console.log(`\n【${r.dept}】${r.people} 人，护士长=${r.head}，写入 ${r.rows} 行（含休息占位）`)
  console.log("  每人每周班次数: " + Object.entries(r.perPerson).map(([n, v]) => `${n}=${v.join("/")}`).join("  "))
}
await db.end()
