package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.persona.DeptProfile;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 选病区：按空床数加权随机，优先本科室，绝不「永远取列表里第一个有空床的」。
 *
 * <p>HIS 的病区列表是按科室编码排的。以前取第一个有空床的病区，结果全院患者都往
 * 新生儿科一病区（编码最前且常年有空床）塞：二十多岁的人躺在新生儿科，主要诊断还写着
 * 「新生儿黄疸」。病区不能只看有没有空床，还要看这个病区收不收这类患者。
 *
 * <p>两个入口：
 * <ul>
 *   <li>{@link #pick} —— 还不知道患者是谁（先定病区、再按病区造人），只要优先本科室；</li>
 *   <li>{@link #pickFitting} —— 患者已经存在（门诊/急诊转住院），病区必须收得下这个年龄和性别。</li>
 * </ul>
 */
public final class WardPicker {

    private WardPicker() {
    }

    /** 有空床的病区里按空床数加权抽一个；preferDeptId 命中时加权（本院患者优先收本科室）。 */
    public static JsonNode pick(List<JsonNode> wards, long preferDeptId) {
        return weighted(wards, preferDeptId, -1, -1, 0);
    }

    /**
     * 只在该患者住得进去的病区里抽：新生儿科仅 28 天内、儿科 14 岁以内、妇科/产科仅女性。
     *
     * @param ageYears 整岁年龄，未知传 -1
     * @param ageDays  实际天数（新生儿用），未知传 -1
     * @param gender   1 男 / 2 女 / 0 未知
     */
    public static JsonNode pickFitting(List<JsonNode> wards, int ageYears, int ageDays, int gender) {
        return weighted(wards, -1, ageYears, ageDays, gender);
    }

    private static JsonNode weighted(List<JsonNode> wards, long preferDeptId,
                                     int ageYears, int ageDays, int gender) {
        if (wards == null || wards.isEmpty()) {
            return null;
        }
        List<JsonNode> candidates = new ArrayList<>();
        List<Integer> weights = new ArrayList<>();
        int total = 0;
        for (JsonNode w : wards) {
            int free = w.path("freeBeds").asInt(0);
            if (free <= 0) {
                continue;
            }
            String deptName = w.path("deptName").asText("");
            if (ageYears >= 0 && !fits(deptName, ageYears, ageDays, gender)) {
                continue;
            }
            int weight = free;
            if (preferDeptId > 0 && w.path("deptId").asLong() == preferDeptId) {
                weight += 20;
            }
            candidates.add(w);
            weights.add(weight);
            total += weight;
        }
        if (candidates.isEmpty()) {
            return null;
        }
        int hit = ThreadLocalRandom.current().nextInt(total);
        for (int i = 0; i < candidates.size(); i++) {
            hit -= weights.get(i);
            if (hit < 0) {
                return candidates.get(i);
            }
        }
        return candidates.get(candidates.size() - 1);
    }

    /** 科室画像的收治口径：新生儿按天卡，其余按整岁 + 性别。 */
    public static boolean fits(String deptName, int ageYears, int ageDays, int gender) {
        DeptProfile profile = DeptProfile.of(deptName);
        if (profile.isNewborn()) {
            return ageDays >= 0 ? ageDays <= 28 : ageYears <= 0;
        }
        // 性别未知时不能往妇科/产科这类女性专属病区放
        if (gender == 0 && profile.malePercent() == 0) {
            return false;
        }
        return profile.acceptsAge(ageYears) && profile.acceptsGender(gender);
    }
}
