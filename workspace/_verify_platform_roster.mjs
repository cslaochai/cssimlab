import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const ids = "'19580109','19580039','19580036','19580037','19580035','19580043','19580044','19580045','19580072','19580073','19580095','19580096'"

console.log("---- 12 个平台科室的排班员 ----")
const [a] = await db.query(`
  SELECT d.dept_name, e.emp_name, e.emp_code, r.role_name, p.effective_date, p.expire_date, p.create_by
    FROM sys_department d
    LEFT JOIN sys_employee_post p ON p.dept_id = d.id AND p.role_id = 28
    LEFT JOIN sys_employee e ON e.id = p.employee_id
    LEFT JOIN sys_role r ON r.id = p.role_id
   WHERE d.id IN (${ids}) ORDER BY d.id`)
console.log(a.map(x => `${x.dept_name}\t${x.emp_name || "—"}\t${x.emp_code || ""}\t${x.role_name || ""}\t${x.effective_date || ""}\t${x.create_by || ""}`).join("\n"))

console.log("\n---- 12 个平台科室的人力规则 ----")
const [b] = await db.query(`
  SELECT r.org_name, r.staff_type, s.shift_name, s.start_time, s.end_time, r.min_staff, r.max_week_hours, r.max_consecutive_night_days, r.max_consecutive_work_days
    FROM biz_staff_plan_rule r LEFT JOIN biz_shift s ON s.id = r.shift_id
   WHERE r.del_flag = 0 AND r.org_id IN (${ids}) ORDER BY r.org_name, r.staff_type, s.start_time`)
console.log(b.map(x => `${x.org_name}\t岗位${x.staff_type}\t${x.shift_name} ${x.start_time}-${x.end_time}\tmin=${x.min_staff}\t周≤${x.max_week_hours}h\t连夜≤${x.max_consecutive_night_days}\t连班≤${x.max_consecutive_work_days}`).join("\n"))

console.log("\n---- 通用册班次（现在 10 条） ----")
const [c] = await db.query(`SELECT id, shift_name, start_time, end_time, cross_day, is_night, need_rest_hours, duration_minutes, apply_staff_type, count_work_hours FROM biz_shift WHERE del_flag=0 AND use_scope=4 ORDER BY id`)
console.log(c.map(x => `${x.id}\t${x.shift_name}\t${x.start_time}-${x.end_time}\t跨天${x.cross_day}\t夜${x.is_night}\t休${x.need_rest_hours}h\t${x.duration_minutes}min\t岗位${x.apply_staff_type ?? "通用"}\t计工时${x.count_work_hours}`).join("\n"))

console.log("\n---- 统计 ----")
const [[s1]] = await db.query(`SELECT COUNT(*) n FROM sys_employee_post WHERE role_id=28`)
const [[s2]] = await db.query(`SELECT COUNT(*) n FROM biz_staff_plan_rule WHERE del_flag=0 AND org_id IN (${ids})`)
const [[s3]] = await db.query(`SELECT COUNT(*) n FROM biz_shift WHERE del_flag=0 AND use_scope=4`)
console.log(`排班员岗位总数 ${s1.n}（原 57 + 新增 12）`)
console.log(`平台科室规则行 ${s2.n}`)
console.log(`通用册班次 ${s3.n}`)

await db.end()
