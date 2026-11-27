package com.cs.simlab.common.loop;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一条「闭环」的定义：节点链 + 每个节点的角色、接口、入参模板、断言。
 *
 * <p>为什么要把闭环写成数据而不是再写一个 Scenarios 类：
 * 行业口径里 29 条执行级闭环 + 28 条旁路 = 78 条，每条 8~17 个节点。
 * 手写 78 个类，最后没人敢改；写成 YAML 之后，补一条闭环只是加一份文件。
 *
 * <p>节点分三种：
 * <ul>
 *   <li>正常节点：有 path，按角色取 token 调用，200 记 OK、allowCodes 内记 EXPECTED；</li>
 *   <li>缺口节点：没有 path，只有 gapReason —— 代码里压根没有这个接口，走查结果直接标 GAP；</li>
 *   <li>种子节点：只有 seed，由 Java 侧造前置数据（在院患者、库存血袋等），结果记 SEED。</li>
 * </ul>
 */
public record LoopSpec(String id,
                       String name,
                       String ref,
                       String description,
                       List<LoopNode> nodes) {

    /**
     * @param id       节点标识（对齐行业文档里的节点名，如「交叉配血」）
     * @param role     岗位别名：doctor / nurse / lab / bloodbank / cashier / admin
     * @param path     接口路径（相对 context-path /api）
     * @param body     JSON 模板，${var} 由上下文替换；GET 可为 null
     * @param save     变量名 -> JSON 路径
     * @param requires 前置变量，缺一个就记 BLOCKED（不是 FAIL：没走到不等于坏）
     * @param allowCodes 预期被拒的业务码（撞闸门成功）
     * @param check    业务断言，形如 "${a} == ${b}"
     * @param gap      该节点在代码里没有实现，直接记 GAP
     * @param gapReason 缺口说明（写清「缺什么」，不要写「待补充」）
     * @param seed     Java 侧种子动作名：admission / bloodBag ...
     */
    public record LoopNode(String id,
                           String role,
                           String method,
                           String path,
                           String body,
                           Map<String, String> save,
                           List<String> requires,
                           Set<Integer> allowCodes,
                           String check,
                           boolean gap,
                           String gapReason,
                           String seed,
                           int waitMs) {

        public boolean isSeed() {
            return seed != null && !seed.isBlank();
        }

        public boolean isGap() {
            return gap || (path == null && !isSeed());
        }
    }
}
