package com.cs.simlab.biz.persona;

import java.time.LocalDate;

/**
 * 一次性造出来的「人」：姓名、性别、生日、身份证、手机号，加上民族/职业/婚姻/血型/住址。
 *
 * <p>同一个 {@code Persona} 只在一次剧本里有效——挂号用的和建档用的是同一个人，
 * 但下一次运行就是另一个人。要造「同一个人反复来复诊」的历史，得把 persona 落到库里，
 * 那是另一件事（见 README 的已知边界）。
 */
public record Persona(
        String name,
        int gender,
        LocalDate birthDate,
        String idCard,
        String phone,
        String nation,
        int maritalStatus,
        String occupation,
        String bloodType,
        String address) {
}
