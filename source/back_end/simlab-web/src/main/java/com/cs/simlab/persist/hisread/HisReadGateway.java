package com.cs.simlab.persist.hisread;

import com.cs.simlab.biz.hisread.HisReadPort;
import com.cs.simlab.persist.hisread.mapper.HisReadMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * HIS 只读端口实现：把 MyBatis 的 Mapper 结果转成业务引擎能用的记录。
 *
 * <p>查库失败一律返回空表，不抛给业务——调用方据此退回 HIS 接口读取，
 * 库连不上不该让仿真停摆。
 */
@Component
public class HisReadGateway implements HisReadPort {

    private static final Logger log = LoggerFactory.getLogger(HisReadGateway.class);

    private final HisReadMapper mapper;

    public HisReadGateway(HisReadMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public List<DrugRow> drugs(int drugType) {
        try {
            List<HisDrugPO> rows = mapper.drugs(drugType);
            List<DrugRow> out = new ArrayList<>(rows.size());
            for (HisDrugPO r : rows) {
                if (r.getId() == null || r.getId() <= 0 || r.getName() == null || r.getName().isBlank()) {
                    continue;
                }
                out.add(new DrugRow(r.getId(), nullToEmpty(r.getCode()), r.getName(),
                        nullToEmpty(r.getSpec()), r.getUnit() == null || r.getUnit().isBlank() ? "盒" : r.getUnit(),
                        r.getSpecialFlag() == null ? 0 : r.getSpecialFlag(), drugType));
            }
            return out;
        } catch (RuntimeException e) {
            log.warn("直读 HIS 药品目录(drugType={})失败，退回接口：{}", drugType, e.getMessage());
            return List.of();
        }
    }

    @Override
    public List<ItemRow> laboratoryItems() {
        try {
            return toItems(mapper.laboratoryItems());
        } catch (RuntimeException e) {
            log.warn("直读 HIS 检验项目目录失败，退回接口：{}", e.getMessage());
            return List.of();
        }
    }

    @Override
    public List<ItemRow> inspectionItems() {
        try {
            return toItems(mapper.inspectionItems());
        } catch (RuntimeException e) {
            log.warn("直读 HIS 检查项目目录失败，退回接口：{}", e.getMessage());
            return List.of();
        }
    }

    private List<ItemRow> toItems(List<HisItemPO> rows) {
        List<ItemRow> out = new ArrayList<>(rows.size());
        for (HisItemPO r : rows) {
            if (r.getId() == null || r.getId() <= 0 || r.getName() == null || r.getName().isBlank()) {
                continue;
            }
            out.add(new ItemRow(r.getId(), nullToEmpty(r.getCode()), r.getName(),
                    r.getPrice() == null ? java.math.BigDecimal.ZERO : r.getPrice()));
        }
        return out;
    }

    private String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
