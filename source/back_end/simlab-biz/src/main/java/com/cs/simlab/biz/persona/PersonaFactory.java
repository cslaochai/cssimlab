package com.cs.simlab.biz.persona;

import java.time.LocalDate;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 造人：按人口分布抽年龄、性别、姓名，再拼出一个**校验位正确**的 18 位身份证号。
 *
 * <p>身份证号不能随手拼：HIS 建档接口校验 GB 11643 的 mod 11-2 校验位，错了直接 400，
 * 造出来全是失败请求。这里按国标算校验位，第 17 位奇偶也跟着性别走——
 * 这两个细节错了，假数据一眼就能被看出来。
 */
public final class PersonaFactory {

    private static final String[] SURNAMES = {
            "王", "李", "张", "刘", "陈", "杨", "黄", "赵", "吴", "周",
            "徐", "孙", "马", "朱", "胡", "郭", "何", "高", "林", "罗",
            "郑", "梁", "谢", "宋", "唐", "许", "韩", "冯", "邓", "曹",
            "彭", "曾", "肖", "田", "董", "袁", "潘", "蒋", "蔡", "余"};

    private static final String[] GIVEN_MALE = {
            "伟", "强", "磊", "军", "洋", "勇", "杰", "涛", "明", "超",
            "建国", "志强", "文斌", "海涛", "俊杰", "浩然", "子轩", "宇航", "嘉豪", "博文",
            "国庆", "建华", "振华", "少华", "立新", "春生", "德明", "永强", "家豪", "梓涵"};

    private static final String[] GIVEN_FEMALE = {
            "芳", "娜", "敏", "静", "丽", "燕", "娟", "霞", "秀英", "桂英",
            "晓燕", "丽娟", "海燕", "文静", "婷婷", "雅静", "思琪", "雨萱", "欣怡", "梦瑶",
            "玉兰", "春花", "秀兰", "淑珍", "慧敏", "佳怡", "子涵", "依诺", "语汐", "若曦"};

    /** 长沙各区县行政区划码：身份证前 6 位。 */
    private static final String[] AREA_CODES = {
            "430102", "430103", "430104", "430105", "430111",
            "430112", "430121", "430124", "430181"};

    private static final String[] DISTRICTS = {
            "芙蓉区", "天心区", "岳麓区", "开福区", "雨花区",
            "望城区", "长沙县", "宁乡市", "浏阳市"};

    private static final String[] STREETS = {
            "五一大道", "芙蓉中路", "韶山北路", "人民中路", "劳动西路",
            "湘江中路", "金星北路", "万家丽路", "岳麓大道", "八一路"};

    private static final String[] BLOOD_TYPES = {"A", "B", "O", "AB"};
    private static final int[] BLOOD_WEIGHTS = {28, 24, 38, 10};

    /** 职业按年龄给：学生、在职、退休，中间再细分。 */
    private static final String[] OCCUPATIONS = {
            "职员", "工人", "教师", "公务员", "医护人员", "个体经营", "农民", "自由职业"};

    private static final int[] ID_WEIGHTS = {7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2};
    private static final char[] ID_CHECK = {'1', '0', 'X', '9', '8', '7', '6', '5', '4', '3', '2'};

    private PersonaFactory() {
    }

    public static Persona next() {
        return next(ThreadLocalRandom.current());
    }

    public static Persona next(Random r) {
        int gender = r.nextInt(100) < 51 ? 1 : 2;
        LocalDate birth = birthDate(r);
        String name = name(r, gender);
        String idCard = idCard(r, birth, gender);
        String phone = phone(r);
        int marital = maritalStatus(r, birth);
        String occupation = occupation(birth);
        String blood = BLOOD_TYPES[pick(r, BLOOD_WEIGHTS)];
        int idx = r.nextInt(AREA_CODES.length);
        String address = "湖南省长沙市" + DISTRICTS[idx] + STREETS[r.nextInt(STREETS.length)]
                + (10 + r.nextInt(80)) + "号";
        return new Persona(name, gender, birth, idCard, phone, "汉族",
                marital, occupation, blood, address);
    }

    /** 年龄分布按门诊实际情况：老人小孩占比明显高于均匀分布。 */
    private static LocalDate birthDate(Random r) {
        int age;
        int bucket = r.nextInt(100);
        if (bucket < 12) {
            age = r.nextInt(13);                       // 0~12 儿科
        } else if (bucket < 55) {
            age = 13 + r.nextInt(32);                  // 13~44 主力
        } else if (bucket < 83) {
            age = 45 + r.nextInt(20);                  // 45~64 慢病
        } else {
            age = 65 + r.nextInt(21);                  // 65~85 老年
        }
        LocalDate today = LocalDate.now();
        return today.minusYears(age).minusDays(r.nextInt(365));
    }

    private static String name(Random r, int gender) {
        String surname = SURNAMES[r.nextInt(SURNAMES.length)];
        String[] given = gender == 1 ? GIVEN_MALE : GIVEN_FEMALE;
        return surname + given[r.nextInt(given.length)];
    }

    /** 18 位：6 位区划 + 8 位生日 + 3 位顺序（第 17 位奇偶跟性别）+ 1 位校验。 */
    private static String idCard(Random r, LocalDate birth, int gender) {
        int areaIdx = r.nextInt(AREA_CODES.length);
        StringBuilder sb = new StringBuilder(18)
                .append(AREA_CODES[areaIdx])
                .append(String.format("%04d%02d%02d", birth.getYear(), birth.getMonthValue(), birth.getDayOfMonth()));
        // 顺序码前两位随意，第 17 位（末位顺序码）男奇女偶——这是身份证的硬规则，反了就是假数据
        int pair = r.nextInt(100);
        int parity = gender == 1 ? 2 * r.nextInt(5) + 1 : 2 * r.nextInt(5);
        sb.append(String.format("%02d", pair)).append(parity);
        int sum = 0;
        for (int i = 0; i < 17; i++) {
            sum += (sb.charAt(i) - '0') * ID_WEIGHTS[i];
        }
        sb.append(ID_CHECK[sum % 11]);
        return sb.toString();
    }

    private static String phone(Random r) {
        String[] prefix = {"135", "136", "137", "138", "139", "150", "151", "152",
                "158", "159", "186", "187", "188", "189", "133", "153"};
        StringBuilder sb = new StringBuilder(prefix[r.nextInt(prefix.length)]);
        for (int i = 0; i < 8; i++) {
            sb.append(r.nextInt(10));
        }
        return sb.toString();
    }

    private static int maritalStatus(Random r, LocalDate birth) {
        int age = LocalDate.now().getYear() - birth.getYear();
        if (age < 22) {
            return 0;
        }
        int hit = r.nextInt(100);
        if (hit < 62) {
            return 1;
        }
        if (hit < 88) {
            return 0;
        }
        return hit < 96 ? 2 : 3;
    }

    private static String occupation(LocalDate birth) {
        int age = LocalDate.now().getYear() - birth.getYear();
        if (age < 18) {
            return "学生";
        }
        if (age >= 60) {
            return "退休";
        }
        return OCCUPATIONS[ThreadLocalRandom.current().nextInt(OCCUPATIONS.length)];
    }

    private static int pick(Random r, int[] weights) {
        int total = 0;
        for (int w : weights) {
            total += w;
        }
        int hit = r.nextInt(total);
        for (int i = 0; i < weights.length; i++) {
            hit -= weights[i];
            if (hit < 0) {
                return i;
            }
        }
        return 0;
    }
}
