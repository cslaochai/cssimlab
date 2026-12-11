package com.cs.simlab.biz.persona;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Random;

/**
 * 分诊体征：按年龄（新生儿按天）和性别给一套说得过去的体温/脉搏/呼吸/血压/身高体重。
 *
 * <p>以前全院患者都是 36.5℃ / 78 次 / 168cm / 62kg——三岁孩子一米六八、刚出生二十天的新生儿
 * 也是这个数，分诊台一屏排下来全是同一个模子。这里分年龄段取区间，再叠一层「这趟是不是感染性就诊」：
 * 急性支气管炎、扁桃体炎、尿路感染这类会带发热和脉搏增快，高血压复诊则不该发烧。
 *
 * <p>一年以内按天数插值：出生 20 天的身长 50 厘米出头，半岁 65 厘米左右，满周岁 75 厘米上下。
 * 身高体重按性别分开，女性 150~172cm、男性 162~185cm，否则会造出一米八三的孕妇。
 * 区间都落在病历质控 L02/L03 的可存活范围内（收缩压必大于舒张压），
 * 否则造出来的数据会被质控判成「录入错误」直接否掉。
 */
public record Vitals(String temperature, int pulse, int respiration, int systolic, int diastolic,
                     int height, int weight) {

    /** 按生日与性别抽样。 */
    public static Vitals of(LocalDate birth, int gender, boolean fever, Random r) {
        int days = birth == null ? 365 * 30
                : (int) Math.max(0, ChronoUnit.DAYS.between(birth, LocalDate.now()));
        if (days <= 28) {
            return newborn(days, fever, r);
        }
        if (days <= 365) {
            return infant(days, fever, r);
        }
        int age = days / 365;

        int pulse;
        int resp;
        int sbp;
        int dbp;
        int height;
        int weight;
        String temp;

        if (age <= 3) {
            temp = decimal(r, fever ? 375 : 362, fever ? 392 : 374);
            pulse = pick(r, fever ? 112 : 98, fever ? 138 : 126);
            resp = pick(r, 24, 32);
            sbp = pick(r, 80, 100);
            dbp = pick(r, 48, 64);
            height = pick(r, 88, 103);
            weight = pick(r, 11, 17);
        } else if (age <= 6) {
            temp = decimal(r, fever ? 375 : 362, fever ? 393 : 374);
            pulse = pick(r, fever ? 100 : 88, fever ? 126 : 112);
            resp = pick(r, 22, 26);
            sbp = pick(r, 88, 105);
            dbp = pick(r, 54, 68);
            height = pick(r, 103, 124);
            weight = pick(r, 15, 24);
        } else if (age <= 13) {
            temp = decimal(r, fever ? 375 : 361, fever ? 394 : 373);
            pulse = pick(r, fever ? 92 : 78, fever ? 112 : 102);
            resp = pick(r, 20, 24);
            sbp = pick(r, 96, 116);
            dbp = pick(r, 58, 74);
            height = gender == 1 ? pick(r, 124, 160) : pick(r, 122, 156);
            weight = gender == 1 ? pick(r, 24, 50) : pick(r, 22, 46);
        } else if (age <= 17) {
            temp = decimal(r, fever ? 375 : 361, fever ? 394 : 373);
            pulse = pick(r, fever ? 82 : 66, fever ? 102 : 92);
            resp = pick(r, 18, 22);
            sbp = pick(r, 104, 124);
            dbp = pick(r, 62, 78);
            height = gender == 1 ? pick(r, 162, 182) : pick(r, 152, 170);
            weight = gender == 1 ? pick(r, 50, 72) : pick(r, 42, 62);
        } else if (age < 60) {
            temp = decimal(r, fever ? 375 : 360, fever ? 394 : 373);
            pulse = pick(r, fever ? 82 : 62, fever ? 104 : 90);
            resp = pick(r, 16, 20);
            sbp = pick(r, 105, 138);
            dbp = pick(r, 65, 88);
            height = gender == 1 ? pick(r, 165, 185) : pick(r, 152, 172);
            weight = gender == 1 ? pick(r, 55, 88) : pick(r, 46, 74);
        } else if (age < 80) {
            temp = decimal(r, fever ? 375 : 360, fever ? 392 : 373);
            pulse = pick(r, fever ? 80 : 60, fever ? 98 : 86);
            resp = pick(r, 16, 20);
            sbp = pick(r, 118, 152);
            dbp = pick(r, 66, 90);
            height = gender == 1 ? pick(r, 160, 178) : pick(r, 148, 168);
            weight = gender == 1 ? pick(r, 52, 80) : pick(r, 46, 72);
        } else {
            temp = decimal(r, fever ? 375 : 360, fever ? 390 : 372);
            pulse = pick(r, fever ? 78 : 58, fever ? 96 : 84);
            resp = pick(r, 16, 20);
            sbp = pick(r, 112, 158);
            dbp = pick(r, 62, 86);
            height = gender == 1 ? pick(r, 155, 172) : pick(r, 142, 162);
            weight = gender == 1 ? pick(r, 48, 72) : pick(r, 44, 66);
        }
        return new Vitals(temp, pulse, resp, sbp, dbp, height, weight);
    }

    /** 出生 0~28 天：身长 48~57cm、体重 2.8~4.5kg。按「0 岁」套婴儿区间会造出 71cm 的新生儿。 */
    private static Vitals newborn(int days, boolean fever, Random r) {
        String temp = decimal(r, fever ? 372 : 362, fever ? 388 : 374);
        int pulse = pick(r, fever ? 128 : 118, fever ? 158 : 146);
        int resp = pick(r, 32, 44);
        int sbp = pick(r, 72, 88);
        int dbp = pick(r, 40, 54);
        int height = 48 + Math.min(9, days / 3) + r.nextInt(2);
        int weight = (int) Math.round(2.9 + days * 0.05 + r.nextDouble() * 0.4);
        return new Vitals(temp, pulse, resp, sbp, dbp, height, weight);
    }

    /** 29~365 天：身长随月龄线性长到 75cm 上下，体重 4.5~10kg。 */
    private static Vitals infant(int days, boolean fever, Random r) {
        String temp = decimal(r, fever ? 372 : 362, fever ? 390 : 374);
        int pulse = pick(r, fever ? 118 : 104, fever ? 148 : 136);
        int resp = pick(r, 26, 34);
        int sbp = pick(r, 78, 96);
        int dbp = pick(r, 44, 62);
        int height = (int) Math.round(52 + days * 0.062) + r.nextInt(3);
        int weight = (int) Math.round(3.9 + days * 0.017 + r.nextDouble() * 0.7);
        return new Vitals(temp, pulse, resp, sbp, dbp, height, weight);
    }

    /** 体温按 36.x 给，别造出 36.499999 这种小数尾巴。 */
    private static String decimal(Random r, int minX10, int maxX10) {
        return String.format(Locale.ROOT, "%.1f", pick(r, minX10, maxX10) / 10.0);
    }

    private static int pick(Random r, int min, int max) {
        return min + r.nextInt(Math.max(1, max - min + 1));
    }
}