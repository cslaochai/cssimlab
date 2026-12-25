import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s, p) => { const r = await db.query(s, p); return r[0] }

console.log("=== 排班字典管理 2939 的子菜单 ===")
for (const r of await q(`SELECT id, menu_name, menu_type, permission, is_visible FROM sys_menu WHERE parent_id='2939' AND del_flag=0`)) console.log(r)

console.log("\n=== 工位字典实际数据（biz_opd_station）===")
try {
  const rows = await q(`SELECT station_code, station_name, station_kind, required_staff_type, capacity, status FROM biz_opd_station WHERE del_flag=0 ORDER BY station_kind, station_code LIMIT 40`)
  console.log(`共 ${rows.length} 条（前 40）`)
  for (const r of rows) console.log(`${r.station_code}\t${r.station_name}\tkind=${r.station_kind}\t应到岗位=${r.required_staff_type}\t在岗=${r.capacity}\tstatus=${r.status}`)
} catch (e) { console.log("err:", e.message) }

console.log("\n=== 系统管理员角色(1)菜单数 ===")
console.log(await q(`SELECT COUNT(*) n FROM sys_role_menu WHERE role_id=1`))
await db.end()
