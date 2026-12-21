import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

// 每个账号实际持有的角色（岗位表 + 是否有效）
const names = ["wenchengyan","yuanfengzhi","tanxiangli","admin","xiaoweicai"]
for (const n of names) {
  const [u] = await db.query("SELECT id, user_name, real_name, emp_id, user_type, status FROM sys_user WHERE user_name=? OR real_name LIKE ?", [n, "%" + n + "%"])
  for (const row of u.slice(0,3)) {
    const [posts] = await db.query("SELECT p.role_id, r.role_code, r.role_name, p.dept_id, p.effective_date, p.expire_date FROM sys_employee_post p JOIN sys_role r ON r.id=p.role_id WHERE p.employee_id=? ORDER BY p.role_id", [row.emp_id])
    console.log("\n" + row.user_name + " " + row.real_name + " emp=" + row.emp_id + " type=" + row.user_type + " status=" + row.status)
    for (const p of posts) console.log("   role " + p.role_code + " " + p.role_name + " dept=" + p.dept_id + " " + p.effective_date + "~" + p.expire_date)
  }
}

// 刘桂凤是谁
const [lgf] = await db.query("SELECT e.id, e.emp_code, e.emp_name, e.dept_name, e.status, e.employment_status FROM sys_employee e WHERE e.emp_name='刘桂凤'")
console.log("\n刘桂凤：", JSON.stringify(lgf))
for (const e of lgf) {
  const [posts] = await db.query("SELECT r.role_code, r.role_name, p.dept_id, p.effective_date, p.expire_date FROM sys_employee_post p JOIN sys_role r ON r.id=p.role_id WHERE p.employee_id=?", [e.id])
  console.log("   岗位：", posts.map(p => p.role_code + " " + p.role_name + "[" + p.dept_id + "]").join(" | "))
}

// 手术室调度 10055 的在岗人员
const [disp] = await db.query("SELECT e.id, e.emp_code, e.emp_name, e.dept_name, p.effective_date, p.expire_date FROM sys_employee_post p JOIN sys_role r ON r.id=p.role_id JOIN sys_employee e ON e.id=p.employee_id WHERE r.role_code='10055' AND e.del_flag=0 AND e.status=1")
console.log("\n10055 手术室调度在岗：")
for (const d of disp) console.log("   " + d.emp_name + " (" + d.emp_code + ") " + d.dept_name + " " + d.effective_date + "~" + d.expire_date)
await db.end()
