import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const [r] = await db.query(`SELECT role_code, role_name, staff_type, data_scope, id FROM sys_role WHERE role_code IN ('10013','10016','10017','10018','10022','10023','10024','10030','10034','10037','10038','10041','10042','10053','10055','10014','10021') ORDER BY CAST(role_code AS UNSIGNED)`)
console.log(JSON.stringify(r, null, 1))

console.log("---- 手术部/门诊部 谁在岗（含入职时间排序） ----")
const [e] = await db.query(`SELECT e.emp_code, e.emp_name, e.id, r.role_code, r.role_name
  FROM sys_employee_post p JOIN sys_employee e ON e.id=p.employee_id AND e.del_flag=0 AND e.status=1
  JOIN sys_role r ON r.id=p.role_id
  WHERE p.dept_id IN ('19580109','19580096') ORDER BY p.dept_id, e.emp_code LIMIT 80`)
console.log(e.map(x => `${x.role_code} ${x.role_name} ${x.emp_name} ${x.emp_code} ${x.id}`).join("\n"))

await db.end()
