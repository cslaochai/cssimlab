package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.config.BizSimProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 开诊就绪清单：开门前逐科室核对「今天这个科能不能真的接一个病人走完全程」。
 *
 * <p>门诊不是「有排班就能挂号」：签到最后卡在分诊台——号挂得进去，分诊护士没上班，
 * 患者就永远停在候诊。所以开诊第一件事是核对四样东西，缺一样就标出来：
 * <ol>
 *   <li><b>医生排班</b>：今天这个科有几个出诊单元（/schedule/selectList）</li>
 *   <li><b>诊室</b>：排班有没有排诊室（诊室没排，分诊台喊不出「几号诊室」）</li>
 *   <li><b>分诊护士当班</b>：门诊护理排班今天有没有「上班」格（/nursing/schedule/weekMatrix）</li>
 *   <li><b>签到账号</b>：这个科有没有能签到/分诊的岗位能登进来</li>
 * </ol>
 *
 * <p>四项齐了才放号；缺分诊护士的科室，先试着补一班（{@link TriageSeeder}），补不上就今天不接诊。
 * 这条约束是硬的：宁可少开一个科，也不放「签不了到」的假单。
 */
public final class OpdReadiness {

    private static final Logger log = LoggerFactory.getLogger(OpdReadiness.class);

    /** 一个科室的开诊状态。 */
    public record DeptState(long deptId, String deptName, int units, int rooms, String triageNurse,
                            String triageSource, String signInAccount, boolean servable, String note) {
    }

    /** 核对结果：清单 + 可放号科室。 */
    public record Report(List<DeptState> depts, Set<Long> servable, int seeded, List<String> blocked) {

        public int total() {
            return depts.size();
        }

        public Map<String, Object> toMap() {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (DeptState d : depts) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("dept", d.deptName());
                m.put("units", d.units());
                m.put("rooms", d.rooms());
                m.put("triage", d.triageNurse());
                m.put("triageSource", d.triageSource());
                m.put("signIn", d.signInAccount());
                m.put("servable", d.servable());
                m.put("note", d.note());
                rows.add(m);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("depts", rows);
            out.put("servable", servable.size());
            out.put("total", depts.size());
            out.put("seeded", seeded);
            out.put("blocked", blocked);
            return out;
        }
    }

    private OpdReadiness() {
    }

    /**
     * 核对全院门诊科室。
     *
     * @param date     业务日
     * @param depts    今天开了门诊的科室（花名册）
     * @param unitOf   科室 → 班次数
     * @param roomOf   科室 → 排了诊室的班次数
     * @param duty     今天查到当班分诊护士的科室（TriageRoster 的结果，补班后会被本方法前一步刷新）
     * @param accounts 科室 → 签到账号（null 表示这个科登不进分诊岗）
     * @param notes    科室 → 备注（补班成功/失败原因）
     */
    public static Report check(LocalDate date, List<BizSimProperties.Journey.Dept> depts,
                               Map<Long, Integer> unitOf, Map<Long, Integer> roomOf,
                               Map<Long, TriageRoster.Duty> duty, Map<Long, String> accounts,
                               Map<Long, String> notes) {
        List<DeptState> rows = new ArrayList<>();
        Set<Long> servable = new LinkedHashSet<>();
        List<String> blocked = new ArrayList<>();
        int seeded = 0;
        for (BizSimProperties.Journey.Dept dept : depts == null ? List.<BizSimProperties.Journey.Dept>of() : depts) {
            if (dept == null || dept.getId() == null || dept.getId() <= 0) {
                continue;
            }
            long deptId = dept.getId();
            int units = unitOf.getOrDefault(deptId, 0);
            if (units <= 0) {
                continue;
            }
            int rooms = roomOf.getOrDefault(deptId, 0);
            TriageRoster.Duty onDuty = duty.get(deptId);
            String note = notes.getOrDefault(deptId, "");
            String source = onDuty == null ? "无排班" : "排班";
            if (note.startsWith("补排")) {
                source = "补班";
                seeded++;
            }
            String account = accounts.get(deptId);
            boolean ok = onDuty != null && account != null;
            if (ok) {
                servable.add(deptId);
            } else {
                blocked.add(dept.getName() + "（" + (onDuty == null ? "无分诊护士" : "无签到账号") + "）");
            }
            rows.add(new DeptState(deptId, dept.getName(), units, rooms,
                    onDuty == null ? "" : onDuty.nurseName(), source,
                    account == null ? "" : account, ok, note));
        }
        log.info("开诊就绪：{} 个科室可开诊 / 共 {} 个出诊科室，补分诊班 {} 个，暂不接诊 {} 个",
                servable.size(), rows.size(), seeded, blocked.size());
        if (!blocked.isEmpty()) {
            log.info("暂不接诊科室（挂号不放号）：{}", String.join("、", blocked));
        }
        return new Report(rows, servable, seeded, blocked);
    }
}
