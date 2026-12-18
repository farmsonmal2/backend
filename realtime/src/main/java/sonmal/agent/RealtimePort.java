package sonmal.agent;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 에이전트 → 실시간 (명세서 4.9, 4.10, 4.12를 메서드 호출로 바꾼 것). 실시간 쪽이 구현한다.
 * JSON 모양은 명세서 본문과 같다.
 */
public interface RealtimePort {

    /** 4.9 화면에 이벤트 전달. type 은 doc.cards, journal.ready, module.{id}.{name}. 단말이 없으면 false. */
    boolean push(String sessionId, String target, String type, JsonNode payload);

    /** 4.12 Skill 새 버전 배포 알림. 실시간은 vocab 을 다시 받는다. */
    void reloadSkill(String skillId, String version);

    /** 4.10 Eval: {skillId, glosses} → {text, llmMs, fallback}. */
    JsonNode testTranslate(JsonNode req);

    /** 4.10 Eval: {skillId, recordingPath} → {words, recognizeMs}. */
    JsonNode testRecognize(JsonNode req);

    /** 4.11 /health 의 recognizer: 수어 단어 모델이 추론할 수 있는지. */
    boolean recognizerUp();

    /** 4.11 /health 의 stt: 음성 인식 서비스가 응답하는지. */
    boolean sttUp();
}
