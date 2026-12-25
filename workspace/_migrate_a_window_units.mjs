import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })

const BY = "ai-roster-setup"
const DRY = process.argv.includes("--dry")
const OPD_ID = "19580096"           // 门诊部
const FEE_ID = "19580116"           // 门诊收费处
const GUIDE_ID = "19580117"         // 门诊导诊台
const SH_DAY = "896730000000000106" // 窗口白班 08:00-17:30 570
const D1 = new Date("2026-12-21T00:00:00"), D2 = new Date("2027-01-03T00:00:00")
const localIso = (v) => { const d = v instanceof Date ? v : new Date(v); const p = (n) => String(n).padStart(2, "0"); return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}` }
const wd = (d) => { const x = d.getDay(); return x === 0 ? 7 : x }

const FEE_POSTS = ["897002436", "897002437", "897002438"]                     // 韩娜颖/袁海邦/冯雪晶 收费员
const GUIDE_POSTS = ["897002426", "8999000000000200042", "8999000000000200043", "8999000000000200044"] // 许霜/杜晓燕/叶青/汪玲
const REVOKE_POSTS = ["9223122300000000018", "9223122300000000013"]            // 张清汐(财务负责人)、张敏晴(客服) 的 10038
const GUIDE_HEAD_POST = "9223122300000000014"                                 // 许霜 10038 → 迁到导诊台
const REVOKE_RULES = ["896750000000000146", "896750000000000147", "896750000000000152", "896750000000000153"]

await db.beginTransaction()
try {
  {
    await db.query(`INSERT IGNORE INTO sys_department (id, dept_code, dept_name, display_name, dept_type, node_type, parent_id, belong_dept_id, sort_order,
      location, is_open, status, create_by, create_time, update_by, update_time, del_flag)
      VALUES (?, '1000141203', '门诊收费处', '门诊收费处', '1', '6', ?, ?, 3, '门诊大厅', 1, 1, ?, NOW(), ?, NOW(), 0)`, [FEE_ID, OPD_ID, OPD_ID, BY, BY])
    await db.query(`INSERT IGNORE INTO sys_department (id, dept_code, dept_name, display_name, dept_type, node_type, parent_id, belong_dept_id, sort_order,
      location, is_open, status, create_by, create_time, update_by, update_time, del_flag)
      VALUES (?, '1000141204', '门诊导诊台', '门诊导诊台', '1', '6', ?, ?, 4, '门诊大厅', 1, 1, ?, NOW(), ?, NOW(), 0)`, [GUIDE_ID, OPD_ID, OPD_ID, BY, BY])

    await db.query(`UPDATE sys_employee_post SET dept_id=?, update_by=? WHERE id IN (${FEE_POSTS.map(() => "?").join(",")})`, [FEE_ID, BY, ...FEE_POSTS])
    await db.query(`UPDATE sys_employee_post SET dept_id=?, update_by=? WHERE id IN (${GUIDE_POSTS.map(() => "?").join(",")})`, [GUIDE_ID, BY, ...GUIDE_POSTS])
    await db.query(`UPDATE sys_employee_post SET dept_id=?, update_by=? WHERE id=?`, [GUIDE_ID, BY, GUIDE_HEAD_POST])
    await db.query(`DELETE FROM sys_employee_post WHERE id IN (${REVOKE_POSTS.map(() => "?").join(",")})`, REVOKE_POSTS)
    await db.query(`DELETE FROM sys_employee_post WHERE id='9223122300000000024'`)
    await db.query(`INSERT INTO sys_employee_post (id, employee_id, dept_id, role_id, is_primary, effective_date, grant_source, create_by, create_time)
      VALUES ('9223122300000000024', '897002436', ?, 28, 0, CURDATE(), 1, ?, NOW())`, [FEE_ID, BY])

    await db.query(`UPDATE biz_staff_plan_rule SET del_flag=1, update_by=? WHERE id IN (${REVOKE_RULES.map(() => "?").join(",")})`, [BY, ...REVOKE_RULES])
    await db.query(`DELETE FROM biz_staff_plan_rule WHERE id IN (896750000000000163, 896750000000000164)`)
    await db.query(`INSERT INTO biz_staff_plan_rule (id, org_type, org_id, org_name, shift_id, staff_type, min_staff, max_staff, max_week_hours,
      max_consecutive_night_days, max_consecutive_work_days, create_by, create_time, del_flag, remark)
      VALUES (896750000000000163, 1, ?, '门诊收费处', ?, 5, 2, 4, 48, 2, 5, ?, NOW(), 0, '收费窗口白班'),
             (896750000000000164, 1, ?, '门诊导诊台', ?, 6, 2, 4, 48, 2, 5, ?, NOW(), 0, '导诊台白班')`,
      [FEE_ID, SH_DAY, BY, GUIDE_ID, SH_DAY, BY])

    await db.query(`DELETE FROM biz_schedule WHERE create_by=? AND org_id IN (SELECT id FROM sys_department WHERE dept_name IN ('财务部','门诊部','客户服务中心')) AND schedule_date BETWEEN ? AND ?`, [BY, localIso(D1), localIso(D2)])
    await db.query(`DELETE FROM biz_schedule WHERE create_by=? AND org_id IN (?,?) AND schedule_date BETWEEN ? AND ?`, [BY, FEE_ID, GUIDE_ID, localIso(D1), localIso(D2)])
  }

  // 铺两周：每天 2 人白班
  const [[{ m }]] = await db.query(`SELECT IFNULL(MAX(id),0) m FROM biz_schedule`)
  let nextId = BigInt(m) + 1n
  let rows = 0
  for (const [deptId, deptName, staffType] of [[FEE_ID, "门诊收费处", 5], [GUIDE_ID, "门诊导诊台", 6]]) {
    const ppl = await db.query(`SELECT DISTINCT e.id, e.emp_code, e.emp_name FROM sys_employee_post p
      JOIN sys_employee e ON e.id=p.employee_id AND e.del_flag=0 AND e.status=1
      JOIN sys_role r ON r.id=p.role_id WHERE p.dept_id=? AND r.staff_type=? ORDER BY e.emp_code`, [deptId, staffType])
    const people = ppl[0]
    const wkCnt = new Map()
    for (let d = new Date(D1); d <= D2; d.setDate(d.getDate() + 1)) {
      const ds = localIso(d), wkd = wd(d)
      const wk = localIso(new Date(d.getFullYear(), d.getMonth(), d.getDate() - (wkd - 1)))
      const picked = people.filter((p) => (wkCnt.get(wk + "#" + p.id) || 0) < 5)
        .sort((a, b) => (wkCnt.get(wk + "#" + a.id) || 0) - (wkCnt.get(wk + "#" + b.id) || 0)).slice(0, 2)
      for (const p of picked) {
        await db.query(`INSERT INTO biz_schedule (id, schedule_date, week_day, org_type, org_id, org_name, dept_id, dept_name,
          employee_id, emp_code, employee_name, staff_type, shift_id, start_time, end_time, duty_status, publish_status, attend_mode,
          clinic_flag, work_minutes, schedule_source, create_by, update_by, del_flag, remark)
          VALUES (?,?,?,1,?,?,?,?,?,?,?,?,?,'08:00','17:30',1,2,1,1,570,2,?,?,0,'窗口单元铺排')`,
          [nextId.toString(), ds, wkd, deptId, deptName, deptId, deptName, p.id, p.emp_code, p.emp_name, staffType, SH_DAY, BY, BY])
        nextId += 1n; rows++
        wkCnt.set(wk + "#" + p.id, (wkCnt.get(wk + "#" + p.id) || 0) + 1)
      }
    }
    console.log(`${deptName}: ${people.length} 人，铺 ${rows} 行`)
  }
  if (DRY) { await db.rollback(); console.log("[DRY] 回滚") } else { await db.commit(); console.log("✔ 已提交") }
} catch (e) { await db.rollback(); console.error("✘", e.message); process.exit(1) }
await db.end()
