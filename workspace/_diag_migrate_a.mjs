import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s, p) => { const r = await db.query(s, p); return r[0] }

console.log("=== 三个行政科室 ===")
for (const r of await q(`SELECT id, dept_code, dept_name, node_type, dept_type, parent_id, sort_order FROM sys_department WHERE dept_name IN ('财务部','门诊部','客户服务中心')`)) console.log(r)

console.log("\n=== 科室 id 范围 ===")
console.log(await q(`SELECT MIN(id) mn, MAX(id) mx, COUNT(*) n FROM sys_department`))
console.log("dept_code 样例:", (await q(`SELECT dept_code FROM sys_department ORDER BY id DESC LIMIT 3`)).map((x) => x.dept_code))

console.log("\n=== 三个科室在岗人员 ===")
for (const r of await q(`SELECT d.dept_name, e.id emp_id, e.emp_code, e.emp_name, p.id post_id, r.role_code, r.role_name, r.staff_type, p.is_primary
  FROM sys_employee_post p JOIN sys_department d ON d.id=p.dept_id JOIN sys_employee e ON e.id=p.employee_id
  JOIN sys_role r ON r.id=p.role_id
  WHERE p.dept_id IN (SELECT id FROM sys_department WHERE dept_name IN ('财务部','门诊部','客户服务中心')) ORDER BY d.dept_name, e.emp_code`)) console.log(`${r.dept_name}\t${r.emp_code}\t${r.emp_name}\t${r.role_name}(${r.role_code})\tstaffType=${r.staff_type}\tpost=${r.post_id}\t主=${r.is_primary}`)

console.log("\n=== 我给这三个科室配的内容 ===")
for (const r of await q(`SELECT 'post' t, p.id, d.dept_name FROM sys_employee_post p JOIN sys_department d ON d.id=p.dept_id WHERE p.create_by='ai-roster-setup' AND d.dept_name IN ('财务部','门诊部','客户服务中心')`)) console.log(r)
for (const r of await q(`SELECT r.id, d.dept_name, r.staff_type, s.shift_name, r.min_staff FROM biz_staff_plan_rule r JOIN sys_department d ON d.id=r.org_id LEFT JOIN biz_shift s ON s.id=r.shift_id WHERE r.create_by='ai-roster-setup' AND r.del_flag=0 AND d.dept_name IN ('财务部','门诊部','客户服务中心')`)) console.log(`rule ${r.id}\t${r.dept_name}\t岗位${r.staff_type}\t${r.shift_name}\tmin=${r.min_staff}`)
console.log("排班明细行数:", await q(`SELECT d.dept_name, COUNT(*) n FROM biz_schedule b JOIN sys_department d ON d.id=b.org_id WHERE b.create_by='ai-roster-setup' AND b.del_flag=0 AND d.dept_name IN ('财务部','门诊部','客户服务中心') GROUP BY d.dept_name`))

console.log("\n=== 收费员/导诊相关角色 ===")
for (const r of await q(`SELECT id, role_code, role_name, staff_type, data_scope FROM sys_role WHERE role_code IN ('10038','10018','10034','10058','10040')`)) console.log(r)
await db.end()
