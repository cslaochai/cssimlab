import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s, p) => { const r = await db.query(s, p); return r[0] }

console.log("=== 新建的两个业务节点 ===")
for (const r of await q(`SELECT id, dept_code, dept_name, node_type, dept_type, parent_id FROM sys_department WHERE id IN ('19580116','19580117')`)) console.log(r)

console.log("\n=== 人员归属 ===")
for (const r of await q(`SELECT d.dept_name, e.emp_code, e.emp_name, r.role_name FROM sys_employee_post p
  JOIN sys_department d ON d.id=p.dept_id JOIN sys_employee e ON e.id=p.employee_id JOIN sys_role r ON r.id=p.role_id
  WHERE p.dept_id IN ('19580116','19580117') ORDER BY d.dept_name, e.emp_code`)) console.log(`${r.dept_name}\t${r.emp_code}\t${r.emp_name}\t${r.role_name}`)

console.log("\n=== 行政科室是否还挂着排班员 / 规则 / 排班 ===")
console.log("排班员岗位:", await q(`SELECT d.dept_name, e.emp_name FROM sys_employee_post p JOIN sys_department d ON d.id=p.dept_id JOIN sys_employee e ON e.id=p.employee_id WHERE p.role_id=28 AND d.dept_name IN ('财务部','门诊部','客户服务中心')`))
console.log("有效规则:", await q(`SELECT d.dept_name, s.shift_name FROM biz_staff_plan_rule r JOIN sys_department d ON d.id=r.org_id LEFT JOIN biz_shift s ON s.id=r.shift_id WHERE r.del_flag=0 AND r.create_by='ai-roster-setup' AND d.dept_name IN ('财务部','门诊部','客户服务中心')`))
console.log("排班明细:", await q(`SELECT d.dept_name, COUNT(*) n FROM biz_schedule b JOIN sys_department d ON d.id=b.org_id WHERE b.del_flag=0 AND d.dept_name IN ('财务部','门诊部','客户服务中心') GROUP BY d.dept_name`))

console.log("\n=== 新两科室排班（本周逐日人数 / 逐人班次）===")
for (const d of ["门诊收费处", "门诊导诊台"]) {
  const day = await q(`SELECT schedule_date, COUNT(*) n FROM biz_schedule WHERE del_flag=0 AND duty_status=1 AND org_name=? AND schedule_date BETWEEN '2026-12-21' AND '2026-12-27' GROUP BY schedule_date ORDER BY schedule_date`, [d])
  console.log(`${d}: ` + day.map((x) => `${x.schedule_date.slice(5)}=${x.n}`).join(" "))
  const per = await q(`SELECT employee_name, COUNT(*) n, SUM(work_minutes) m FROM biz_schedule WHERE del_flag=0 AND duty_status=1 AND org_name=? AND schedule_date BETWEEN '2026-12-21' AND '2026-12-27' GROUP BY employee_name`, [d])
  console.log("   " + per.map((x) => `${x.employee_name} ${x.n}班/${(x.m / 60).toFixed(0)}h`).join("  "))
}
console.log("\n全院业务节点数为 0 排班的科室（node_type 在 2/3/4/6/7 却无排班）：")
console.log(await q(`SELECT d.dept_name, d.node_type FROM sys_department d WHERE d.del_flag=0 AND d.node_type IN ('2','3','4','6','7')
  AND EXISTS (SELECT 1 FROM sys_employee_post p JOIN sys_employee e ON e.id=p.employee_id AND e.del_flag=0 WHERE p.dept_id=d.id)
  AND NOT EXISTS (SELECT 1 FROM biz_schedule b WHERE b.org_id=d.id AND b.del_flag=0 AND b.duty_status=1 AND b.schedule_date BETWEEN '2026-12-21' AND '2027-01-03')`))
await db.end()
