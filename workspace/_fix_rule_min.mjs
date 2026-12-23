import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
const BY = "ai-roster-setup"
const deptId = async (n) => { const [[r]] = await db.query(`SELECT id FROM sys_department WHERE dept_name=? AND del_flag=0 LIMIT 1`, [n]); return r.id }

const FIX = [
  { dept: "手术部", st: 2, setMin: 32 },
  { dept: "麻醉医学中心", st: 1, setMin: 10 },
  { dept: "麻醉医学中心", st: 2, setMin: 6 },
]
for (const f of FIX) {
  const did = await deptId(f.dept)
  const [[sh]] = await db.query(`SELECT id, shift_id, min_staff FROM biz_staff_plan_rule WHERE org_id=? AND staff_type=? AND del_flag=0 ORDER BY min_staff DESC LIMIT 1`, [did, f.st])
  if (!sh) { console.log("缺规则", f); continue }
  await db.query(`UPDATE biz_staff_plan_rule SET min_staff=?, update_by=? WHERE id=?`, [f.setMin, BY, sh.id])
  console.log(`${f.dept} 岗位${f.st} 规则${sh.id} min ${sh.min_staff} → ${f.setMin}`)
}
// 门诊西药房夜班停用（住院药房代值）
const did2 = await deptId("门诊西药房")
const [[rs]] = await db.query(`SELECT r.id, s.shift_name FROM biz_staff_plan_rule r JOIN biz_shift s ON s.id=r.shift_id WHERE r.org_id=? AND r.staff_type=4 AND s.shift_name='药房夜班'`, [did2])
if (rs) { await db.query(`UPDATE biz_staff_plan_rule SET del_flag=1, update_by=? WHERE id=?`, [BY, rs.id]); console.log("门诊西药房 药房夜班 规则 id=" + rs.id + " 已停用") }
else console.log("门诊西药房 药房夜班 规则不存在（可能已停用）")

const [rows] = await db.query(`SELECT d.dept_name, r.staff_type, s.shift_name, r.min_staff FROM biz_staff_plan_rule r JOIN sys_department d ON d.id=r.org_id JOIN biz_shift s ON s.id=r.shift_id WHERE r.del_flag=0 AND r.create_by=? ORDER BY d.dept_name, r.staff_type`, [BY])
console.log("\n当前平台科室规则：")
for (const x of rows) console.log(`${x.dept_name}\t岗位${x.staff_type}\t${x.shift_name}\tmin=${x.min_staff}`)
await db.end()
