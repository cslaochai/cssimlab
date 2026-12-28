package com.cs.simlab.persist.hisread;

/** {@code hn_biz_his.sys_drug} 的只读投影（MyBatis 按属性名取值，需要无参构造 + setter）。 */
public class HisDrugPO {

    private Long id;
    private String code;
    private String name;
    private String spec;
    private String unit;
    private Integer specialFlag;
    private Integer drugType;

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

    public String getSpec() {
        return spec;
    }

    public void setSpec(String spec) {
        this.spec = spec;
    }

    public String getUnit() {
        return unit;
    }

    public void setUnit(String unit) {
        this.unit = unit;
    }

    public Integer getSpecialFlag() {
        return specialFlag;
    }

    public void setSpecialFlag(Integer specialFlag) {
        this.specialFlag = specialFlag;
    }

    public Integer getDrugType() {
        return drugType;
    }

    public void setDrugType(Integer drugType) {
        this.drugType = drugType;
    }
}
