import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const PLAT = {
  "19580109": "手术部", "19580039": "麻醉医学中心", "19580036": "放射科", "19580037": "超声医学科",
  "19580035": "医学检验科", "19580043": "门诊西药房", "19580044": "门诊中药房", "19580045": "住院药房",
  "19580096": "门诊部", "19580095": "客户服务中心", "19580072": "体检科", "19580073": "特需体检中心",
}
const ids = Object.keys(PLAT).join("','")

console.log("---- sys_employee_post 列 ----")
const [cols] = await db.query("SHOW COLUMNS FROM sys_employee_post")
console.log(cols.map(c => `${c.Field}:${c.Type}${c.Null === "NO" ? " NOT NULL" : ""}${c.Default !== null ? " def=" + c.Default : ""}`).join("\n"))

console.log("\n---- 12 个平台科室的在岗人员与角色 ----")
const [rows] = await db.query(`
  SELECT d.id dept_id, d.dept_name, e.id emp_id, e.emp_name, e.emp_code, r.role_code, r.role_name, r.data_scope,
         p.dept_id post_dept, p.is_primary, p.effective_date, p.expire_date
    FROM sys_department d
    JOIN sys_employee_post p ON p.dept_id = d.id
    JOIN sys_employee e ON e.id = p.employee_id AND e.del_flag = 0 AND e.status = 1
    JOIN sys_role r ON r.id = p.role_id
   WHERE d.id IN ('${ids}')
   ORDER BY d.id, CAST(r.role_code AS UNSIGNED), e.emp_name`)
for (const x of rows) console.log(`${x.dept_name}\t${x.emp_name}\t${x.emp_code}\t${x.role_code} ${x.role_name}\tscope=${x.data_scope}`)

console.log("\n---- 是否有平台科室的人在其他科室挂了 10038 ----")
const [r2] = await db.query(`
  SELECT e.emp_name, e.emp_code, d.dept_name post_dept, p.effective_date, p.expire_date
    FROM sys_employee_post p
    JOIN sys_employee e ON e.id = p.employee_id AND e.del_flag = 0
    JOIN sys_department d ON d.id = p.dept_id
   WHERE p.role_id = (SELECT id FROM sys_role WHERE role_code = '10038')
     AND (d.id IN ('${ids}') OR d.parent_id IN ('${ids}') OR p.dept_id IN (SELECT parent_id FROM sys_department WHERE id IN ('${ids}')))
   ORDER BY d.dept_name`)
console.log(JSON.stringify(r2, null, 1))

console.log("\n---- 10038 总量与 data_scope ----")
const [r3] = await db.query(`SELECT r.role_code, r.role_name, r.data_scope, COUNT(DISTINCT p.employee_id) ppl, COUNT(*) rows_
  FROM sys_role r LEFT JOIN sys_employee_post p ON p.role_id=r.id WHERE r.role_code='10038' GROUP BY r.role_code, r.role_name, r.data_scope`)
console.log(JSON.stringify(r3, null, 1))

console.log("\n---- 平台科室父级链 ----")
const [r4] = await db.query(`SELECT id, dept_name, dept_type, parent_id FROM sys_department WHERE id IN ('19580034','19580042','19580071','19580075','1958001','1958001')`)
console.log(JSON.stringify(r4, null, 1))

await db.end()
