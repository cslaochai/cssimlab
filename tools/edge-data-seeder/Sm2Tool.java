import org.bouncycastle.asn1.gm.GMNamedCurves;
import org.bouncycastle.asn1.x9.X9ECParameters;
import org.bouncycastle.crypto.engines.SM2Engine;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECPublicKeyParameters;
import org.bouncycastle.crypto.params.ParametersWithRandom;
import org.bouncycastle.math.ec.ECPoint;
import org.bouncycastle.util.encoders.Hex;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

public class Sm2Tool {
    public static void main(String[] args) throws Exception {
        X9ECParameters x9 = GMNamedCurves.getByName("sm2p256v1");
        ECDomainParameters domain = new ECDomainParameters(x9.getCurve(), x9.getG(), x9.getN(), x9.getH());
        ECPoint point = x9.getCurve().decodePoint(Hex.decode(args[1]));
        ECPublicKeyParameters pub = new ECPublicKeyParameters(point, domain);
        SM2Engine engine = new SM2Engine(SM2Engine.Mode.C1C3C2);
        engine.init(true, new ParametersWithRandom(pub, new SecureRandom()));
        byte[] data = args[0].getBytes(StandardCharsets.UTF_8);
        String hex = Hex.toHexString(engine.processBlock(data, 0, data.length));
        System.out.println(hex.startsWith("04") ? hex.substring(2) : hex);
    }
}