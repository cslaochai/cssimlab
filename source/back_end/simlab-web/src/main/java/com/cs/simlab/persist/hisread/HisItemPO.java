package com.cs.simlab.persist.hisread;

import java.math.BigDecimal;

/** {@code hn_biz_his.sys_laboratory_item} / {@code sys_inspection_item} 的只读投影。 */
public class HisItemPO {

    private Long id;
    private String code;
    private String name;
    private BigDecimal price;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getCode() {
        return code;
    }

    public void setCode(String code) {
        this.code = code;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public BigDecimal getPrice() {
        return price;
    }

    public void setPrice(BigDecimal price) {
        this.price = price;
    }
}
