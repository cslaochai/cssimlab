import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const names = ["财务部", "功能科", "内镜中心", "病理科", "核医学科", "输血科", "静脉配液中心", "高压氧科"]
const [d] = await db.query(`SELECT id, dept_name, parent_id FROM sys_department WHERE del_flag=0 AND dept_name IN (${names.map(() => "?").join(",")})`, names)
console.log("---- 科室 id ----")
console.log(JSON.stringify(d, null, 1))

for (const x of d) {
  const [e] = await db.query(`SELECT e.emp_code, e.emp_name, e.id, r.role_code, r.role_name
    FROM sys_employee_post p JOIN sys_employee e ON e.id=p.employee_id AND e.del_flag=0 AND e.status=1
    JOIN sys_role r ON r.id=p.role_id WHERE p.dept_id=? ORDER BY e.emp_code`, [x.id])
  console.log(`\n${x.dept_name} (${x.id}) 在岗 ${e.length} 人`)
  console.log(e.map(y => `  ${y.role_code} ${y.role_name} ${y.emp_name} ${y.emp_code} ${y.id}`).join("\n"))
  const [[has]] = await db.query(`SELECT COUNT(*) n FROM sys_employee_post WHERE dept_id=? AND role_id=28`, [x.id])
  console.log(`  排班员: ${has.n}`)
}

await db.end()
