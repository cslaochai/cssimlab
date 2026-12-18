// 单日门诊造数器：直连 HIS 库把「一天的门诊量 + 收费明细」灌出来。
//
// 为什么走库不走接口：一天 1.1 万人次 × 挂号/收费/接诊/开方/发药 5 次调用 = 5.5 万次 HTTP，
// 按仿真器真实的排队停留（挂号 90-240 秒、问诊 8-12 分钟）跑一整天也到不了这个量。
// 量走库、链路走接口 —— 造数是回填，联调才是演示。
//
// 口径（一天，1998 床三甲）：
//   门诊 11,000 人次 × 次均 510 元 ≈ 560 万
//   住院 1,800 在院 × 床日 2,400 元 ≈ 432 万   ← 由 simlab daily-charge 补，本脚本不碰
// 本脚本只造门诊侧：挂号 + 就诊次 + 收费明细，并把号源用量回写排班单元。
//
// 用法：
//   node seed_outpatient_day.mjs --date 2026-12-18 --visits 11000 --target 5600000
//   node seed_outpatient_day.mjs --date 2026-12-18 --dry-run
// 幂等：所有行 create_by='SIM_SEED'，重跑先删当日 SIM_SEED 行。回滚只需按 create_by 删。

import mysql from 'file:///C:/Users/10431/.workbuddy/binaries/node/workspace/node_modules/mysql2/promise.js';

const args = process.argv.slice(2);
const arg = (k, d) => { const i = args.indexOf('--' + k); return i < 0 ? d : args[i + 1]; };
const DATE = arg('date', new Date().toISOString().slice(0, 10));
const VISITS = Number(arg('visits', 11000));
const TARGET = Number(arg('target', 5600000));
const DRY = args.includes('--dry-run');
const MARK = 'SIM_SEED';

const conn = await mysql.createConnection({
  host: '192.168.88.132', port: 3306, user: 'xz_feng', password: 'Feng123456!',
  database: 'hn_biz_his', supportBigNumbers: true, bigNumberStrings: true, dateStrings: true,
});
const q = async (sql, p = []) => (await conn.query(sql, p))[0];

const rnd = (n) => Math.floor(Math.random() * n);
const pick = (a) => a[rnd(a.length)];
const between = (a, b) => a + Math.random() * (b - a);
const money = (v) => Math.round(v * 100) / 100;

// ── 1. 目录池：全部取自库里真实收过费的项目，价格跟 HIS 价目一致 ──
async function catalog(type, lo, hi, n) {
  return q(`SELECT item_code, MAX(item_name) nm, MAX(unit) unit, ROUND(AVG(price),2) price, MAX(catalog_type) ct
    FROM biz_fee_record
    WHERE item_type=? AND price BETWEEN ? AND ? AND item_name NOT LIKE '%验（%'
      AND item_code NOT LIKE 'SIM-%' AND item_name NOT LIKE '%夹具%' AND del_flag=0
    GROUP BY item_code ORDER BY COUNT(*) DESC LIMIT ?`, [type, lo, hi, n]);
}
const [drugs, herbal, exams, labs, treats] = [
  await catalog(2, 3, 600, 400),
  await catalog(3, 20, 600, 120),
  await catalog(5, 80, 1600, 300),
  await catalog(6, 10, 300, 300),
  await catalog(7, 10, 400, 300),
];
if (!drugs.length || !exams.length || !labs.length) throw new Error('目录池为空，检查 biz_fee_record 历史数据');

// ── 2. 当日排班单元（号源按单元总量分配，不能凭空超卖）──
const units = await q(`SELECT id, dept_id, dept_name, doctor_id, doctor_name, room_id, room_name,
    total_source, regist_fee, diagnosis_fee, is_expert
  FROM biz_clinic_source WHERE schedule_date=? AND del_flag=0 AND status=1 ORDER BY total_source DESC`, [DATE]);
if (!units.length) throw new Error(`排班表当天(${DATE})没有生效单元，先跑排班`);

const cap = units.reduce((s, u) => s + Number(u.total_source || 0), 0);
if (VISITS > cap) console.warn(`⚠ 人次 ${VISITS} 超过号源总量 ${cap}，将按比例抬高号源`);

// 按号源占比分配人次，再把零头补到最大的几个单元
let left = VISITS;
for (const u of units) {
  u.n = Math.min(Number(u.total_source || 0), Math.round(VISITS * Number(u.total_source || 0) / cap));
  left -= u.n;
}
for (let i = 0; left > 0; i = (i + 1) % units.length, left--) units[i].n += 1;

// ── 3. 患者池（复用既有患者，符合"复诊"事实）──
const patients = await q(`SELECT id, patient_no, patient_name, gender, birth_date
  FROM biz_patient WHERE del_flag=0 AND id_card IS NOT NULL ORDER BY RAND() LIMIT 20000`);
if (!patients.length) throw new Error('患者池为空');

const ageOf = (bd) => bd ? Math.max(0, new Date(DATE).getFullYear() - new Date(bd).getFullYear()) : 40;

// ── 4. 时间分布：上午密、午后缓、晚间少量（三甲真实到诊曲线）──
const SLOTS = [['08:00', 0.22], ['09:00', 0.20], ['10:00', 0.16], ['11:00', 0.10],
               ['13:30', 0.09], ['14:30', 0.08], ['15:30', 0.07], ['16:30', 0.05], ['18:30', 0.03]];
function slotTime() {
  const r = Math.random(); let acc = 0;
  for (const [t, p] of SLOTS) { acc += p; if (r <= acc) return t; }
  return '16:30';
}
const hhmm = (t, plus) => {
  const [h, m] = t.split(':').map(Number);
  const total = h * 60 + m + plus;
  return `${String(Math.floor(total / 60) % 24).padStart(2, '0')}:${String(total % 60).padStart(2, '0')}`;
};

// ── 5. 生成行 ──
const baseId = BigInt(Date.now()) * 1000000n;
let seq = 0;
const nid = (pfx) => baseId + BigInt(pfx * 100000000) + BigInt(seq++);

const appts = [], visits = [], fees = [];
const vmeta = new Map();   // visitId → 患者/科室/医生，后续追加收费行要跟着患者走
let feeSeq = 0;
const feeNo = () => `FYSIM${DATE.replace(/-/g, '')}${String(++feeSeq).padStart(6, '0')}`;

for (const u of units) {
  const feeBase = Number(u.regist_fee || 5) + Number(u.diagnosis_fee || 10);
  for (let i = 0; i < u.n; i++) {
    const p = pick(patients);
    const st = slotTime();
    const arrive = `${DATE} ${st}:${String(rnd(60)).padStart(2, '0')}`;
    const registNo = `APSIM${DATE.replace(/-/g, '')}${String(appts.length + 1).padStart(6, '0')}`;
    const apptId = nid(1), visitId = nid(2), visitNo = `VISITSIM${DATE.replace(/-/g, '')}${String(visits.length + 1).padStart(6, '0')}`;

    appts.push([apptId, registNo, p.id, p.patient_no, p.patient_name, p.gender, ageOf(p.birth_date),
      null, u.dept_id, u.dept_name, u.room_id, u.room_name, u.doctor_id, u.doctor_name,
      u.id, null, st, hhmm(st, 30), 1, 1, arrive, DATE, 1, u.is_expert ? 2 : 1, 1, 4, MARK, arrive, MARK, arrive]);

    vmeta.set(visitId, { pid: p.id, pno: p.patient_no, pname: p.patient_name, visitNo,
      did: u.dept_id, dnm: u.dept_name, docId: u.doctor_id, docName: u.doctor_name });

    // 收费行：source_type 跟着业务入口走（挂号/处方/检查/检验/治疗），不是一律挂挂号单
    const SRC = { 1: 1, 2: 2, 3: 2, 5: 3, 6: 4, 7: 5 };
    const push = (type, item, qty, mins) => {
      const price = Number(item.price), amt = money(price * qty);
      const srcType = SRC[type] ?? 12;
      fees.push([feeNo(), p.id, p.patient_no, p.patient_name, 1, visitId, visitNo,
        u.dept_id, u.dept_name, u.doctor_id, u.doctor_name, type, item.item_code, item.nm,
        '', item.unit || '', item.ct ?? 1, price, qty, amt, 3, srcType,
        srcType === 1 ? apptId : null, srcType === 1 ? registNo : null,
        `${DATE} ${hhmm(st, mins)}:00`, MARK, arrive, MARK, arrive, nid(3)]);
    };

    push(1, { item_code: 'REG-OPD', nm: '门诊诊查费(普通门诊)', price: feeBase, unit: '次', ct: 1 }, 1, 8);
    if (Math.random() < 0.68) {                       // 处方：西药为主，中成药占一成半
      const k = 2 + (Math.random() < 0.35 ? 1 : 0);
      const useHerbal = Math.random() < 0.15;
      const pool = useHerbal ? herbal : drugs;
      for (let j = 0; j < k; j++) push(useHerbal ? 3 : 2, pick(pool), Math.random() < 0.25 ? 2 : 1, 40);
    }
    if (Math.random() < 0.55) push(5, pick(exams), 1, 65);   // 检查
    if (Math.random() < 0.62) {                              // 检验 1~2 项
      push(6, pick(labs), 1, 70);
      if (Math.random() < 0.3) push(6, pick(labs), 1, 72);
    }
    if (Math.random() < 0.22) push(7, pick(treats), 1, 95);  // 治疗

    const amt = fees.filter(f => f[5] === visitId).reduce((s, f) => s + Number(f[19]), 0);
    visits.push([visitId, visitNo, p.id, arrive, `${DATE} ${hhmm(st, 25)}:00`, money(amt), 2,
      String(apptId), '门诊就诊', MARK, arrive, MARK, arrive]);
  }
}

// ── 6. 调到目标次均：差多少就按比例给已就診的人追加检查/药品（真实诊疗里也有加做）──
const totalOf = () => fees.reduce((s, f) => s + Number(f[19]), 0);
let guard = 0;
while (totalOf() < TARGET * 0.995 && guard++ < 40) {
  const need = TARGET - totalOf();
  const add = Math.max(1, Math.ceil(need / 420));
  for (let i = 0; i < add && i < visits.length; i++) {
    const v = visits[rnd(visits.length)];
    const m = vmeta.get(v[0]);
    const isDrug = Math.random() >= 0.7;
    const item = pick(isDrug ? drugs : exams);
    const price = Number(item.price);
    fees.push([feeNo(), m.pid, m.pno, m.pname, 1, v[0], v[1], m.did, m.dnm, m.docId, m.docName, isDrug ? 2 : 5,
      item.item_code, item.nm, '', item.unit || '', item.ct ?? 1, price, 1, money(price), 3, isDrug ? 2 : 3, null, null,
      `${DATE} 17:00:00`, MARK, `${DATE} 17:00:00`, MARK, `${DATE} 17:00:00`, nid(3)]);
  }
}

const sumFee = money(totalOf());
console.log(`计划 ${VISITS} 人次 / ${units.length} 个排班单元 / 患者池 ${patients.length}`);
console.log(`生成：挂号 ${appts.length}，就诊次 ${visits.length}，收费明细 ${fees.length}`);
console.log(`门诊金额 ${sumFee.toLocaleString()} 元，次均 ${money(sumFee / visits.length)} 元`);
if (DRY) { console.log('--dry-run，不写库'); await conn.end(); process.exit(0); }

// ── 7. 幂等：先清当日 SIM_SEED 行 ──
await q(`DELETE FROM biz_fee_record WHERE create_by=? AND DATE(create_time)=?`, [MARK, DATE]);
await q(`DELETE FROM biz_visit WHERE create_by=? AND DATE(create_time)=?`, [MARK, DATE]);
await q(`DELETE FROM biz_appoint_info WHERE create_by=? AND DATE(create_time)=?`, [MARK, DATE]);

// ── 8. 批量写 ──
async function bulk(table, cols, rows, size = 800) {
  for (let i = 0; i < rows.length; i += size) {
    const chunk = rows.slice(i, i + size);
    await q(`INSERT INTO ${table} (${cols}) VALUES ?`, [chunk]);
  }
}
await bulk('biz_appoint_info',
  'id,regist_no,patient_id,patient_no,patient_name,gender,age,phone,dept_id,dept_name,room_id,room_name,doctor_id,doctor_name,schedule_id,slot_id,slot_start,slot_end,regist_type,regist_source,regist_time,visit_date,visit_type,revisit_source,settlement_type,regist_status,create_by,create_time,update_by,update_time',
  appts);
await bulk('biz_visit', 'visit_id,visit_no,patient_id,start_time,end_time,total_amount,visit_status,regist_ids,remark,create_by,create_time,update_by,update_time', visits);
await bulk('biz_fee_record',
  'fee_no,patient_id,patient_no,patient_name,encounter_type,encounter_id,encounter_no,dept_id,dept_name,doctor_id,doctor_name,item_type,item_code,item_name,specification,unit,catalog_type,price,quantity,amount,fee_status,source_type,source_id,source_no,book_time,create_by,create_time,update_by,update_time,id',
  fees);

// ── 9. 回写号源用量：留 25% 余量给实时链路，别把当天号源提前吃满 ──
for (const u of units) {
  const total = Math.max(Number(u.total_source || 0), Math.ceil(u.n / 0.75));
  await q(`UPDATE biz_clinic_source SET total_source=?, used_source=?, available_source=? WHERE id=?`,
    [total, u.n, total - u.n, u.id]);
}

const check = await q(`SELECT COUNT(*) c, ROUND(SUM(amount),2) amt FROM biz_fee_record
  WHERE create_by=? AND DATE(create_time)=?`, [MARK, DATE]);
console.log(`入库核对：${check[0].c} 行 / ${Number(check[0].amt).toLocaleString()} 元`);
await conn.end();
