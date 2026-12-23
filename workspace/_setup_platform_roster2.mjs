import { createRequire } from "module"
import { writeFileSync, readFileSync } from "fs"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const BY = "ai-roster-setup"
const STAMP = "2026-12-23"

const deptId = async (name) => {
  const [[r]] = await db.query(`SELECT id, dept_name FROM sys_department WHERE dept_name=? AND del_flag=0 LIMIT 1`, [name])
  if (!r) throw new Error(`科室不存在: ${name}`)
  return r
}
const empId = async (code) => {
  const [[r]] = await db.query(`SELECT id, emp_name FROM sys_employee WHERE emp_code=? AND del_flag=0`, [code])
  if (!r) throw new Error(`员工不存在: ${code}`)
  return r
}
const S = { WIN_DAY: "896730000000000106", WIN_NIGHT: "896730000000000108", TEC_DUTY: "896730000000000110" }

const SCHEDULERS = [
  { dept: "病理科", code: "E446001", role: "医生（工号最早）" },
  { dept: "输血科", code: "E455001", role: "检验技师（工号最早）" },
  { dept: "静脉配液中心", code: "E493001", role: "药剂师（工号最早）" },
  { dept: "财务部", code: "E99500065", role: "财务科负责人" },
  { dept: "核医学科", code: "E464001", role: "医生（工号最早）" },
  { dept: "内镜中心", code: "E9610218", role: "病区护士长（兼）" },
  { dept: "功能科", code: "E9610224", role: "医技（工号最早）" },
  { dept: "高压氧科", code: "E9610228", role: "医生（工号最早）" },
]

const RULES = [
  { dept: "病理科", st: 1, shift: S.WIN_DAY, min: 1 },
  { dept: "病理科", st: 3, shift: S.WIN_DAY, min: 1 },
  { dept: "输血科", st: 3, shift: S.TEC_DUTY, min: 1 },
  { dept: "静脉配液中心", st: 4, shift: S.WIN_DAY, min: 2 },
  { dept: "财务部", st: 5, shift: S.WIN_DAY, min: 1 },
  { dept: "财务部", st: 5, shift: S.WIN_NIGHT, min: 1 },
  { dept: "核医学科", st: 1, shift: S.WIN_DAY, min: 1 },
  { dept: "核医学科", st: 3, shift: S.WIN_DAY, min: 1 },
  { dept: "内镜中心", st: 1, shift: S.WIN_DAY, min: 1 },
  { dept: "内镜中心", st: 2, shift: S.WIN_DAY, min: 2 },
  { dept: "功能科", st: 3, shift: S.WIN_DAY, min: 2 },
  { dept: "高压氧科", st: 1, shift: S.WIN_DAY, min: 1 },
  { dept: "高压氧科", st: 2, shift: S.WIN_DAY, min: 1 },
  { dept: "肿瘤科", st: 3, shift: S.WIN_DAY, min: 1 },
  { dept: "康复医学科", st: 3, shift: S.WIN_DAY, min: 1 },
]

for (const s of SCHEDULERS) { const d = await deptId(s.dept); const e = await empId(s.code); s.did = d.id; s.emp = e.id; s.name = e.emp_name }
for (const r of RULES) { const d = await deptId(r.dept); r.did = d.id }

let ok = 0, skip = 0
const insPosts = [], insRules = []
await db.beginTransaction()
try {
  const [[mp]] = await db.query(`SELECT IFNULL(MAX(id),0) m FROM sys_employee_post`); let nextPost = BigInt(mp.m) + 1n
  for (const p of SCHEDULERS) {
    const [[dup]] = await db.query(`SELECT id FROM sys_employee_post WHERE employee_id=? AND dept_id=? AND role_id=28`, [p.emp, p.did])
    if (dup) { skip++; continue }
    await db.query(`INSERT INTO sys_employee_post (id, employee_id, role_id, dept_id, is_primary, effective_date, expire_date, grant_source, apply_id, create_by, update_by, create_by_id, update_by_id)
      VALUES (?,?,28,?,0,CURDATE(),NULL,1,NULL,?,?,0,0)`, [nextPost.toString(), p.emp, p.did, BY, BY])
    insPosts.push({ id: nextPost.toString(), dept: p.dept, name: p.name }); nextPost += 1n; ok++
  }
  const [[mr]] = await db.query(`SELECT IFNULL(MAX(id),0) m FROM biz_staff_plan_rule`); let nextRule = BigInt(mr.m) + 1n
  for (const r of RULES) {
    const [[dup]] = await db.query(`SELECT id FROM biz_staff_plan_rule WHERE org_type=1 AND org_id=? AND shift_id=? AND staff_type=? AND del_flag=0`, [r.did, r.shift, r.st])
    if (dup) { skip++; continue }
    await db.query(`INSERT INTO biz_staff_plan_rule (id, org_type, org_id, org_name, shift_id, staff_type, min_staff, max_staff, max_week_hours, max_consecutive_night_days, max_consecutive_work_days, status, create_by, update_by, del_flag, remark)
      VALUES (?,1,?,?,?,?,?,0,48,2,5,1,?,?,0,?)`, [nextRule.toString(), r.did, r.dept, r.shift, r.st, r.min, BY, BY, `平台科室空岗校验 ${STAMP}`])
    insRules.push({ id: nextRule.toString(), dept: r.dept, st: r.st }); nextRule += 1n; ok++
  }
  await db.commit()
  console.log(`✔ 第二批提交：新增 ${ok} 条，跳过 ${skip}`)
} catch (e) { await db.rollback(); console.error("✘ 回滚:", e.message); process.exit(1) }

const p = "E:/work_source/his_cslk/cssimlab/workspace/rollback_platform_roster_setup.sql"
const prev = readFileSync(p, "utf8")
writeFileSync(p, prev.trimEnd() + "\n" + [
  `-- 第二批 ${STAMP}`,
  `DELETE FROM biz_staff_plan_rule WHERE id IN (${insRules.map(x => x.id).join(",") || "0"});`,
  `DELETE FROM sys_employee_post WHERE id IN (${insPosts.map(x => x.id).join(",") || "0"});`,
].join("\n") + "\n", "utf8")
console.log(JSON.stringify({ insPosts, insRules }, null, 1))
await db.end()
