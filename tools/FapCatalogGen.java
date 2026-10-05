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
import java.util.stream.Collectors;

/**
 * Builds app/src/main/assets/psa_oem_catalog.json from FAP ECU maps.
 * Transforms: t/=4, u/=3, scale/=5, cmd+=8001 (FAP au.java).
 */
public class FapCatalogGen {
    static final byte[] IV = new byte[8];
    static final byte[] KEY_AU = new byte[]{(byte) 0xDF, (byte) 0xBF, (byte) 0xCA, 5, (byte) 0xC1, (byte) 0x83, 0x24, (byte) 0xA1};
    static final String BOOT_AU = "cr8HNas8uVGKDgilkBoO5JYPU/IZt/mp";

    static final Set<String> SKIP = Set.of(
            "at", "au", "aq", "av", "aw", "ax", "a", "b", "c", "e",
            "MainActivity", "SettingsActivity", "StatsActivity", "HelpActivity",
            "CrashLogsActivity", "ReadLogsActivity", "LayoutActivity", "FAPApplication",
            "R", "TextProgress"
    );

    static final Map<String, String> NAME_MAP = Map.ofEntries(
            Map.entry("FAPpressure", "ΔP фильтра"),
            Map.entry("FAPtemp", "Темп. газов фильтра"),
            Map.entry("FAPsoot", "Сажа в фильтре"),
            Map.entry("FAPcinder", "Зола / cinder"),
            Map.entry("FAPdeposits", "Отложения аддитива"),
            Map.entry("FAPlife", "Пробег фильтра"),
            Map.entry("FAP life", "Пробег фильтра"),
            Map.entry("FAPlifeLeft", "Остаток ресурса фильтра"),
            Map.entry("FAPAdditiveRemain", "Аддитив остаток"),
            Map.entry("FAPAdditiveVol", "Объём бачка аддитива"),
            Map.entry("LastRegen", "С регенерации"),
            Map.entry("Avg10regen", "Средн. 10 реген."),
            Map.entry("REGEN", "REGEN активна"),
            Map.entry("EQUIP", "EQUIP (нагрузка реген.)"),
            Map.entry("Coolant", "Темп. ОЖ"),
            Map.entry("FuelTemp", "Темп. топлива"),
            Map.entry("FanSpeed", "Вентилятор"),
            Map.entry("Battery", "АКБ"),
            Map.entry("Revs", "Обороты"),
            Map.entry("Speed", "Скорость"),
            Map.entry("Turbopress", "Турбо давление"),
            Map.entry("TurboInstr", "Турбо задатчик"),
            Map.entry("AccelPedalPos", "Педаль газа"),
            Map.entry("AirFlow", "Расход воздуха"),
            Map.entry("AirFlowInstr", "Расход воздуха задатчик"),
            Map.entry("EGRpos", "EGR положение"),
            Map.entry("EGRposInstr", "EGR задатчик"),
            Map.entry("O2mixture", "O2 смесь"),
            Map.entry("O2heating", "O2 нагрев"),
            Map.entry("02heating", "O2 нагрев"),
            Map.entry("FuelPress", "Давление топлива"),
            Map.entry("FuelPressInstr", "Давление топлива задатчик"),
            Map.entry("InjFlow", "Поток впрыска"),
            Map.entry("FuelFlowReg", "Регулятор топлива"),
            Map.entry("Gear", "Передача"),
            Map.entry("AirManifold", "Темп. коллектора"),
            Map.entry("AirFlowSensor", "ДМРВ темп."),
            Map.entry("AirCPress", "Давление кондиционера"),
            Map.entry("AirMixer", "Смеситель воздуха"),
            Map.entry("AirMixerInstr", "Смеситель воздуха задатчик"),
            Map.entry("EGRbypassPos", "EGR bypass"),
            Map.entry("EGRbypassInstr", "EGR bypass задатчик"),
            Map.entry("TurboGeomInstr", "Геометрия турбо задатчик"),
            Map.entry("TurboOCR", "Турбо OCR"),
            Map.entry("OilPress", "Давление масла"),
            Map.entry("OilPressInstr", "Давление масла задатчик"),
            Map.entry("AlternatorTemp", "Темп. генератора"),
            Map.entry("AlternatorCurrent", "Ток генератора"),
            Map.entry("AlternatorCharge", "Заряд генератора"),
            Map.entry("OilPumpValve", "Клапан масл. насоса"),
            Map.entry("ECUtemp", "Темп. ЭБУ"),
            Map.entry("KnockSensor", "Датчик детонации"),
            Map.entry("KnockSensorThr", "Порог детонации")
    );

    public static void main(String[] args) throws Exception {
        Path jadx = Paths.get(args.length > 0 ? args[0] : "_fap_apk/jadx/sources/com/fap/c/fap");
        Path ajPath = Paths.get(args.length > 1 ? args[1] : "_fap_apk/jadx/sources/android/support/v7/a/a.java");
        Path out = Paths.get(args.length > 2 ? args[2] : "app/src/main/assets/psa_oem_catalog.json");

        Cipher cau = makeCipher(KEY_AU, BOOT_AU);
        String atSrc = Files.readString(jadx.resolve("at.java"));
        Map<Integer, String> Q = parseStringArray(atSrc, "Q");
        Map<Integer, String> R = parseStringArray(atSrc, "R");
        Map<Integer, String> S = parseStringArray(atSrc, "S");
        Map<Integer, String> T = parseStringArray(atSrc, "T");
        Map<String, Integer> aj = loadAj(ajPath);

        Pattern atNew = Pattern.compile(
                "new at\\(\\s*(\\d+)\\s*,\\s*\"([^\"]+)\"\\s*,\\s*\"([^\"]+)\"\\s*,\\s*" +
                        "((?:at\\.)?Q\\[\\d+\\]|\"[^\"]+\")\\s*,\\s*((?:at\\.)?R\\[\\d+\\]|\"[^\"]+\")\\s*,\\s*" +
                        "([^,]+)\\s*,\\s*([^,]+)\\s*,\\s*" +
                        "((?:at\\.)?S\\[\\d+\\]|\"[^\"]+\")\\s*,\\s*((?:at\\.)?T\\[\\d+\\]|\"[^\"]+\")\\s*,\\s*" +
                        "([0-9.eE+-]+)d?\\s*,\\s*(-?\\d+)\\s*,\\s*(-?\\d+)"
        );

        List<Map<String, Object>> profiles = new ArrayList<>();
        int total = 0;
        try (var stream = Files.list(jadx)) {
            List<Path> files = stream.filter(p -> p.toString().endsWith(".java")).sorted().collect(Collectors.toList());
            for (Path p : files) {
                String ecu = p.getFileName().toString().replace(".java", "");
                if (SKIP.contains(ecu)) continue;
                String src = Files.readString(p);
                if (!src.contains("new at(")) continue;
                LinkedHashMap<String, Map<String, Object>> uniq = new LinkedHashMap<>();
                Matcher m = atNew.matcher(src);
                while (m.find()) {
                    try {
                        String name = dec(cau, m.group(2));
                        String desc = dec(cau, m.group(3));
                        if (name.startsWith("ERR:") || name.equals("ECU") || name.equals("Test") || name.equals("Errors"))
                            continue;
                        String cmd = resolveTok(m.group(4), Q, R, S, T, cau);
                        String unit = resolveTok(m.group(5), Q, R, S, T, cau);
                        Integer t = resolveInt(m.group(6).trim(), aj);
                        Integer u = resolveInt(m.group(7).trim(), aj);
                        if (t == null || u == null) continue;
                        int hexStart = t / 4;
                        int hexEnd = u / 3;
                        if (hexEnd <= hexStart) continue;
                        double scale = Double.parseDouble(m.group(10)) / 5.0;
                        int offset = Integer.parseInt(m.group(12));
                        String command = finalizeCmd(cmd);
                        if (command == null) continue;
                        if ("℃".equals(unit) || "℃".equals(unit)) unit = "°C";
                        if ("mL".equals(unit)) unit = "мл";
                        String display = displayName(name);
                        String key = command + "|" + display + "|" + hexStart + "|" + hexEnd;
                        Map<String, Object> pid = new LinkedHashMap<>();
                        pid.put("command", command.toUpperCase(Locale.US));
                        pid.put("name", display);
                        pid.put("unit", unit == null ? "" : unit);
                        pid.put("hexStart", hexStart);
                        pid.put("hexEnd", hexEnd);
                        pid.put("scale", scale);
                        pid.put("offset", offset);
                        pid.put("type", Integer.parseInt(m.group(1)));
                        pid.put("hint", scrub(desc));
                        pid.put("srcName", name);
                        uniq.putIfAbsent(key, pid);
                    } catch (Exception ignored) {
                    }
                }
                if (uniq.size() < 3) continue;
                Map<String, Object> profile = new LinkedHashMap<>();
                profile.put("id", ecu);
                profile.put("title", "PSA OEM · " + ecu + " (" + uniq.size() + ")");
                profile.put("pids", new ArrayList<>(uniq.values()));
                profiles.add(profile);
                total += uniq.size();
                System.out.println(ecu + ": " + uniq.size());
            }
        }
        profiles.sort((a, b) -> Integer.compare(
                ((List<?>) b.get("pids")).size(),
                ((List<?>) a.get("pids")).size()
        ));
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", 1);
        root.put("note", "From FAP ECU maps. t/4 u/3 scale/5 cmd+8001. Names without FAP branding.");
        root.put("profiles", profiles);
        Files.createDirectories(out.getParent());
        Files.writeString(out, toJson(root));
        System.out.println("Wrote " + out.toAbsolutePath() + " profiles=" + profiles.size() + " pids=" + total);
    }

    static String finalizeCmd(String cmd) {
        if (cmd == null || cmd.startsWith("ERR") || cmd.isBlank()) return null;
        if (cmd.startsWith("R")) return cmd.substring(1);
        if (cmd.startsWith("22") || cmd.startsWith("17") || cmd.length() > 6) return cmd;
        if (cmd.endsWith("8001")) return cmd;
        return cmd + "8001";
    }

    static String displayName(String name) {
        if (NAME_MAP.containsKey(name)) return NAME_MAP.get(name);
        String cleaned = name.replaceAll("(?i)^fap\\s*", "").trim();
        if (!cleaned.equals(name)) {
            if (NAME_MAP.containsKey(cleaned)) return NAME_MAP.get(cleaned);
            return cleaned.isEmpty() ? name : cleaned;
        }
        return name;
    }

    static String scrub(String s) {
        if (s == null) return "";
        return s.replace("FAP", "фильтр").replace("fap", "фильтр");
    }

    static Integer resolveInt(String tok, Map<String, Integer> aj) {
        if (tok.matches("-?\\d+")) return Integer.parseInt(tok);
        Matcher m = Pattern.compile("AppCompatTheme_\\w+").matcher(tok);
        if (m.find() && aj.containsKey(m.group())) return aj.get(m.group());
        return aj.get(tok);
    }

    static Map<String, Integer> loadAj(Path ajPath) throws Exception {
        Map<String, Integer> map = new HashMap<>();
        if (!Files.exists(ajPath)) return map;
        Matcher m = Pattern.compile("AppCompatTheme_(\\w+)\\s*=\\s*(\\d+)").matcher(Files.readString(ajPath));
        while (m.find()) {
            map.put("AppCompatTheme_" + m.group(1), Integer.parseInt(m.group(2)));
            map.put("a.j.AppCompatTheme_" + m.group(1), Integer.parseInt(m.group(2)));
        }
        return map;
    }

    static Cipher makeCipher(byte[] key, String bootB64) throws Exception {
        SecretKey sk = SecretKeyFactory.getInstance("DES").generateSecret(new DESKeySpec(key));
        Cipher boot = Cipher.getInstance("DES/CBC/PKCS5Padding");
        boot.init(Cipher.DECRYPT_MODE, sk, new IvParameterSpec(IV));
        String algo = new String(boot.doFinal(Base64.getDecoder().decode(bootB64)), StandardCharsets.ISO_8859_1).substring(2);
        Cipher c = Cipher.getInstance(algo);
        c.init(Cipher.DECRYPT_MODE, sk, new IvParameterSpec(IV));
        return c;
    }

    static String dec(Cipher c, String b64) {
        try {
            String s = new String(c.doFinal(Base64.getDecoder().decode(b64.trim())), StandardCharsets.ISO_8859_1);
            return s.length() >= 2 ? s.substring(2) : s;
        } catch (Exception e) {
            return "ERR:" + e.getClass().getSimpleName();
        }
    }

    static String resolveTok(String tok, Map<Integer, String> Q, Map<Integer, String> R,
                             Map<Integer, String> S, Map<Integer, String> T, Cipher cau) {
        Matcher mq = Pattern.compile("(?:at\\.)?([QRST])\\[(\\d+)\\]").matcher(tok.trim());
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
            if ("Q".equals(which) || (v.length() >= 8 && v.matches("[A-Za-z0-9+/=]+"))) {
                String d = dec(cau, v);
                if (!d.startsWith("ERR:")) return d;
            }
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
        Matcher sm = Pattern.compile("\"((?:\\\\.|[^\"\\\\])*)\"").matcher(m.group(1));
        int i = 0;
        while (sm.find()) map.put(i++, sm.group(1));
        return map;
    }

    static String toJson(Object o) {
        if (o == null) return "null";
        if (o instanceof String s) return "\"" + esc(s) + "\"";
        if (o instanceof Number || o instanceof Boolean) return o.toString();
        if (o instanceof Map<?, ?> map) {
            StringBuilder sb = new StringBuilder();
            sb.append("{\n");
            boolean first = true;
            for (var e : map.entrySet()) {
                if (!first) sb.append(",\n");
                first = false;
                sb.append("  ").append(toJson(e.getKey().toString())).append(": ");
                String v = toJson(e.getValue());
                sb.append(indent(v, 2));
            }
            sb.append("\n}");
            return sb.toString();
        }
        if (o instanceof Collection<?> col) {
            StringBuilder sb = new StringBuilder();
            sb.append("[\n");
            boolean first = true;
            for (Object x : col) {
                if (!first) sb.append(",\n");
                first = false;
                sb.append(indent(toJson(x), 2));
            }
            sb.append("\n]");
            return sb.toString();
        }
        return "\"" + esc(o.toString()) + "\"";
    }

    static String indent(String s, int n) {
        String pad = " ".repeat(n);
        return Arrays.stream(s.split("\n", -1)).map(line -> pad + line).collect(Collectors.joining("\n"));
    }

    static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }
}
