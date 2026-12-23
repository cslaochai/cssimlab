import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

console.log("---- 收费员/药剂师/医技 挂在哪 ----")
const [a] = await db.query(`SELECT r.role_code, r.role_name, d.dept_name, COUNT(DISTINCT e.id) ppl
  FROM sys_employee_post p JOIN sys_role r ON r.id=p.role_id
  JOIN sys_employee e ON e.id=p.employee_id AND e.del_flag=0 AND e.status=1
  LEFT JOIN sys_department d ON d.id=p.dept_id
  WHERE r.role_code IN ('10015','10016','10017','10024','10018','10053','10034','10030','10022','10023','10041','10042')
  GROUP BY r.role_code, r.role_name, d.dept_name ORDER BY CAST(r.role_code AS UNSIGNED), ppl DESC`)
console.log(a.map(x => `${x.role_code} ${x.role_name}\t${x.dept_name}\t${x.ppl}`).join("\n"))

console.log("\n---- 是否存在收费/财务窗口类科室 ----")
const [b] = await db.query(`SELECT id, dept_name, dept_type, parent_id FROM sys_department WHERE del_flag=0 AND (dept_name LIKE '%收费%' OR dept_name LIKE '%财务%' OR dept_name LIKE '%结算%' OR dept_name LIKE '%挂号%')`)
console.log(JSON.stringify(b, null, 1))

await db.end()
