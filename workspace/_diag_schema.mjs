import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

for (const t of ["biz_shift", "biz_staff_plan_rule"]) {
  console.log(`---- ${t} 列 ----`)
  const [c] = await db.query(`SHOW COLUMNS FROM ${t}`)
  console.log(c.map(x => `${x.Field}:${x.Type}${x.Null === "NO" ? " NN" : ""}${x.Default !== null ? " d=" + x.Default : ""}${x.Extra ? " " + x.Extra : ""}`).join("\n"))
  console.log(`---- ${t} 索引 ----`)
  const [k] = await db.query(`SHOW INDEX FROM ${t}`)
  console.log([...new Set(k.map(x => `${x.Key_name}(${x.Non_unique ? "idx" : "uniq"}):${x.Column_name}`))].join(", "))
}

console.log("---- biz_shift 现有 id 最大/示例 ----")
const [s] = await db.query(`SELECT id, shift_name, use_scope, apply_staff_type FROM biz_shift ORDER BY id DESC LIMIT 6`)
console.log(JSON.stringify(s, null, 1))

console.log("---- biz_staff_plan_rule id 示例 ----")
const [p] = await db.query(`SELECT id, org_type, org_id FROM biz_staff_plan_rule ORDER BY id DESC LIMIT 4`)
console.log(JSON.stringify(p, null, 1))

console.log("---- 负责人是否已有排班相关岗位 ----")
const [e] = await db.query(`SELECT p.employee_id, e.emp_name, e.emp_code, r.role_code, r.role_name, p.dept_id, d.dept_name
  FROM sys_employee_post p JOIN sys_employee e ON e.id=p.employee_id JOIN sys_role r ON r.id=p.role_id
  LEFT JOIN sys_department d ON d.id=p.dept_id
  WHERE p.employee_id IN ('897001009','897001010','897001470','8999000000000090301','897001009')`)
console.log(JSON.stringify(e, null, 1))

await db.end()
