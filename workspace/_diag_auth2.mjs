import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

// 1. ipd:surgery:delete 授给了哪些角色
const [del] = await db.query(`
  SELECT r.role_code, r.role_name FROM sys_role_menu rm
  JOIN sys_menu m ON m.id = rm.menu_id
  JOIN sys_role r ON r.id = rm.role_id
  WHERE m.permission = 'ipd:surgery:delete'`)
console.log("delete 权限持有角色：", del.map(x => x.role_code + "/" + x.role_name).join(", ") || "无")

// 2. 待排积压按申请日分布
const [pend] = await db.query(`
  SELECT DATE(apply_time) d, COUNT(*) c FROM biz_operation_apply
  WHERE operation_status = 0 GROUP BY DATE(apply_time) ORDER BY d`)
console.log("\n待排(0) 按申请日：")
for (const r of pend) console.log("  " + r.d + "  " + r.c)

// 3. 技术授权表结构与各级人数
const [c] = await db.query("SHOW COLUMNS FROM sys_employee_tech_auth")
console.log("\ntech_auth 列：", c.map(x => x.Field).join(", "))
const [lv] = await db.query(`
  SELECT auth_category, tech_level, COUNT(*) c FROM sys_employee_tech_auth
  WHERE auth_status = 1 GROUP BY auth_category, tech_level ORDER BY auth_category, tech_level`)
console.log("\n已授权 按类别/级别 人数：")
for (const r of lv) console.log("  cat=" + r.auth_category + " lv=" + r.tech_level + "  " + r.c)

await db.end()
