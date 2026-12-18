package sonmal.agent.guide;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Optional;

/**
 * 상담 의도 고르기 (명세서 8.2, LLM 없이 규칙만).
 * - askGlosses 가 없는 의도: 지금 문장에 triggerGlosses 중 하나가 있으면 (명세서 그대로)
 * - askGlosses 가 있는 의도: 지금 문장에 askGlosses 중 하나가 있고, 이번 상담에서 triggerGlosses 가 나온 적 있으면.
 *   여러 의도가 맞으면 trigger 단어가 가장 최근에 나온 의도. ("신청 어떻게" → 직전에 말한 급여)
 */
public final class IntentMatcher {
    private IntentMatcher() {}

    /**
     * @param intents Skill content 의 intents
     * @param history 이번 상담 농인 문장들의 glosses, 오래된 것부터. 마지막이 지금 문장.
     */
    public static Optional<JsonNode> match(JsonNode intents, List<List<String>> history) {
        List<String> now = history.get(history.size() - 1);
        JsonNode best = null;
        int bestAt = -1;
        for (JsonNode it : intents) {
            if (!it.has("askGlosses")) {
                if (anyIn(it.get("triggerGlosses"), now) && bestAt < history.size()) {
                    best = it;
                    bestAt = history.size(); // 지금 문장에서 바로 잡힌 의도가 가장 우선
                }
                continue;
            }
            if (!anyIn(it.get("askGlosses"), now)) continue;
            for (int t = history.size() - 1; t >= 0; t--) {
                if (anyIn(it.get("triggerGlosses"), history.get(t))) {
                    if (t > bestAt) {
                        best = it;
                        bestAt = t;
                    }
                    break;
                }
            }
        }
        return Optional.ofNullable(best);
    }

    private static boolean anyIn(JsonNode glosses, List<String> sentence) {
        if (glosses == null) return false;
        for (JsonNode g : glosses) if (sentence.contains(g.asText())) return true;
        return false;
    }
}
