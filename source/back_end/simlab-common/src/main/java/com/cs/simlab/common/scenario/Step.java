package com.cs.simlab.common.scenario;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 场景里的一个步骤：一次 HTTP 调用 + 从响应里抠变量。
 *
 * @param id         步骤标识，指标按「场景:步骤」聚合
 * @param method     GET / POST
 * @param path       带 ${var} 的路径，可直接把挂号 ID 拼进 query
 * @param body       JSON 模板，${var} 由上下文替换；GET 可为 null
 * @param save       变量名 -> JSON 路径（$.data.id / $.data.records[*].id）
 * @param requires   前置变量；缺任何一个就跳过这一步（该虚拟患者还没走到这一步）
 * @param allowCodes 允许的业务码：号源耗尽、重复挂号这类预期拒绝，记 expected 不算失败
 * @param check      业务断言，形如 "${payableAmount} == ${paidAmount}"；
 *                   收费链路最后一步必须带上它，否则「HTTP 全绿、账不平」看不出来
 */
public record Step(String id,
                   String method,
                   String path,
                   String body,
                   Map<String, String> save,
                   List<String> requires,
                   Set<Integer> allowCodes,
                   String check) {
}
