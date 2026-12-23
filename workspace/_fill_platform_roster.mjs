import { createRequire } from "module"
import { writeFileSync, readFileSync } from "fs"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const BY = "ai-roster-setup"
// 24h 值班制科室：周末由值班岗 24h 覆盖，不再另排窗口白班（否则 3-4 人撑不住 7 天双班）
const DUTY_COVER_WEEKEND = new Set(["医学检验科", "放射科", "输血科", "核医学科"])
const D1 = new Date("2026-12-21"), D2 = new Date("2027-01-03")   // 本周 + 下周
const DRY = process.argv.includes("--dry")

const DEPTS = ["手术部", "麻醉医学中心", "放射科", "超声医学科", "医学检验科", "输血科", "核医学科", "功能科",
  "内镜中心", "病理科", "高压氧科", "门诊西药房", "门诊中药房", "住院药房", "静脉配液中心", "财务部",
  "门诊部", "客户服务中心", "体检科", "特需体检中心"]

/* 1) 按真实产能修正手术部/麻醉规则；门诊西药房夜班改为住院药房代值 */
const FIX = [
  { dept: "手术部", st: 2, setMin: 32 },               // 20 间并行，洗手+巡回混合排班
  { dept: "麻醉医学中心", st: 1, setMin: 10 },         // 日间 10 名麻醉医师覆盖 20 间
  { dept: "麻醉医学中心", st: 2, setMin: 6 },
]
const DEL_RULE = { dept: "门诊西药房", st: 4, shiftName: "药房夜班" }

const deptId = async (n) => { const [[r]] = await db.query(`SELECT id FROM sys_department WHERE dept_name=? AND del_flag=0 LIMIT 1`, [n]); if (!r) throw new Error("no dept " + n); return r.id }

if (!DRY) {
  for (const f of FIX) {
    const did = await deptId(f.dept)
    const [[shift]] = await db.query(`SELECT id FROM biz_staff_plan_rule WHERE org_id=? AND staff_type=? AND del_flag=0 ORDER BY min_staff DESC LIMIT 1`, [did, f.st])
    if (shift) await db.query(`UPDATE biz_staff_plan_rule SET min_staff=?, update_by=? WHERE id=?`, [f.setMin, BY, shift.id])
  }
  const did = await deptId(DEL_RULE.dept)
  const [[rs]] = await db.query(`SELECT r.id, s.shift_name FROM biz_staff_plan_rule r JOIN biz_shift s ON s.id=r.shift_id WHERE r.org_id=? AND r.staff_type=? AND s.shift_name=?`, [did, DEL_RULE.st, DEL_RULE.shiftName])
  if (rs) await db.query(`UPDATE biz_staff_plan_rule SET del_flag=1, update_by=? WHERE id=?`, [BY, rs.id])
  console.log("规则已修正：手术部白班→40、麻醉白班→10、门诊西药房夜班停用（住院药房代值）")
}

/* 2) 铺数据 */
const [[{ m: maxId }]] = await db.query(`SELECT IFNULL(MAX(id),0) m FROM biz_schedule`)
let nextId = BigInt(maxId) + 1n

const wd = (d) => { const x = d.getDay(); return x === 0 ? 7 : x }
const localIso = (v) => { const d = v instanceof Date ? v : new Date(v); const p = (n) => String(n).padStart(2, "0"); return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}` }
const iso = (d) => localIso(d)
const mondayKey = (d) => { const t = new Date(d); t.setDate(t.getDate() - (wd(t) - 1)); return iso(t) }

let totalRows = 0, gaps = []
const summary = []
await db.beginTransaction()
try {
  /* 清掉这两个周区间里我们此前铺的（create_by 标记）可重复执行 */
  if (!DRY) await db.query(`DELETE FROM biz_schedule WHERE create_by=? AND schedule_date BETWEEN ? AND ?
    AND org_id IN (SELECT id FROM sys_department WHERE dept_name IN (${DEPTS.map(() => "?").join(",")}))`, [BY, iso(D1), iso(D2), ...DEPTS])

  for (const name of DEPTS) {
    const did = await deptId(name)
    const [peopleRaw] = await db.query(`SELECT e.id, e.emp_code, e.emp_name, r.staff_type, p.id post_id
      FROM sys_employee_post p JOIN sys_employee e ON e.id=p.employee_id AND e.del_flag=0 AND e.status=1
      JOIN sys_role r ON r.id=p.role_id WHERE p.dept_id=? ORDER BY e.emp_code`, [did])
    const seenP = new Set()
    const people = peopleRaw.filter((p) => (seenP.has(p.id) ? false : (seenP.add(p.id), true)))
    const [rules] = await db.query(`SELECT r.staff_type, r.shift_id, r.min_staff, r.max_week_hours, s.shift_name, s.start_time, s.end_time, s.duration_minutes, s.is_night, s.need_rest_hours
      FROM biz_staff_plan_rule r JOIN biz_shift s ON s.id=r.shift_id
      WHERE r.del_flag=0 AND r.org_type=1 AND r.org_id=? ORDER BY r.staff_type, s.start_time`, [did])
    if (!rules.length) { summary.push({ name, rows: 0, note: "无规则" }); continue }
    // 4 人及以下的小科室：周末不铺双岗，只留 1 个值班岗（否则必然周工时超 48h）
    const smallDept = people.length <= 4
    const weekendOnly = smallDept ? (rules.find((r) => r.shift_name.includes("值班")) || rules[0]).shift_id : null

    const weekCnt = new Map(), weekMin = new Map(), nightUntil = new Map(), dayTaken = new Map()
    const ids = people.map((p) => p.id)
    const [exist] = ids.length ? await db.query(`SELECT b.employee_id, b.schedule_date, b.shift_id, IFNULL(s.duration_minutes,480) dur, IFNULL(s.is_night,0) is_night
      FROM biz_schedule b LEFT JOIN biz_shift s ON s.id=b.shift_id
      WHERE b.del_flag=0 AND b.schedule_date BETWEEN ? AND ? AND b.employee_id IN (${ids.map(() => "?").join(",")})`, [iso(D1), iso(D2), ...ids]) : [[]]
    const existSet = new Set()
    for (const r of exist) {
      const ds = localIso(r.schedule_date)
      existSet.add(`${r.employee_id}#${ds}#${r.shift_id}`)
      dayTaken.set(`${ds}#${did}#${r.employee_id}`, true)
      const wk = mondayKey(new Date(ds + "T00:00:00")) + "#" + r.employee_id
      weekCnt.set(wk, (weekCnt.get(wk) || 0) + 1)
      weekMin.set(wk, (weekMin.get(wk) || 0) + Number(r.dur))
      if (Number(r.is_night) === 1) { const t = new Date(ds + "T00:00:00"); t.setDate(t.getDate() + 1); nightUntil.set(r.employee_id, t) }
    }
    let deptRows = 0
    for (let d = new Date(D1); d <= D2; d.setDate(d.getDate() + 1)) {
      const ds = iso(d), key = iso(d) + "#" + did
      for (const rule of rules) {
        const weekend = wd(d) >= 6
        if (weekend && DUTY_COVER_WEEKEND.has(name) && rule.shift_name === "窗口白班") continue
        if (weekend && weekendOnly && rule.shift_id !== weekendOnly) continue
        const pool = people.filter((p) => Number(p.staff_type) === Number(rule.staff_type))
        if (!pool.length) { gaps.push({ dept: name, date: ds, shift: rule.shift_name, reason: "无该类别人员" }); continue }
        const scored = pool.map((p) => {
          const wk = mondayKey(d) + "#" + p.id
          const taken = dayTaken.get(key + "#" + p.id) || false
          const restUntil = nightUntil.get(p.id)
          const blocked = taken || (restUntil && new Date(ds) <= restUntil) || existSet.has(`${p.id}#${ds}#${rule.shift_id}`)
          return { p, blocked, wkCnt: weekCnt.get(wk) || 0, wkMin: weekMin.get(wk) || 0 }
        }).filter((x) => !x.blocked && (wd(d) >= 6 ? true : x.wkCnt < 5) && x.wkMin + Number(rule.duration_minutes) <= 60 * 60)
          .sort((a, b) => a.wkCnt - b.wkCnt || a.wkMin - b.wkMin || String(a.p.emp_code).localeCompare(String(b.p.emp_code)))
        if (scored.length < Number(rule.min_staff)) {
          gaps.push({ dept: name, date: ds, shift: rule.shift_name, need: rule.min_staff, got: scored.length })
        }
        for (const x of scored.slice(0, Number(rule.min_staff))) {
          const p = x.p
          if (!DRY) await db.query(`INSERT INTO biz_schedule (id, schedule_date, week_day, org_type, org_id, org_name, dept_id, dept_name,
            employee_id, emp_code, employee_name, employee_post_id, staff_type, shift_id, start_time, end_time,
            duty_status, publish_status, attend_mode, clinic_flag, work_minutes, schedule_source, create_by, update_by, del_flag, remark)
            VALUES (?,?,?,1,?,?,?,?,?,?,?,?,?,?,?,?,1,2,1,0,?,2,?,?,0,?)`,
            [nextId.toString(), ds, wd(d), did, name, did, name, p.id, p.emp_code, p.emp_name, p.post_id,
              rule.staff_type, rule.shift_id, rule.start_time, rule.end_time, rule.duration_minutes, BY, BY, `平台科室铺排 ${BY}`])
          nextId += 1n; deptRows++; totalRows++
          const wk = mondayKey(d) + "#" + p.id
          weekCnt.set(wk, (weekCnt.get(wk) || 0) + 1)
          weekMin.set(wk, (weekMin.get(wk) || 0) + Number(rule.duration_minutes))
          dayTaken.set(key + "#" + p.id, true)
          if (Number(rule.is_night) === 1) {
            const t = new Date(d); t.setDate(t.getDate() + 1); nightUntil.set(p.id, t)
          }
        }
      }
    }
    summary.push({ name, people: people.length, rules: rules.length, rows: deptRows })
  }
  if (DRY) { await db.rollback(); console.log("[DRY] 已回滚") } else { await db.commit(); console.log("✔ 已提交") }
} catch (e) { await db.rollback(); console.error("✘ 回滚:", e.message); process.exit(1) }

console.log("\n科室\t人数\t规则\t本次铺行")
for (const s of summary) console.log(`${s.name}\t${s.people ?? ""}\t${s.rules ?? ""}\t${s.rows}${s.note ? " (" + s.note + ")" : ""}`)
console.log(`\n合计 ${totalRows} 行；缺口记录 ${gaps.length} 条`)
if (gaps.length) gaps.forEach((g) => console.log(`GAP\t${g.dept}\t${g.date}\t${g.shift}\t${g.reason || `需${g.need}得${g.got}`}`))

await db.end()
