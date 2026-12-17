package com.cs.simlab.biz.journey;

import com.cs.simlab.biz.persona.AllergyFactory;
import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 把 {@link AllergyFactory} 造出来的过敏史写进 HIS 健康档案。
 *
 * <p>过敏史是患者档案的一部分，不是病历里的自由文本：只写病历不写档案，患者详情页的
 * 「过敏史」分组永远空着；只写档案不写病历，医生结诊时又要重新问一遍。所以两条链路都写，
 * 且由同一个 {@link AllergyFactory.Profile} 出数，两边不会互相打架。
 *
 * <p>写档案要用有 {@code patient:profile:add} 的岗位：门诊分诊护士(10020)没有这个码，
 * 病区护士(10014)与急诊分诊护士(10054)有。写失败只记日志，不阻断就诊链路——
 * 过敏史没落上不该让患者挂不上号。
 */
public final class AllergyWriter {

    private static final Logger log = LoggerFactory.getLogger(AllergyWriter.class);

    /** 数据范围类拒绝：每次都是同一句话，按「账号 + 文案」只记一次。 */
    private static final java.util.Set<String> scopeSaid = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private AllergyWriter() {
    }

    /**
     * @return 成功写入的条数；0 表示没写（无过敏、无护士岗位或接口拒绝）
     */
    public static int write(JsonHttp http, RoleSession nurse, long patientId, AllergyFactory.Profile profile) {
        if (nurse == null || profile == null || !profile.hasAllergy() || patientId <= 0) {
            return 0;
        }
        int okCount = 0;
        for (AllergyFactory.Item item : profile.items()) {
            ObjectNode body = http.mapper().createObjectNode();
            body.put("patientId", patientId);
            body.put("allergyType", item.type());
            body.put("allergenName", item.allergen());
            body.put("allergySeverity", item.severity());
            body.put("allergySymptoms", item.symptoms());
            body.put("allergyDate", item.firstDate().toString());
            body.put("occurrenceCount", item.occurrenceCount());
            body.put("treatmentGiven", item.treatment());
            // 确认人落登记这条过敏史的护士，档案页能看出是谁问的
            body.put("confirmedBy", nurse.realName());
            CallResult r = http.post("/patient/allergy/allergyUpsert", nurse.token(), body.toString());
            if (r.bizCode() == 200) {
                okCount++;
            } else {
                String msg = r.message() == null ? "" : r.message();
                // 「没有权限访问」是数据范围：这个护士只能碰本病区的患者，换成别的护士也一样被拒。
                // 写不进去不影响就诊，同一说法只提示一次，别每个患者刷一行 WARN
                if (msg.contains("没有权限访问") || msg.contains("无权") || msg.contains("数据范围")) {
                    if (scopeSaid.size() < 20 && scopeSaid.add(nurse.deptId() + "|" + msg)) {
                        log.info("过敏史跳过（{} 的账号数据范围外，同一说法只记一次）：{}", nurse.realName(), msg);
                    }
                } else {
                    log.warn("过敏史写入被拒（患者 {}，过敏原 {}）：{}", patientId, item.allergen(), msg);
                }
            }
        }
        return okCount;
    }
}