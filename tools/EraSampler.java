import com.cs.simlab.biz.persona.Persona;
import com.cs.simlab.biz.persona.PersonaFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** 按出生年代抽样看名字，检查是否「七十岁叫子轩」这种穿越。 */
public class EraSampler {

    public static void main(String[] args) {
        Random r = new Random(7L);
        List<List<Persona>> byDecade = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            byDecade.add(new ArrayList<>());
        }
        while (byDecade.get(0).size() < 18 || byDecade.get(7).size() < 18) {
            Persona p = PersonaFactory.next(r);
            int decade = Math.min(7, Math.max(0, p.birthDate().getYear() / 10 - 194));
            if (byDecade.get(decade).size() < 18) {
                byDecade.get(decade).add(p);
            }
        }
        for (int d = 0; d < 8; d++) {
            StringBuilder sb = new StringBuilder((1940 + d * 10) + "s: ");
            for (Persona p : byDecade.get(d)) {
                sb.append(p.name()).append(p.gender() == 1 ? "(男) " : "(女) ");
            }
            System.out.println(sb);
        }
    }
}
