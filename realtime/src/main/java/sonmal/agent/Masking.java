package sonmal.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** 개인정보 가림 (명세서 7.6). 실시간·에이전트가 같은 앱이라 이 클래스 하나를 같이 쓴다. */
public final class Masking {
    private static final Pattern RRN = Pattern.compile("\\d{6}-?[1-4]\\d{6}");
    private static final Pattern PHONE = Pattern.compile("01[016789]-?\\d{3,4}-?\\d{4}");
    private static final Pattern ACCOUNT = Pattern.compile("\\d{2,6}-\\d{2,6}-\\d{2,8}");

    private Masking() {}

    public static String mask(String text) {
        if (text == null) return null;
        String s = RRN.matcher(text).replaceAll("[주민번호]");
        s = PHONE.matcher(s).replaceAll("[전화번호]");
        return ACCOUNT.matcher(s).replaceAll("[계좌번호]");
    }

    /** 숫자 gloss(#로 시작)가 이어지면 하나로 붙여 검사한다 ("#010" "#1234" "#5678" → 01012345678). */
    public static List<String> maskGlosses(List<String> glosses) {
        List<String> out = new ArrayList<>();
        StringBuilder digits = new StringBuilder();
        for (String g : glosses) {
            if (g.matches("#\\d+")) { digits.append(g.substring(1)); continue; }
            flush(digits, out);
            out.add(g);
        }
        flush(digits, out);
        return out;
    }

    private static void flush(StringBuilder digits, List<String> out) {
        if (digits.isEmpty()) return;
        String m = mask(digits.toString());
        out.add(m.startsWith("[") ? m : "#" + m);
        digits.setLength(0);
    }
}
