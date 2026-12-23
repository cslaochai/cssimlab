import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

console.log("---- 科室排班员10038 分布 TOP ----")
const [a] = await db.query(`SELECT d.dept_name, COUNT(DISTINCT p.employee_id) ppl
  FROM sys_employee_post p JOIN sys_role r ON r.id=p.role_id AND r.role_code='10038'
  LEFT JOIN sys_department d ON d.id=p.dept_id
  GROUP BY d.dept_name ORDER BY ppl DESC`)
console.log(a.map(x => `${x.dept_name} ${x.ppl}`).join("\n"))

console.log("---- 平台类科室是否存在 ----")
const [b] = await db.query(`SELECT id, dept_name, dept_type, parent_id, status FROM sys_department
  WHERE del_flag=0 AND (dept_name LIKE '%收费%' OR dept_name LIKE '%药剂%' OR dept_name LIKE '%药房%' OR dept_name LIKE '%检验%'
     OR dept_name LIKE '%放射%' OR dept_name LIKE '%影像%' OR dept_name LIKE '%超声%' OR dept_name LIKE '%麻醉%' OR dept_name LIKE '%手术%'
     OR dept_name LIKE '%导诊%' OR dept_name LIKE '%门诊部%' OR dept_name LIKE '%服务中心%' OR dept_name LIKE '%体检%' OR dept_name LIKE '%心电%')
  ORDER BY dept_name`)
console.log(JSON.stringify(b, null, 1))

console.log("---- 这些科室里是否有 10038 排班员 ----")
const [c] = await db.query(`SELECT d.dept_name, COUNT(DISTINCT p.employee_id) schedulers
  FROM sys_department d LEFT JOIN sys_employee_post p ON p.dept_id=d.id AND p.role_id=(SELECT id FROM sys_role WHERE role_code='10038')
  WHERE d.del_flag=0 AND d.id IN ('${(b||[]).map(x=>x.id).join("','")}')
  GROUP BY d.dept_name ORDER BY schedulers DESC`)
console.log(JSON.stringify(c, null, 1))

console.log("---- 这些科室的在岗人数（按角色） ----")
const [e] = await db.query(`SELECT d.dept_name, r.role_name, COUNT(DISTINCT emp.id) ppl
  FROM sys_department d
  JOIN sys_employee_post p ON p.dept_id=d.id
  JOIN sys_role r ON r.id=p.role_id
  JOIN sys_employee emp ON emp.id=p.employee_id AND emp.del_flag=0 AND emp.status=1
  WHERE d.del_flag=0 AND d.id IN ('${(b||[]).map(x=>x.id).join("','")}')
  GROUP BY d.dept_name, r.role_name ORDER BY d.dept_name, ppl DESC`)
console.log(JSON.stringify(e, null, 1))

console.log("---- biz_staff_plan_rule 按 org_type ----")
const [f] = await db.query(`SELECT org_type, staff_type, COUNT(*) n, COUNT(DISTINCT org_id) orgs FROM biz_staff_plan_rule WHERE del_flag=0 GROUP BY org_type, staff_type`)
console.log(JSON.stringify(f, null, 1))

await db.end()
