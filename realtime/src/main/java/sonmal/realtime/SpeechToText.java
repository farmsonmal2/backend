package sonmal.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 공무원 음성 인식 (명세서 7.3). faster-whisper 대신 Google Cloud Speech-to-Text v1 (부품 표의 "다른 STT").
 * 키(GOOGLE_STT_KEY)가 비면 꺼진 것으로 본다. STT_URL 은 테스트의 흉내 서버 주소.
 */
@Component
class SpeechToText {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration LIMIT = Duration.ofMillis(3000); // 7.3 제한 시간
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(1000)).build();
    private final String url, key;

    SpeechToText(@Value("${sonmal.stt-url}") String url, @Value("${sonmal.stt-key}") String key) {
        this.url = url.replaceAll("/+$", "");
        this.key = key;
    }

    boolean configured() { return !key.isBlank(); }

    /** PCM 16bit LE, 16kHz, 모노 (3.3) → 인식한 문장. 말을 못 찾으면 빈 문자열. */
    String transcribe(byte[] pcm) throws IOException, InterruptedException {
        if (!configured()) throw new IOException("GOOGLE_STT_KEY 가 비어 있어요");
        var body = JSON.createObjectNode();
        body.putObject("config").put("encoding", "LINEAR16").put("sampleRateHertz", 16000).put("languageCode", "ko-KR")
                .put("enableAutomaticPunctuation", true);
        body.putObject("audio").put("content", Base64.getEncoder().encodeToString(pcm));
        var res = http.send(HttpRequest.newBuilder(URI.create(url + "/v1/speech:recognize?key=" + enc(key))).timeout(LIMIT)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(),
                HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) throw new IOException("Google STT " + res.statusCode() + ": " + res.body());
        var text = new StringBuilder();
        for (JsonNode r : JSON.readTree(res.body()).path("results")) text.append(r.at("/alternatives/0/transcript").asText(""));
        return text.toString().trim();
    }

    /** 4.11 /health: 키가 맞고 API 가 켜져 있는지 (작업 목록 조회, 음성을 보내지 않아 요금이 들지 않는다). */
    boolean up() {
        if (!configured()) return false;
        try {
            return http.send(HttpRequest.newBuilder(URI.create(url + "/v1/operations?key=" + enc(key))).timeout(Duration.ofMillis(2500)).GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }
}
