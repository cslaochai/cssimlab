import com.cs.simlab.biz.persona.Persona;
import com.cs.simlab.biz.persona.PersonaFactory;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/** 造人数抽样自检：抽 2000 个人，看身份证校验位、姓名/住址多样性够不够。 */
public class PersonaSampler {

    private static final int[] W = {7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2};
    private static final char[] C = {'1', '0', 'X', '9', '8', '7', '6', '5', '4', '3', '2'};

    public static void main(String[] args) {
        Random r = new Random(20261127L);
        int n = args.length > 0 ? Integer.parseInt(args[0]) : 3000;
        int badCheck = 0;
        int badParity = 0;
        Set<String> ids = new HashSet<>();
        Set<String> names = new HashSet<>();
        Set<String> addrs = new HashSet<>();
        Set<String> surnames = new HashSet<>();
        Map<String, Integer> provinces = new HashMap<>();
        Map<String, Integer> nameCount = new HashMap<>();
        for (int i = 0; i < n; i++) {
            Persona p = PersonaFactory.next(r);
            if (!checkOk(p.idCard())) {
                badCheck++;
            }
            if (Integer.parseInt(p.idCard().substring(16, 17)) % 2 != p.gender() % 2) {
                badParity++;
            }
            ids.add(p.idCard());
            names.add(p.name());
            addrs.add(p.address());
            surnames.add(p.name().substring(0, 1));
            nameCount.merge(p.name(), 1, Integer::sum);
            String prov = provinceOf(p.address());
            provinces.merge(prov, 1, Integer::sum);
        }
        System.out.println("样本 " + n + "；身份证重复 " + (n - ids.size()) + "；校验位错 " + badCheck
                + "；性别奇偶错 " + badParity);
        System.out.println("不同姓名 " + names.size() + "；不同姓氏 " + surnames.size() + "；不同住址 " + addrs.size());
        nameCount.entrySet().stream()
                .filter(e -> e.getValue() > 1)
                .sorted((a, b) -> b.getValue() - a.getValue())
                .limit(8)
                .forEach(e -> System.out.println("  重复 " + e.getKey() + " × " + e.getValue()));
        System.out.println("省份分布：" + provinces);
        System.out.println();
        for (int i = 0; i < 40; i++) {
            Persona p = PersonaFactory.next(r);
            System.out.println(p.name() + " " + p.gender() + " " + p.birthDate() + " " + p.phone()
                    + " " + p.nation() + " " + p.occupation() + " " + p.address() + " " + p.idCard());
        }
    }

    private static String provinceOf(String addr) {
        int i = addr.indexOf('省');
        if (i > 0) {
            return addr.substring(0, i + 1);
        }
        int j = addr.indexOf("自治区");
        if (j > 0) {
            return addr.substring(0, j + 3);
        }
        return addr.substring(0, 3);
    }

    private static boolean checkOk(String id) {
        int sum = 0;
        for (int i = 0; i < 17; i++) {
            sum += (id.charAt(i) - '0') * W[i];
        }
        return id.charAt(17) == C[sum % 11];
    }
}
