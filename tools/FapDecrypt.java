import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.DESKeySpec;
import javax.crypto.spec.IvParameterSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.Base64;

/**
 * Decrypts FAP APK OEM PID ciphertexts (DES/CBC) using keys from decompiled com.fap.c.fap.au / aq.
 */
public class FapDecrypt {
    static final byte[] IV = new byte[8];

    // au.a() path — PID maps
    static final byte[] KEY_AU = new byte[]{(byte) 0xDF, (byte) 0xBF, (byte) 0xCA, 5, (byte) 0xC1, (byte) 0x83, 0x24, (byte) 0xA1};
    static final String BOOT_AU = "cr8HNas8uVGKDgilkBoO5JYPU/IZt/mp";

    // aq / a.b() path — misc AT strings
    static final byte[] KEY_AQ = new byte[]{(byte) 0xDF, (byte) 0xBF, (byte) 0xCA, 5, (byte) 0xC1, (byte) 0x8E, 0x24, (byte) 0xA1};
    static final String BOOT_AQ = "mjfvvELbNN2QKEwIHMJv7Slabhps9jYS";

    static Cipher makeCipher(byte[] key, String bootB64) throws Exception {
        SecretKey sk = SecretKeyFactory.getInstance("DES").generateSecret(new DESKeySpec(key));
        Cipher boot = Cipher.getInstance("DES/CBC/PKCS5Padding");
        boot.init(Cipher.DECRYPT_MODE, sk, new IvParameterSpec(IV));
        String algo = new String(boot.doFinal(Base64.getDecoder().decode(bootB64)), StandardCharsets.ISO_8859_1).substring(2);
        System.err.println("algo=" + algo + " key=" + hex(key));
        Cipher c = Cipher.getInstance(algo);
        c.init(Cipher.DECRYPT_MODE, sk, new IvParameterSpec(IV));
        return c;
    }

    static String dec(Cipher c, String b64) {
        try {
            String s = new String(c.doFinal(Base64.getDecoder().decode(b64.trim())), StandardCharsets.ISO_8859_1);
            return s.length() >= 2 ? s.substring(2) : s;
        } catch (Exception e) {
            return "ERR:" + e.getClass().getSimpleName() + ":" + e.getMessage();
        }
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02X", x & 0xff));
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        Path jadx = Paths.get(args.length > 0 ? args[0] : "_fap_apk/jadx/sources/com/fap/c/fap");
        Path out = Paths.get(args.length > 1 ? args[1] : "docs/fap_oem_pids_decrypted.txt");

        Cipher cau = makeCipher(KEY_AU, BOOT_AU);
        Cipher caq = makeCipher(KEY_AQ, BOOT_AQ);

        // smoke tests
        System.err.println("AU sample 5fCL1zNBAwg= -> " + dec(cau, "5fCL1zNBAwg="));
        System.err.println("AU sample U2vubbD5sas= -> " + dec(cau, "U2vubbD5sas="));
        System.err.println("AQ sample ATSH? try NI6PbgzdJOk= -> " + dec(caq, "NI6PbgzdJOk="));
        System.err.println("AU NI6PbgzdJOk= -> " + dec(cau, "NI6PbgzdJOk="));

        Pattern b64 = Pattern.compile("\"((?:[A-Za-z0-9+/]{4}){2,}(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?)\"");
        // at constructors: new at( type, enc1, enc2, nameOrQ, unit, bitStart, bitEnd, ...)
        Pattern atNew = Pattern.compile(
                "new at\\(\\s*(\\d+)\\s*,\\s*\"([^\"]+)\"\\s*,\\s*\"([^\"]+)\"\\s*,\\s*(Q\\[\\d+\\]|\"[^\"]+\")\\s*,\\s*(R\\[\\d+\\]|\"[^\"]+\")\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*(S\\[\\d+\\]|\"[^\"]+\")\\s*,\\s*(T\\[\\d+\\]|\"[^\"]+\")\\s*,\\s*([0-9.eE+-]+)d?\\s*,\\s*(-?\\d+)\\s*,\\s*(-?\\d+)\\s*,\\s*([^)]+)\\)"
        );

        // Parse Q and R arrays from at.java
        String atSrc = Files.readString(jadx.resolve("at.java"));
        Map<Integer, String> Q = parseStringArray(atSrc, "Q");
        Map<Integer, String> R = parseStringArray(atSrc, "R");
        Map<Integer, String> S = parseStringArray(atSrc, "S");
        Map<Integer, String> T = parseStringArray(atSrc, "T");

        List<String> lines = new ArrayList<>();
        lines.add("FAP OEM PID dump (decrypted)");
        lines.add("Key AU=" + hex(KEY_AU) + " IV=0 DES/CBC + nested algo");
        lines.add("");

        // Decrypt Q table (often command prefixes / names)
        lines.add("=== at.Q decrypted ===");
        for (Map.Entry<Integer, String> e : new TreeMap<>(Q).entrySet()) {
            lines.add(String.format("Q[%d] %s => %s", e.getKey(), e.getValue(), dec(cau, e.getValue())));
        }
        lines.add("");

        // Walk all java files for new at(...)
        List<String> pidRows = new ArrayList<>();
        try (var stream = Files.walk(jadx)) {
            stream.filter(p -> p.toString().endsWith(".java")).forEach(p -> {
                try {
                    String src = Files.readString(p);
                    // Also collect ecu class name from file
                    String ecuHint = p.getFileName().toString().replace(".java", "");
                    Matcher m = atNew.matcher(src);
                    while (m.find()) {
                        // at(type, encName, encDesc, encCmdOrQ, unit, bitHi, bitLo, dtype, ui, scale, max, off, ...)
                        String name = dec(cau, m.group(2));
                        String desc = dec(cau, m.group(3));
                        String cmd = resolveTok(m.group(4), Q, R, S, T, cau);
                        String unit = resolveTok(m.group(5), Q, R, S, T, cau);
                        String dtype = resolveTok(m.group(8), Q, R, S, T, cau);
                        String ui = resolveTok(m.group(9), Q, R, S, T, cau);
                        int bitHi = Integer.parseInt(m.group(6)) / 4; // runtime: t /= 4
                        int bitLo = Integer.parseInt(m.group(7)) / 4;
                        pidRows.add(String.format(
                                "%-8s type=%s cmd=%-10s name=%-22s unit=%-8s bits=%d..%d scale=%s max=%s off=%s ui=%s/%s | %s",
                                ecuHint, m.group(1), cmd, name, unit, bitHi, bitLo,
                                m.group(10), m.group(11), m.group(12), dtype, ui, desc
                        ));
                    }
                } catch (Exception ignored) {
                }
            });
        }

        lines.add("=== PID rows (" + pidRows.size() + ") ===");
        lines.addAll(pidRows);

        // Also dump unique decrypted base64 blobs that look like OBD cmds
        Set<String> uniq = new TreeSet<>();
        try (var stream = Files.walk(jadx)) {
            stream.filter(p -> p.toString().endsWith(".java")).forEach(p -> {
                try {
                    Matcher m = b64.matcher(Files.readString(p));
                    while (m.find()) {
                        String raw = m.group(1);
                        if (raw.length() < 8 || raw.length() > 80) continue;
                        String d = dec(cau, raw);
                        if (d.matches("(?i)[0-9A-F]{2,12}") || d.matches("(?i)AT[A-Z0-9].*") || d.matches("(?i)21[0-9A-F]+|22[0-9A-F]+")) {
                            uniq.add(d + "  <=  " + raw);
                        }
                    }
                } catch (Exception ignored) {
                }
            });
        }
        lines.add("");
        lines.add("=== Unique OBD-like plaintexts (AU key) ===");
        lines.addAll(uniq);

        Files.createDirectories(out.getParent());
        Files.write(out, lines);
        System.out.println("Wrote " + out.toAbsolutePath() + " lines=" + lines.size() + " pids=" + pidRows.size());
    }

    static String resolveTok(String tok, Map<Integer, String> Q, Map<Integer, String> R,
                             Map<Integer, String> S, Map<Integer, String> T, Cipher cau) {
        Matcher mq = Pattern.compile("([QRST])\\[(\\d+)\\]").matcher(tok);
        if (mq.matches()) {
            String which = mq.group(1);
            int idx = Integer.parseInt(mq.group(2));
            Map<Integer, String> map = switch (which) {
                case "Q" -> Q;
                case "R" -> R;
                case "S" -> S;
                default -> T;
            };
            String v = map.get(idx);
            if (v == null) return tok;
            if ("Q".equals(which)) return dec(cau, v);
            return v;
        }
        if (tok.startsWith("\"") && tok.endsWith("\"")) {
            String inner = tok.substring(1, tok.length() - 1);
            if (inner.matches("[A-Za-z0-9+/=]{8,}")) return dec(cau, inner);
            return inner;
        }
        return tok;
    }

    static Map<Integer, String> parseStringArray(String src, String name) {
        Map<Integer, String> map = new HashMap<>();
        Pattern p = Pattern.compile("static final String\\[\\] " + name + " = \\{([^;]+)\\};", Pattern.DOTALL);
        Matcher m = p.matcher(src);
        if (!m.find()) return map;
        String body = m.group(1);
        Matcher sm = Pattern.compile("\"((?:\\\\.|[^\"\\\\])*)\"").matcher(body);
        int i = 0;
        while (sm.find()) {
            map.put(i++, sm.group(1));
        }
        return map;
    }
}
