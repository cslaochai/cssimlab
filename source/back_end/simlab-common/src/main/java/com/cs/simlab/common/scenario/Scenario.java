package com.cs.simlab.common.scenario;

import java.util.List;

/**
 * 一条业务剧本。
 *
 * <p>weight 决定在稳态模式下被抽中的概率，用它表达真实比例
 * （一天挂 300 个号、只退 15 个，退号场景权重就该是挂号的三十分之一）。
 *
 * <p>postRole 指定这条剧本必须由哪个岗位执行（角色编码）。护理排班的审核节点只有
 * 科护士长有权限，用普通账号跑会一片 403——那不是系统问题，是剧本分配错了人。
 */
public record Scenario(String id,
                       String name,
                       int weight,
                       long thinkMs,
                       String postRole,
                       List<Step> steps) {
}
