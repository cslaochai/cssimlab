package com.cs.simlab.biz.journey;

/**
 * 可复用的老患者：档案已经在 HIS 里，复诊时直接拿 id 走挂号→接诊→发药，
 * 不再调一次建档接口造一个「只有档案、没有任何就诊记录」的空壳。
 *
 * <p>身份证与手机号不在这里——复诊链路从头到尾只用 patientId，把敏感字段留在 HIS 里。
 */
public record ReusedPatient(long patientId, String patientNo, String patientName,
                            int gender, int age, int maritalStatus) {
}
