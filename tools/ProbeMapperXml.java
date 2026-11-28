import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import javax.xml.parsers.*;
import org.apache.ibatis.annotations.Select;

public class ProbeMapperXml {
    public static void main(String[] a) throws Exception {
        Class<?> c = Class.forName("com.his.medicaltech.mapper.StatsMapper");
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        for (Method m : c.getDeclaredMethods()) {
            Select s = m.getAnnotation(Select.class);
            if (s == null) continue;
            String sql = String.join(" ", s.value());
            try {
                f.newDocumentBuilder().parse(new ByteArrayInputStream(sql.getBytes(StandardCharsets.UTF_8)));
            } catch (Exception e) {
                System.out.println("FAIL " + m.getName() + " -> " + e.getMessage());
                System.out.println(sql.substring(0, Math.min(160, sql.length())));
            }
        }
        System.out.println("done");
    }
}
