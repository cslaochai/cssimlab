import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s, p) => { const r = await db.query(s, p); return r[0] }

console.log("=== 工位/排班/值守 相关菜单 ===")
for (const r of await q(`SELECT id, parent_id, menu_name, path, perms, menu_type, visible, status, sort_order
  FROM sys_menu WHERE del_flag=0 AND (menu_name LIKE '%工位%' OR menu_name LIKE '%排班%' OR menu_name LIKE '%值守%'
  OR perms LIKE '%workstation%' OR perms LIKE '%schedule%' OR perms LIKE '%duty%') ORDER BY parent_id, sort_order`)) {
  console.log(`${r.id}\tparent=${r.parent_id}\t${r.menu_name}\ttype=${r.menu_type}\tvisible=${r.visible}\tperms=${r.perms || "-"}\t${r.path || ""}`)
}

console.log("\n=== 超级管理员角色 ===")
for (const r of await q(`SELECT id, role_code, role_name, data_scope, status FROM sys_role WHERE role_code IN ('admin','super','superadmin','10000') OR role_name LIKE '%超级%'`)) console.log(r)
await db.end()
