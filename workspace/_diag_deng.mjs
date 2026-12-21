import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const [e] = await db.query("SELECT id, emp_code, emp_name, dept_name, status, employment_status FROM sys_employee WHERE emp_name='邓琴芳'")
for (const r of e) {
  console.log("员工：", r.id, r.emp_code, r.emp_name, r.dept_name, "status=" + r.status, "emp=" + r.employment_status)
  const [u] = await db.query("SELECT user_name, real_name, status, user_type, emp_id FROM sys_user WHERE emp_id=?", [r.id])
  for (const x of u) console.log("  账号：" + x.user_name + " " + x.real_name + " status=" + x.status + " type=" + x.user_type)
}
await db.end()
