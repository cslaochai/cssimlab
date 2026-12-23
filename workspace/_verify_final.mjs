import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const DEPTS = ["手术部", "麻醉医学中心", "放射科", "超声医学科", "医学检验科", "输血科", "核医学科", "功能科", "内镜中心", "病理科", "高压氧科", "门诊西药房", "门诊中药房", "住院药房", "静脉配液中心", "财务部", "门诊部", "客户服务中心", "体检科", "特需体检中心", "肿瘤科", "康复医学科"]

const rows = []
for (const name of DEPTS) {
  const [[d]] = await db.query(`SELECT id, dept_name FROM sys_department WHERE dept_name=? AND del_flag=0 LIMIT 1`, [name])
  if (!d) { console.log(`!!! 缺科室 ${name}`); continue }
  const [[cnt]] = await db.query(`SELECT COUNT(DISTINCT e.id) n FROM sys_employee_post p JOIN sys_employee e ON e.id=p.employee_id AND e.del_flag=0 AND e.status=1 WHERE p.dept_id=?`, [d.id])
  const [[sch]] = await db.query(`SELECT COUNT(*) n FROM sys_employee_post p JOIN sys_employee e ON e.id=p.employee_id AND e.del_flag=0 AND e.status=1 WHERE p.dept_id=? AND p.role_id=28`, [d.id])
  const [[nm]] = await db.query(`SELECT GROUP_CONCAT(e.emp_name) names FROM sys_employee_post p JOIN sys_employee e ON e.id=p.employee_id WHERE p.dept_id=? AND p.role_id=28`, [d.id])
  const [[ru]] = await db.query(`SELECT COUNT(*) n, IFNULL(SUM(min_staff),0) s FROM biz_staff_plan_rule WHERE del_flag=0 AND org_id=?`, [d.id])
  const demand = Number(ru.s) * 7
  const supply = Number(cnt.n) * 5
  rows.push({ name, people: Number(cnt.n), sched: Number(sch.n), schedName: nm?.names || "—", rules: Number(ru.n), demand, supply, gap: supply - demand })
}
console.log("科室\t在岗\t排班员\t规则数\t周需求\t周可供\t差")
for (const r of rows) console.log(`${r.name}\t${r.people}\t${r.sched}(${r.schedName})\t${r.rules}\t${r.demand}\t${r.supply}\t${r.gap >= 0 ? "+" : ""}${r.gap}`)

console.log("\n---- 汇总 ----")
const [[g1]] = await db.query(`SELECT COUNT(*) n FROM sys_employee_post WHERE role_id=28`)
const [[g2]] = await db.query(`SELECT COUNT(DISTINCT org_id) d, COUNT(*) n FROM biz_staff_plan_rule WHERE del_flag=0 AND org_type=1 AND staff_type IN (3,4,5)`)
const [[g3]] = await db.query(`SELECT COUNT(*) n FROM sys_employee_post WHERE role_id=28 AND create_by='ai-roster-setup'`)
console.log(`排班员岗位 ${g1.n} 个，其中本次新增 ${g3.n}`)
console.log(`含医技/药学/收费岗位的规则覆盖 ${g2.d} 个科室 / ${g2.n} 行`)

await db.end()
