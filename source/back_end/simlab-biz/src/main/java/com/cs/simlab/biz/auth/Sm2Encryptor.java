package com.cs.simlab.biz.auth;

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

/**
 * 登录口令 SM2 加密，对齐前端 lib/password.js：
 * 公钥 130 位十六进制（含 04 未压缩点前缀），密文 C1C3C2，且**不带 04 前缀**。
 *
 * <p>直接用 BouncyCastle 而没有走 Hutool 的 sm2(private, public)：Hutool 那条便捷构造
 * 对「只有公钥」的入参是按它自己的编码口径解析的，遇到 130 位 04 开头的串会报
 * input buffer too short，且错误发生在加密之前，看不到任何上下文。
 * 这里按服务端 PublicKeyVO 的注释逐字解码，编码口径只有一处，出问题也好定位。
 */
public final class Sm2Encryptor {

    private static final X9ECParameters X9 = GMNamedCurves.getByName("sm2p256v1");
    private static final ECDomainParameters DOMAIN =
            new ECDomainParameters(X9.getCurve(), X9.getG(), X9.getN(), X9.getH());
    private static final SecureRandom RANDOM = new SecureRandom();

    private Sm2Encryptor() {
    }

    public static String encryptHex(String plain, String publicKeyHex) {
        ECPoint point = X9.getCurve().decodePoint(Hex.decode(publicKeyHex));
        ECPublicKeyParameters pub = new ECPublicKeyParameters(point, DOMAIN);

        SM2Engine engine = new SM2Engine(SM2Engine.Mode.C1C3C2);
        engine.init(true, new ParametersWithRandom(pub, RANDOM));
        try {
            byte[] data = plain.getBytes(StandardCharsets.UTF_8);
            byte[] cipher = engine.processBlock(data, 0, data.length);
            String hex = Hex.toHexString(cipher);
            return hex.startsWith("04") ? hex.substring(2) : hex;
        } catch (Exception e) {
            throw new IllegalStateException("SM2 加密失败", e);
        }
    }
}
