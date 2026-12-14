#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""供应链造数：采购订单 → 审批 → 入库单 → 审核/入库，以及耗材批次 → 科室领用 → 其他出库。

为什么单独立一个脚本，而不是往库里塞 SQL：
HIS 的采购单号、审批人、批次、库存流水、领用台账都是业务动作带出来的，
直接 INSERT 出来的单据点开详情要么缺明细、要么库存对不上，演示时一问就穿。
这里所有动作都用真实岗位账号走真实接口：药库管理员（10047）下单/审批/收货，
物资库管员（10048）建批入库与发料，单号、审批痕迹、库存与流水全部由 HIS 自己落账。

日常采购不由本脚本负责：simlab 的「采购需求巡检」每天扫一遍库存水位、近期消耗、
批次效期与设备状态，只有真撑不到覆盖天数才下单（药品走采购单、耗材到货即建批）。
本脚本的订单只用于**历史铺底**，默认 0 张；要回填旧单时显式传 --orders。

用法：
    py tools/supply_seed.py --dry-run                 # 只看计划，不写数据
    py tools/supply_seed.py                           # 默认：只铺耗材批次/领用，不造采购单
    py tools/supply_seed.py --orders 48 --days 21     # 仅历史回填：近 21 天 48 张旧采购单
    py tools/supply_seed.py --only supplies           # 只造物资耗材

前置：HIS 已启动（默认 http://localhost:8080/api），账号口令 123456，本机有 gmssl/requests。
"""

import argparse
import json
import random
import sys
from datetime import date, datetime, timedelta

try:
    import requests
except ImportError:
    sys.exit("缺少 requests：py -m pip install requests")

try:
    from gmssl import sm2
except ImportError:
    sys.exit("缺少 gmssl：py -m pip install gmssl")


# ─────────────────────────── 账号与口径 ───────────────────────────

# 账号是 HIS 里的真实岗位，口令统一 123456（sys_user 初始口令）
PHARMACY_USER = "qujianguo"     # 药库管理员 10047：pharmacy:purchase/inbound:add|edit
SUPPLIES_USER = "heleiqi"       # 物资库管员 10048：asset:supplies:add|edit
ADMIN_USER = "admin"            # 系统管理员 10012：只用来读供应商档案

PURCHASE_REMARKS = [
    "月度常规补货", "门诊药房低库存补货", "住院药房备货", "季节性疾病备药",
    "集采合同执行", "急救药品储备", "临床新科室开诊备药", "",
]
REJECT_REASONS = [
    "供应商资质即将到期，待换证后重新下单",
    "报价高于上月采购价，退回议价",
    "该品种库存充足，暂缓采购",
    "采购数量超出月度预算，削减后重报",
]
CONSUME_PURPOSES = {
    "急诊": "急诊处置领用",
    "ICU": "重症监护日常消耗",
    "重症": "重症监护日常消耗",
    "手术": "手术备台领用",
    "消毒供应": "器械包装耗材",
    "儿科": "儿科治疗领用",
    "产科": "产科护理领用",
    "骨科": "换药与固定处置",
    "检验": "标本采集耗材",
    "口腔": "口腔诊疗耗材",
}
DEFAULT_PURPOSE = "科室日常领用"

# 耗材供应商：按耗材类别给，和字典里的生产厂家对不上时兜底用
CONSUMABLE_SUPPLIERS = {
    1: ["振德医疗用品股份有限公司", "稳健医疗用品股份有限公司", "利尔康医疗科技股份有限公司"],
    2: ["威高集团医用高分子制品股份有限公司", "BD医疗器械（上海）有限公司", "江苏华星医疗器械有限公司"],
    3: ["振德医疗用品股份有限公司", "3M中国有限公司", "麦迪康医疗用品贸易（上海）有限公司"],
    4: ["稳健医疗用品股份有限公司", "振德医疗用品股份有限公司", "江苏华星医疗器械有限公司"],
    6: ["微创医疗科学有限公司", "乐普（北京）医疗器械股份有限公司", "春立正达医疗器械股份有限公司"],
}
FALLBACK_SUPPLIER = ["威高集团医用高分子制品股份有限公司", "振德医疗用品股份有限公司"]


def log(msg):
    print(msg, flush=True)


def money(v):
    return round(float(v), 2)


def pick_prefix(name, code):
    """批号前缀：按耗材编码尾段取，取不到就用 HC。"""
    tail = (code or "").split("-")[-1]
    if tail and tail.isalpha():
        return tail.upper()[:3]
    return "HC"


class HisClient:
    """一个岗位一个会话：登录拿 token，接口按 code==200 判成功。"""

    def __init__(self, base_url, username, password="123456", role_code=None):
        self.base = base_url.rstrip("/")
        self.username = username
        self.password = password
        self.role_code = role_code
        self.session = requests.Session()
        self.token = None
        self.public_key = None
        self.login()

    def _key(self):
        if not self.public_key:
            r = self.session.get(self.base + "/auth/publicKey", timeout=10).json()
            self.public_key = r["data"]["publicKey"]
        return self.public_key

    def _encrypt(self, text):
        cipher = sm2.CryptSM2(public_key=self._key(), private_key=None, mode=1)
        hexed = cipher.encrypt(text.encode("utf-8")).hex()
        return hexed[2:] if hexed.startswith("04") else hexed

    def login(self):
        body = {"username": self.username, "password": self._encrypt(self.password), "roleCode": ""}
        r = self.session.post(self.base + "/auth/login", json=body, timeout=15).json()
        if r.get("code") != 200:
            raise RuntimeError(f"{self.username} 登录失败：{r.get('message')}")
        self.token = r["data"]["token"]
        if self.role_code:
            self.switch_post(self.role_code)
        return self

    def switch_post(self, role_code):
        """多岗位账号切到指定岗位：JWT 里带角色，切完才有对应权限。"""
        posts = self.session.get(self.base + "/auth/postList", headers=self.headers(), timeout=15).json()
        target = None
        for p in posts.get("data") or []:
            if p.get("roleCode") == role_code:
                target = p
                break
        if not target:
            raise RuntimeError(f"{self.username} 名下没有岗位 {role_code}")
        body = {"roleCode": role_code, "deptId": int(target["deptId"])}
        r = self.session.post(self.base + "/auth/switchPost", json=body, headers=self.headers(), timeout=15).json()
        if r.get("code") != 200:
            raise RuntimeError(f"切换岗位 {role_code} 失败：{r.get('message')}")
        self.token = r["data"]["token"]

    def headers(self):
        return {"Authorization": "Bearer " + self.token} if self.token else {}

    def get(self, path, params=None):
        r = self.session.get(self.base + path, params=params, headers=self.headers(), timeout=30)
        return self._unwrap(r, path)

    def post(self, path, body):
        r = self.session.post(self.base + path, json=body, headers=self.headers(), timeout=60)
        return self._unwrap(r, path)

    @staticmethod
    def _unwrap(r, path):
        try:
            j = r.json()
        except ValueError:
            raise RuntimeError(f"{path} 返回非 JSON：HTTP {r.status_code} {r.text[:120]}")
        if j.get("code") != 200:
            raise RuntimeError(f"{path} 失败：code={j.get('code')} {j.get('message')}")
        return j


# ─────────────────────────── 主数据 ───────────────────────────

def fetch_suppliers(admin, page_size=200):
    body = {"pageNum": 1, "pageSize": page_size, "status": 1, "supplierType": 1}
    j = admin.post("/supplier/listPage", body)
    rows = (j.get("data") or {}).get("records") or []
    # 演示库里混着自动化验证留下的「验证供应商甲 / G9-UI供应商」，采购单挂上去一眼假
    bad = ("验证", "G9UI", "测试")
    return [{"id": r["supplierId"], "name": r["supplierName"]} for r in rows
            if not any(b in (r.get("supplierName") or "") for b in bad)]


def fetch_drugs(pharmacy):
    j = pharmacy.get("/system/drug/selectList", {"drugType": 1})
    out = []
    for d in j.get("data") or []:
        retail = float(d.get("retailPrice") or 0)
        if retail <= 0:
            continue
        out.append({
            "id": d["id"], "name": d.get("drugName") or "", "spec": d.get("specification") or "",
            "unit": d.get("unit") or "盒", "retail": retail,
        })
    return out


def fetch_consumables(supplies):
    j = supplies.get("/supplies/consumable/selectList")
    return [{
        "id": c["id"], "code": c.get("consumableCode") or "", "name": c.get("consumableName") or "",
        "spec": c.get("specification") or "", "unit": c.get("unit") or "个",
        "retail": float(c.get("retailPrice") or 0),
    } for c in (j.get("data") or [])]


def fetch_departments(supplies):
    j = supplies.post("/system/department/list", {"nodeType": "2"})
    out = []
    for d in j.get("data") or []:
        name = d.get("deptName") or ""
        types = d.get("deptType") or ""
        # nodeType=2 是临床/医技科室，只留真正会领耗材的：门诊住院科室 + 急诊 ICU 消毒供应
        if "1" in types or any(k in name for k in ("急诊", "ICU", "重症", "消毒供应", "手术")):
            out.append({"id": d["id"], "name": name})
    return out


def fetch_stock_batches(supplies):
    """耗材批次现状：consumableId → 数量合计、已有批号集合。"""
    total, batches, page = {}, set(), 1
    while True:
        j = supplies.post("/supplies/stockListPage", {"pageNum": page, "pageSize": 200})
        data = j.get("data") or {}
        records = data.get("records") or []
        for r in records:
            cid = str(r.get("consumableId"))
            total[cid] = total.get(cid, 0.0) + float(r.get("quantity") or 0)
            batches.add((cid, r.get("batchNo") or ""))
        if page * 200 >= int(data.get("total") or 0) or not records:
            break
        page += 1
    return total, batches


# ─────────────────────────── 采购与入库 ───────────────────────────

def drug_price(retail):
    """采购价按零售价的 55%~78% 浮动，比固定折扣更像真实议价。"""
    return money(retail * random.uniform(0.55, 0.78))


def make_line(drug, day):
    prod = day - timedelta(days=random.randint(20, 240))
    months = random.choice([24, 24, 36, 36])
    expiry = prod + timedelta(days=months * 30)
    batch = f"{random.choice(['YP', 'JH', 'GY'])}{prod:%y%m%d}{random.randint(1, 99):02d}"
    qty = random.choice([20, 30, 50, 60, 100, 100, 120, 200, 300])
    return {
        "drugId": drug["id"],
        "quantity": qty,
        "unitPrice": drug_price(drug["retail"]),
        "batchNo": batch,
        "productionDate": prod.isoformat(),
        "expiryDate": expiry.isoformat(),
    }


def seed_orders(pharmacy, suppliers, drugs, args, stats):
    today = date.today()
    now = datetime.now()
    orders = []
    for i in range(args.orders):
        day = today - timedelta(days=random.randint(0, max(0, args.days - 1)))
        hour = random.randint(9, 16)
        minute = random.randint(0, 59)
        moment = datetime(day.year, day.month, day.day, hour, minute)
        if moment > now:
            moment = now - timedelta(minutes=random.randint(5, 50))
        supplier = random.choice(suppliers)
        lines = [make_line(d, day) for d in random.sample(drugs, random.randint(2, 5))]
        body = {
            "supplierId": supplier["id"],
            # HIS 的 LocalDateTime 按 ISO 反序列化，空格分隔的 "yyyy-MM-dd HH:mm:ss" 会被判 400
            "orderTime": moment.isoformat(timespec="seconds"),
            "remark": random.choice(PURCHASE_REMARKS),
            "items": lines,
        }
        if args.dry_run:
            stats["orders"] += 1
            orders.append({"no": i + 1, "moment": moment, "supplier": supplier["name"], "lines": len(lines)})
            continue
        try:
            j = pharmacy.post("/purchase/upsert", body)
            order_id = j["data"]["orderId"]
        except RuntimeError as e:
            stats["fail"].append(f"建采购单失败：{e}")
            continue
        stats["orders"] += 1
        orders.append({"id": order_id, "moment": moment, "day": day, "lines": lines,
                       "supplier": supplier["name"]})

        roll = random.random()
        try:
            if roll < 0.18:
                continue                                  # 待审批，留给审批页有东西可点
            if roll < 0.27:
                pharmacy.post("/purchase/audit", {
                    "orderId": order_id, "approvalStatus": 2, "remark": random.choice(REJECT_REASONS)})
                stats["rejected"] += 1
                continue
            pharmacy.post("/purchase/audit", {"orderId": order_id, "approvalStatus": 1})
            stats["approved"] += 1
        except RuntimeError as e:
            stats["fail"].append(f"审批采购单失败：{e}")
            continue

        # 只有近几天的单才会「今天到货」：更早的单停在已通过，看作等供应商排产
        if not args.inbound or (today - day).days > 5 or random.random() > args.inbound_ratio:
            continue
        try:
            j = pharmacy.post("/purchase/generateInbound", {"orderId": order_id})
            inbound_id = j["data"]["id"]
            stats["inbounds"] += 1
        except RuntimeError as e:
            stats["fail"].append(f"生成入库单失败：{e}")
            continue

        act = random.random()
        try:
            if act < 0.12:
                pharmacy.post("/drugInbound/audit", {"inboundId": inbound_id})
                stats["inbound_audited"] += 1
            elif act < 0.92:
                pharmacy.post("/drugInbound/audit", {"inboundId": inbound_id})
                pharmacy.post("/drugInbound/stockIn", {"inboundId": inbound_id})
                stats["stocked_in"] += 1
            else:
                pharmacy.post("/drugInbound/cancel", {
                    "inboundId": inbound_id, "cancelReason": "供应商缺货，本次到货取消，下批补发"})
                stats["inbound_cancelled"] += 1
        except RuntimeError as e:
            stats["fail"].append(f"入库单流转失败：{e}")
    return orders


# ─────────────────────────── 物资耗材 ───────────────────────────

def stock_quantity_band(price):
    if price >= 1000:
        return random.randint(2, 12)
    if price >= 300:
        return random.randint(20, 90)
    if price >= 50:
        return random.randint(80, 400)
    if price >= 5:
        return random.randint(300, 1500)
    return random.randint(1000, 6000)


def consumable_supplier(item):
    cat = 6 if item["retail"] >= 1000 else 2
    pool = CONSUMABLE_SUPPLIERS.get(cat, FALLBACK_SUPPLIER)
    return random.choice(pool)


def seed_consumable_batches(supplies, consumables, existing_total, existing_batches, args, stats):
    today = date.today()
    added = 0
    for item in consumables:
        cid = str(item["id"])
        if existing_total.get(cid, 0) >= stock_quantity_band(item["retail"]) * 0.6:
            continue
        prod = today - timedelta(days=random.randint(20, 500))
        months = 60 if item["retail"] >= 1000 else random.choice([24, 24, 36])
        expiry = prod + timedelta(days=months * 30)
        seq = random.randint(100, 999)
        batch = f"{pick_prefix(item['name'], item['code'])}{prod:%y%m%d}{seq}"
        while (cid, batch) in existing_batches:
            seq = (seq + 7) % 1000
            batch = f"{pick_prefix(item['name'], item['code'])}{prod:%y%m%d}{seq:03d}"
        if args.dry_run:
            added += 1
            stats["batches"] += 1
            continue
        body = {
            "consumableId": item["id"],
            "batchNo": batch,
            "productionDate": prod.isoformat(),
            "expiryDate": expiry.isoformat(),
            "quantity": stock_quantity_band(item["retail"]),
            "costPrice": money(item["retail"] * random.uniform(0.5, 0.72)),
            "location": ("高值耗材柜" if item["retail"] >= 1000 else "耗材库房")
                        + random.choice("ABCD") + "-" + f"{random.randint(1, 8):02d}",
            "supplier": consumable_supplier(item),
        }
        try:
            supplies.post("/supplies/stockUpsert", body)
            existing_batches.add((cid, batch))
            existing_total[cid] = existing_total.get(cid, 0) + body["quantity"]
            added += 1
            stats["batches"] += 1
        except RuntimeError as e:
            stats["fail"].append(f"建批失败（{item['name']}）：{e}")
    return added


def consume_quantity(price):
    if price >= 300:
        return random.randint(1, 5)
    if price >= 50:
        return random.randint(3, 20)
    if price >= 5:
        return random.randint(10, 80)
    return random.randint(40, 300)


def seed_consumes(supplies, consumables, depts, args, stats):
    # 领用只挑常用低值耗材：高值耗材要走 UDI 扫码并绑定患者计费，不能当普通耗材发
    items = [c for c in consumables if c["retail"] < 300]
    if not items or not depts:
        return
    for _ in range(args.consumes):
        item = random.choice(items)
        dept = random.choice(depts)
        qty = consume_quantity(item["retail"])
        purpose = DEFAULT_PURPOSE
        for key, text in CONSUME_PURPOSES.items():
            if key in dept["name"]:
                purpose = text
                break
        if args.dry_run:
            stats["consumes"] += 1
            continue
        try:
            supplies.post("/supplies/consume", {
                "consumableId": item["id"], "quantity": qty, "deptId": dept["id"], "purpose": purpose})
            stats["consumes"] += 1
        except RuntimeError as e:
            # 库存不够就减半再试一次，还不成就记失败，不硬凑
            try:
                supplies.post("/supplies/consume", {
                    "consumableId": item["id"], "quantity": max(1, qty // 3),
                    "deptId": dept["id"], "purpose": purpose})
                stats["consumes"] += 1
            except RuntimeError as e2:
                stats["fail"].append(f"领用失败（{item['name']}）：{e2}")


def seed_outbounds(supplies, args, stats):
    """报损/报废等其他出库：挑还有量的批次扣一点，流水页才有出库方向。"""
    if args.outbounds <= 0:
        return
    if args.dry_run:
        stats["outbounds"] += args.outbounds
        return
    page = 1
    candidates = []
    while page <= 3:
        j = supplies.post("/supplies/stockListPage", {"pageNum": page, "pageSize": 200})
        records = (j.get("data") or {}).get("records") or []
        candidates += [r for r in records if float(r.get("quantity") or 0) > 100]
        if len(candidates) >= 30 or len(records) < 200:
            break
        page += 1
    for r in random.sample(candidates, min(args.outbounds, len(candidates))):
        try:
            supplies.post("/supplies/stockOutbound", {"stockId": r["id"], "quantity": random.randint(3, 15)})
            stats["outbounds"] += 1
        except RuntimeError as e:
            stats["fail"].append(f"其他出库失败：{e}")


def seed_cancelled_inbounds(pharmacy, args, stats):
    """补几张「已取消」入库单：缺货/送错批次在药库是常态，列表才有完整状态谱。"""
    j = pharmacy.post("/purchase/listPage", {"pageNum": 1, "pageSize": 100, "approvalStatus": 1})
    rows = (j.get("data") or {}).get("records") or []
    # 只取消近一周的单：老单还挂着「等取消」不合常理
    recent = (date.today() - timedelta(days=7)).isoformat()
    candidates = [r for r in rows
                  if not r.get("inboundDone") and str(r.get("orderTime") or "")[:10] >= recent][:args.cancel_inbound]
    for r in candidates:
        if args.dry_run:
            stats["inbounds"] += 1
            stats["inbound_cancelled"] += 1
            continue
        try:
            inbound_id = pharmacy.post("/purchase/generateInbound", {"orderId": r["orderId"]})["data"]["id"]
            pharmacy.post("/drugInbound/cancel", {
                "inboundId": inbound_id, "cancelReason": "供应商缺货，本次到货取消，下批补发"})
            stats["inbounds"] += 1
            stats["inbound_cancelled"] += 1
        except RuntimeError as e:
            stats["fail"].append(f"取消入库单失败：{e}")


def seed_near_expiry(supplies, consumables, args, stats):
    """近效期批次：库存页的效期预警不能永远空白，挑一批 15~80 天内到期的。"""
    pool = [c for c in consumables if c["retail"] < 1000]
    today = date.today()
    for item in random.sample(pool, min(args.near_expiry, len(pool))):
        expiry = today + timedelta(days=random.randint(15, 80))
        prod = expiry - timedelta(days=24 * 30)
        batch = f"JX{expiry:%y%m%d}{random.randint(100, 999)}"
        body = {
            "consumableId": item["id"], "batchNo": batch,
            "productionDate": prod.isoformat(), "expiryDate": expiry.isoformat(),
            "quantity": random.randint(80, 400),
            "costPrice": money(item["retail"] * random.uniform(0.5, 0.72)),
            "location": "耗材库房" + random.choice("ABCD") + "-" + f"{random.randint(1, 8):02d}",
            "supplier": consumable_supplier(item),
        }
        if args.dry_run:
            stats["near_expiry"] += 1
            stats["batches"] += 1
            continue
        try:
            supplies.post("/supplies/stockUpsert", body)
            stats["near_expiry"] += 1
            stats["batches"] += 1
        except RuntimeError as e:
            stats["fail"].append(f"近效期批次失败（{item['name']}）：{e}")


# ─────────────────────────── 入口 ───────────────────────────

def main():
    ap = argparse.ArgumentParser(description="供应链造数（走 HIS 真实接口）")
    ap.add_argument("--base-url", default="http://localhost:8080/api")
    ap.add_argument("--only", choices=["all", "orders", "supplies"], default="all")
    ap.add_argument("--orders", type=int, default=0,
                    help="历史回填的采购订单张数；默认 0，日常采购交给 simlab 采购需求巡检")
    ap.add_argument("--days", type=int, default=21, help="订单回填到最近多少天")
    ap.add_argument("--inbound-ratio", type=float, default=0.45, help="已通过订单里转成入库单的比例")
    ap.add_argument("--no-inbound", action="store_true", help="只下单不生成入库单")
    ap.add_argument("--consumes", type=int, default=80, help="科室领用条数")
    ap.add_argument("--near-expiry", type=int, default=8, help="额外造几个近效期批次")
    ap.add_argument("--cancel-inbound", type=int, default=0, help="补几张已取消入库单（改旧单用，默认不动）")
    ap.add_argument("--outbounds", type=int, default=5, help="其他出库条数")
    ap.add_argument("--seed", type=int, default=0, help="随机种子，固定后可复现同一批数据")
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args()
    args.inbound = not args.no_inbound
    if args.seed:
        random.seed(args.seed)

    stats = {"orders": 0, "approved": 0, "rejected": 0, "inbounds": 0, "inbound_audited": 0,
             "stocked_in": 0, "inbound_cancelled": 0, "batches": 0, "consumes": 0,
             "outbounds": 0, "near_expiry": 0, "fail": []}

    log(f"目标 HIS：{args.base_url}{'（dry-run 不写数据）' if args.dry_run else ''}")
    admin = HisClient(args.base_url, ADMIN_USER)
    pharmacy = HisClient(args.base_url, PHARMACY_USER)
    supplies = HisClient(args.base_url, SUPPLIES_USER, role_code="10048")

    if args.only in ("all", "orders"):
        if args.orders <= 0:
            log("采购：跳过建单（日常采购由 simlab 采购需求巡检按库存/消耗/效期触发）")
        else:
            suppliers = fetch_suppliers(admin)
            drugs = fetch_drugs(pharmacy)
            log(f"主数据：药品供应商 {len(suppliers)} 家，西药品种 {len(drugs)} 个")
            seed_orders(pharmacy, suppliers, drugs, args, stats)
            if args.cancel_inbound > 0:
                seed_cancelled_inbounds(pharmacy, args, stats)
            log(f"采购：{stats['orders']} 张单（通过 {stats['approved']} / 驳回 {stats['rejected']} / 待审其余），"
                f"入库单 {stats['inbounds']}（已入库 {stats['stocked_in']}、已审核 {stats['inbound_audited']}、"
                f"取消 {stats['inbound_cancelled']}）")

    if args.only in ("all", "supplies"):
        consumables = fetch_consumables(supplies)
        depts = fetch_departments(supplies)
        total, batches = fetch_stock_batches(supplies)
        log(f"耗材：在用品种 {len(consumables)}，临床科室 {len(depts)}，现有批次 {len(batches)}")
        seed_consumable_batches(supplies, consumables, total, batches, args, stats)
        seed_near_expiry(supplies, consumables, args, stats)
        log(f"耗材批次：新增 {stats['batches']} 批（其中近效期 {stats['near_expiry']} 批）")
        seed_consumes(supplies, consumables, depts, args, stats)
        log(f"科室领用：{stats['consumes']} 条")
        seed_outbounds(supplies, args, stats)
        log(f"其他出库：{stats['outbounds']} 条")

    if stats["fail"]:
        log(f"失败 {len(stats['fail'])} 条，前 5 条：")
        for m in stats["fail"][:5]:
            log("  - " + m)
        return 1
    log("完成。")
    return 0


if __name__ == "__main__":
    sys.exit(main())