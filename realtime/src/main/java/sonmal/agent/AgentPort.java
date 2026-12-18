package sonmal.agent;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 실시간 → 에이전트 (명세서 4장 내부 REST를 같은 프로세스 메서드 호출로 바꾼 것).
 * 요청·응답 JSON 모양은 명세서 4장 본문과 똑같다. 실패는 {@link AgentException} (ErrorBody 와 같은 code).
 */
public interface AgentPort {

    /** 4.2 창구 → {counterId, name, skillId, active}. 없으면 COUNTER_NOT_FOUND. */
    JsonNode counter(String counterId);

    /** 4.3 배포된 버전의 {skillId, version, thresholds, vocab[], fingerspell}. */
    JsonNode vocab(String skillId);

    /** hello·session.started 의 skill {skillId, name, version}. 명세서 4장에는 없고 같은 프로세스라 더한 것. */
    JsonNode skillInfo(String skillId);

    /** 4.4 세션 등록 → {sessionId, skill}. */
    JsonNode startSession(JsonNode req);

    /** 4.5 되묻기 판단 → {decision, rule, confirmId?, items?, timeoutMs?, retryMessage?}. 150ms 안. */
    JsonNode verify(JsonNode req);

    /** 4.6 되묻기 결과 기록 → {confirmId, needsReview}. */
    JsonNode confirmationResult(String confirmId, JsonNode req);

    /** 4.7 전달된 문장·발화. 바로 리턴하고 서류 카드는 나중에 {@link RealtimePort#push}. */
    void turn(JsonNode req);

    /** 4.8 상담 종료. 바로 리턴하고 상담일지는 나중에 journal.ready push. */
    void endSession(String sessionId, JsonNode req);
}
