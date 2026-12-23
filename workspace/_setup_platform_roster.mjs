import { createRequire } from "module"
import { writeFileSync } from "fs"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const BY = "ai-roster-setup"
const STAMP = "2026-12-23"

/* 先按名字解析班次 id，避免写死 */
const shiftId = async (name, scope) => {
  const [[r]] = await db.query(`SELECT id FROM biz_shift WHERE del_flag=0 AND shift_name=? AND use_scope=?`, [name, scope])
  if (!r) throw new Error(`班次不存在: ${name} scope=${scope}`)
  return r.id
}
console.log("---- 护理册班次 ----")
const [nur] = await db.query(`SELECT id, shift_name, start_time, end_time, duration_minutes FROM biz_shift WHERE del_flag=0 AND use_scope=2`)
console.log(JSON.stringify(nur, null, 1))
console.log("---- 通用册班次 ----")
const [gen] = await db.query(`SELECT id, shift_name, apply_staff_type FROM biz_shift WHERE del_flag=0 AND use_scope=4`)
console.log(JSON.stringify(gen, null, 1))

const NUR_BAI = (nur.find(x => x.shift_name.includes("白班")) || {}).id
const GEN_DOC_DAY = (gen.find(x => x.shift_name === "医师值班白班") || {}).id
const GEN_DOC_NIGHT = (gen.find(x => x.shift_name === "医师值班夜班") || {}).id
console.log({ NUR_BAI, GEN_DOC_DAY, GEN_DOC_NIGHT })

/* 按工号解析员工 */
const empId = async (code) => {
  const [[r]] = await db.query(`SELECT id, emp_name FROM sys_employee WHERE emp_code=? AND del_flag=0`, [code])
  if (!r) throw new Error(`员工不存在: ${code}`)
  return r.id
}

const SCHEDULERS = [
  { dept: "19580109", deptName: "手术部", code: "E930007", name: "高淑敏", role: "手术室护士（资深）", reason: "无护士长，取工号最早的资深手术室护士" },
  { dept: "19580039", deptName: "麻醉医学中心", code: "E630001", name: "顾承泽", role: "科主任", reason: "本科科主任，名实相符" },
  { dept: "19580036", deptName: "放射科", code: "E437001", name: "李志政", role: "放射诊断医师", reason: "无科主任，取诊断组工号最早者" },
  { dept: "19580037", deptName: "超声医学科", code: "E442001", name: "高美燕", role: "医生", reason: "原 dept_leader 指向消化内科医生，改用本科工号最早者" },
  { dept: "19580035", deptName: "医学检验科", code: "E433001", name: "岑珍璐", role: "检验技师", reason: "原 dept_leader 指向消化内科医生，改用本科工号最早技师" },
  { dept: "19580043", deptName: "门诊西药房", code: "E481001", name: "杨素芬", role: "药剂师", reason: "取本科工号最早药剂师" },
  { dept: "19580044", deptName: "门诊中药房", code: "E489001", name: "邓荣东", role: "药剂师", reason: "取本科工号最早药剂师" },
  { dept: "19580045", deptName: "住院药房", code: "E485001", name: "肖金云", role: "药剂师", reason: "取本科工号最早药剂师" },
  { dept: "19580072", deptName: "体检科", code: "E419001", name: "薛秀蓉", role: "医生", reason: "取本科工号最早医生" },
  { dept: "19580073", deptName: "特需体检中心", code: "E424001", name: "胡建贵", role: "医生", reason: "取本科工号最早医生" },
  { dept: "19580095", deptName: "客户服务中心", code: "E610001", name: "张敏晴", role: "客服专员", reason: "客服组内工号最早者" },
  { dept: "19580096", deptName: "门诊部", code: "E529001", name: "许霜", role: "前台导诊", reason: "导诊组工号最早者" },
]

const rules = [
  { org: "19580109", name: "手术部", staffType: 2, shift: NUR_BAI, min: 2, maxWeek: 48 },
  { org: "19580039", name: "麻醉医学中心", staffType: 1, shift: GEN_DOC_DAY, min: 1, maxWeek: 48 },
  { org: "19580039", name: "麻醉医学中心", staffType: 1, shift: GEN_DOC_NIGHT, min: 1, maxWeek: 48 },
  { org: "19580039", name: "麻醉医学中心", staffType: 2, shift: NUR_BAI, min: 1, maxWeek: 48 },
  { org: "19580036", name: "放射科", staffType: 3, shift: "896730000000000110", min: 1, maxWeek: 48 },
  { org: "19580036", name: "放射科", staffType: 1, shift: GEN_DOC_DAY, min: 1, maxWeek: 48 },
  { org: "19580037", name: "超声医学科", staffType: 3, shift: "896730000000000106", min: 1, maxWeek: 48 },
  { org: "19580037", name: "超声医学科", staffType: 1, shift: "896730000000000106", min: 1, maxWeek: 48 },
  { org: "19580035", name: "医学检验科", staffType: 3, shift: "896730000000000110", min: 1, maxWeek: 48 },
  { org: "19580035", name: "医学检验科", staffType: 3, shift: "896730000000000106", min: 1, maxWeek: 48 },
  { org: "19580043", name: "门诊西药房", staffType: 4, shift: "896730000000000106", min: 2, maxWeek: 48 },
  { org: "19580043", name: "门诊西药房", staffType: 4, shift: "896730000000000109", min: 1, maxWeek: 48 },
  { org: "19580044", name: "门诊中药房", staffType: 4, shift: "896730000000000106", min: 1, maxWeek: 48 },
  { org: "19580045", name: "住院药房", staffType: 4, shift: "896730000000000106", min: 1, maxWeek: 48 },
  { org: "19580045", name: "住院药房", staffType: 4, shift: "896730000000000109", min: 1, maxWeek: 48 },
  { org: "19580072", name: "体检科", staffType: 1, shift: "896730000000000106", min: 1, maxWeek: 48 },
  { org: "19580072", name: "体检科", staffType: 2, shift: "896730000000000106", min: 1, maxWeek: 48 },
  { org: "19580072", name: "体检科", staffType: 6, shift: "896730000000000106", min: 1, maxWeek: 48 },
  { org: "19580073", name: "特需体检中心", staffType: 1, shift: "896730000000000106", min: 1, maxWeek: 48 },
  { org: "19580073", name: "特需体检中心", staffType: 6, shift: "896730000000000106", min: 1, maxWeek: 48 },
  { org: "19580095", name: "客户服务中心", staffType: 6, shift: "896730000000000106", min: 1, maxWeek: 48 },
  { org: "19580096", name: "门诊部", staffType: 6, shift: "896730000000000106", min: 2, maxWeek: 48 },
]

/* 解析员工 id */
for (const s of SCHEDULERS) s.emp = await empId(s.code)
console.log("\n排班员解析：")
for (const s of SCHEDULERS) console.log(`${s.deptName} ${s.name}(${s.code}) -> ${s.emp}`)

/* --- 干跑：dry run --- */
const DRY = process.argv.includes("--dry")
if (DRY) { console.log("\n[DRY RUN] 不写库"); await db.end(); process.exit(0) }

let ok = 0, skip = 0
const inserted = { shifts: [], posts: [], rules: [] }
const SHIFTS = [
  { id: "896730000000000106", name: "窗口白班", code: "WD", short: "窗", color: "#409EFF", start: "08:00", end: "17:30", cross: 0, night: 0, rest: 0, dur: 570, st: 3, stype: null },
  { id: "896730000000000107", name: "窗口延时班", code: "WE", short: "延", color: "#67C23A", start: "17:30", end: "21:00", cross: 0, night: 0, rest: 0, dur: 210, st: 2, stype: null },
  { id: "896730000000000108", name: "窗口夜班", code: "WN", short: "窗夜", color: "#909399", start: "21:00", end: "08:00", cross: 1, night: 1, rest: 16, dur: 660, st: 4, stype: null },
  { id: "896730000000000109", name: "药房夜班", code: "PN", short: "药夜", color: "#B88230", start: "16:45", end: "08:00", cross: 1, night: 1, rest: 16, dur: 915, st: 4, stype: 4 },
  { id: "896730000000000110", name: "医技值班", code: "TV", short: "值", color: "#F56C6C", start: "08:00", end: "08:00", cross: 1, night: 1, rest: 16, dur: 1440, st: 3, stype: 3 },
]

await db.beginTransaction()
try {
  for (const s of SHIFTS) {
    const [[dup]] = await db.query(`SELECT id FROM biz_shift WHERE del_flag=0 AND use_scope=4 AND shift_name=?`, [s.name])
    if (dup) { console.log(`skip shift: ${s.name}(${dup.id})`); skip++; continue }
    await db.query(
      `INSERT INTO biz_shift (id, shift_name, shift_code, short_name, color, start_time, end_time, cross_day, is_night,
         need_rest_hours, late_grace_minutes, duration_minutes, dept_id, schedule_type, use_scope, apply_staff_type,
         status, count_work_hours, count_night_allowance, create_by, update_by, del_flag, remark)
       VALUES (?,?,?,?,?,?,?,?,?,?,15,?,NULL,?,4,?,1,1,?,?,?,0,?)`,
      [s.id, s.name, s.code, s.short, s.color, s.start, s.end, s.cross, s.night, s.rest, s.dur, s.st, s.stype,
        s.night ? 1 : 0, BY, BY, `平台科室通用册 ${STAMP} 补建`])
    inserted.shifts.push({ id: s.id, name: s.name }); ok++
  }

  const [[mp]] = await db.query(`SELECT IFNULL(MAX(id),0) m FROM sys_employee_post`); const maxPost = mp.m
  let nextPost = BigInt(maxPost) + 1n
  for (const p of SCHEDULERS) {
    const [[dup]] = await db.query(`SELECT id FROM sys_employee_post WHERE employee_id=? AND dept_id=? AND role_id=28`, [p.emp, p.dept])
    if (dup) { console.log(`skip post: ${p.deptName} ${p.name}`); skip++; continue }
    await db.query(
      `INSERT INTO sys_employee_post (id, employee_id, role_id, dept_id, is_primary, effective_date, expire_date,
         grant_source, apply_id, create_by, update_by, create_by_id, update_by_id)
       VALUES (?,?,28,?,0,CURDATE(),NULL,1,NULL,?,?,0,0)`,
      [nextPost.toString(), p.emp, p.dept, BY, BY])
    inserted.posts.push({ id: nextPost.toString(), deptName: p.deptName, name: p.name, empCode: p.code })
    nextPost += 1n; ok++
  }

  const [[mr]] = await db.query(`SELECT IFNULL(MAX(id),0) m FROM biz_staff_plan_rule`); const maxRule = mr.m
  let nextRule = BigInt(maxRule) + 1n
  for (const r of rules) {
    const [[dup]] = await db.query(
      `SELECT id FROM biz_staff_plan_rule WHERE org_type=1 AND org_id=? AND shift_id=? AND staff_type=? AND del_flag=0`,
      [r.org, r.shift, r.staffType])
    if (dup) { console.log(`skip rule: ${r.name}/${r.staffType}/${r.shift}`); skip++; continue }
    await db.query(
      `INSERT INTO biz_staff_plan_rule (id, org_type, org_id, org_name, shift_id, staff_type, min_staff, max_staff,
         max_week_hours, max_consecutive_night_days, max_consecutive_work_days, status, create_by, update_by, del_flag, remark)
       VALUES (?,1,?,?,?,?,?,0,?,2,5,1,?,?,0,?)`,
      [nextRule.toString(), r.org, r.name, r.shift, r.staffType, r.min, r.maxWeek, BY, BY, `平台科室空岗校验 ${STAMP}`])
    inserted.rules.push({ id: nextRule.toString(), org: r.name, staffType: r.staffType }); nextRule += 1n; ok++
  }
  await db.commit()
  console.log(`\n✔ 提交：新增 ${ok} 条，跳过 ${skip} 条`)
} catch (e) {
  await db.rollback()
  console.error("✘ 已回滚：", e.message)
  process.exit(1)
}

const rb = [
  `-- 平台科室排班能力回滚（${STAMP}，create_by=${BY}）`,
  `DELETE FROM biz_staff_plan_rule WHERE id IN (${inserted.rules.map(x => x.id).join(",") || "0"});`,
  `DELETE FROM sys_employee_post WHERE id IN (${inserted.posts.map(x => x.id).join(",") || "0"});`,
  `DELETE FROM biz_shift WHERE id IN (${inserted.shifts.map(x => x.id).join(",") || "0"});`,
]
writeFileSync("E:/work_source/his_cslk/cssimlab/workspace/rollback_platform_roster_setup.sql", rb.join("\n") + "\n", "utf8")
console.log("回滚脚本: workspace/rollback_platform_roster_setup.sql")
console.log(JSON.stringify(inserted, null, 1))

await db.end()
