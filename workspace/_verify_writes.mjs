import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (sql) => (await db.query(sql))[0]
console.log("biz_schedule:", (await q(`SELECT COUNT(*) n FROM biz_schedule WHERE create_by='ai-roster-setup' AND del_flag=0`))[0].n, "行（我写的）")
console.log("biz_schedule 其中休班占位:", (await q(`SELECT COUNT(*) n FROM biz_schedule WHERE create_by='ai-roster-setup' AND del_flag=0 AND duty_status=2`))[0].n)
console.log("sys_employee_post:", (await q(`SELECT COUNT(*) n FROM sys_employee_post WHERE create_by='ai-roster-setup'`))[0].n, "行")
console.log("biz_staff_plan_rule:", (await q(`SELECT COUNT(*) n FROM biz_staff_plan_rule WHERE create_by='ai-roster-setup'`))[0].n, "行")
console.log("biz_shift 新增:", (await q(`SELECT COUNT(*) n FROM biz_shift WHERE id BETWEEN 896730000000000106 AND 896730000000000110`))[0].n)
console.log("\n新增岗位（科室 / 岗位 / 人员 / 角色）：")
const posts = await q(`SELECT d.dept_name, p.employee_id, r.role_code, r.role_name, p.effective_date, p.is_primary
  FROM sys_employee_post p JOIN sys_department d ON d.id=p.dept_id JOIN sys_role r ON r.id=p.role_id
  WHERE p.create_by='ai-roster-setup' ORDER BY d.dept_name`)
console.log(`  ${posts.length} 个科室各 1 个 10038 科室排班员`)
for (const p of posts.slice(0, 5)) console.log(`  ${p.dept_name} → ${p.role_name}(${p.role_code}) 生效 ${p.effective_date} 主岗=${p.is_primary}`)
console.log("  …")
await db.end()
