import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s, p) => { const r = await db.query(s, p); return r[0] }
const DRY = process.argv.includes("--dry")
const BY = "ai-perm-fix"

const MENUS = [
  { id: "29394", name: "公共工位字典-查看", perm: "opd:station:list", key: "org.opdStation:list", sort: 4, remark: "公共工位字典列表（只读）" },
  { id: "29395", name: "公共工位字典-新增/修改", perm: "opd:station:add", key: "org.opdStation:add", sort: 5, remark: "新增或修改工位（后端 upsert）" },
  { id: "29396", name: "公共工位字典-删除", perm: "opd:station:delete", key: "org.opdStation:delete", sort: 6, remark: "删除工位" },
]
// 角色：1 系统管理员（只读）、25 门诊办管理员（维护）、26 医务科管理员（只读）
const GRANTS = [
  { roleId: 1, ids: ["29394"] },
  { roleId: 25, ids: ["29394", "29395", "29396"] },
  { roleId: 26, ids: ["29394"] },
]

await db.beginTransaction()
try {
  for (const m of MENUS) {
    const exist = (await q(`SELECT id FROM sys_menu WHERE id=?`, [m.id]))[0]
    if (exist) { console.log(`跳过已存在菜单 ${m.id}`); continue }
    if (!DRY) await db.query(`INSERT INTO sys_menu (id, menu_name, parent_id, sort_order, menu_type, menu_key, permission,
      is_frame, is_cache, open_type, is_visible, status, create_by, create_time, update_by, update_time, del_flag, remark, create_by_id, update_by_id)
      VALUES (?, ?, '2939', ?, 3, ?, ?, 0, 1, 1, 0, 1, ?, NOW(), ?, NOW(), 0, ?, 1, 1)`,
      [m.id, m.name, m.sort, m.key, m.perm, BY, BY, m.remark])
    console.log(`+ 菜单 ${m.id} ${m.name} → ${m.perm}`)
  }
  let rmId = BigInt((await q(`SELECT IFNULL(MAX(id),0) m FROM sys_role_menu`))[0].m)
  for (const g of GRANTS) {
    for (const mid of g.ids) {
      const has = (await q(`SELECT id FROM sys_role_menu WHERE role_id=? AND menu_id=?`, [g.roleId, mid]))[0]
      if (has) { console.log(`跳过已有授权 role=${g.roleId} menu=${mid}`); continue }
      rmId += 1n
      if (!DRY) await db.query(`INSERT INTO sys_role_menu (id, role_id, menu_id, create_by, create_time, update_by, update_time, create_by_id, update_by_id)
        VALUES (?, ?, ?, ?, NOW(), ?, NOW(), 1, 1)`, [rmId.toString(), g.roleId, mid, BY, BY])
      console.log(`+ 授权 role=${g.roleId} → menu=${mid}`)
    }
  }
  if (DRY) { await db.rollback(); console.log("[DRY] 回滚") } else { await db.commit(); console.log("✔ 已提交") }
} catch (e) { await db.rollback(); console.error("✘", e.message); process.exit(1) }
await db.end()
