import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const codes = ["ipd:surgery:schedule","ipd:surgery:confirm","ipd:surgery:preopCheck","ipd:surgery:start","ipd:surgery:finish","ipd:surgery:approve","ipd:surgery:add","ipd:surgery:edit"]
for (const code of codes) {
  const [rs] = await db.query("SELECT r.role_code, r.role_name FROM sys_role_menu rm JOIN sys_role r ON r.id=rm.role_id JOIN sys_menu m ON m.id=rm.menu_id WHERE m.permission=? AND r.del_flag=0", [code])
  console.log(code.padEnd(26), rs.map(r => r.role_code + " " + r.role_name).join(" | ") || "（无人持有）")
}

console.log("\n手术室调度(10055) 在岗人员：")
const [emp] = await db.query("SELECT e.id, e.employee_no, e.employee_name, e.dept_id, p.post_name FROM sys_employee e LEFT JOIN sys_employee_post p ON p.employee_id = e.id AND p.role_code='10055' WHERE e.del_flag=0")
for (const e of emp) console.log("  " + e.id + " " + e.employee_name + " 工号=" + e.employee_no + " dept=" + e.dept_id + " post=" + e.post_name)
await db.end()
