package com.cs.simlab.biz.hisread;

import java.math.BigDecimal;
import java.util.List;

/**
 * HIS 库只读端口：基础数据、目录、状态一律直连 HIS 库查，不调 HIS 接口。
 *
 * <p>为什么不让业务引擎自己连库：{@code simlab-biz} 是纯 Java 模块（不依赖 Spring / MyBatis），
 * 库访问要由 web 侧（Spring 容器 + MyBatis-Plus）实现后注入进来。这样：
 * <ul>
 *   <li>读一律走 MyBatis 的 Mapper（SQL 写在注解里，字段对齐库表，一条 SQL 取全，不受分页上限约束）；</li>
 *   <li>写永远走 HIS 接口（新增/修改/删除、跑业务流程），读库只用来「写前看清事实」；</li>
 *   <li>库连不上时返回空表，调用方退回接口读取，不让「库挂了」变成「仿真起不来」。</li>
 * </ul>
 *
 * <p>实现见 {@code com.cs.simlab.persist.hisread.HisReadGateway}。
 */
public interface HisReadPort {

    /** 药品主数据：{@code sys_drug} 的一行。 */
    record DrugRow(long id, String code, String name, String spec, String unit, int specialFlag, int drugType) {
    }

    /** 诊疗项目（检验/检查）：{@code sys_laboratory_item} / {@code sys_inspection_item} 的一行。 */
    record ItemRow(long id, String code, String name, BigDecimal price) {
    }

    /**
     * 药品目录。
     *
     * @param drugType 1 西药、2 中成药（与 {@code sys_drug.drug_type} 同码）
     */
    List<DrugRow> drugs(int drugType);

    /** 检验项目目录（{@code sys_laboratory_item}，启用、未删）。 */
    List<ItemRow> laboratoryItems();

    /** 检查项目目录（{@code sys_inspection_item}，启用、未删）。 */
    List<ItemRow> inspectionItems();
}
