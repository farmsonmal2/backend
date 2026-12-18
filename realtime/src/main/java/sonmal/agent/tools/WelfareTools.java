package sonmal.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.function.Function;
import javax.xml.parsers.DocumentBuilderFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.w3c.dom.Element;

/**
 * welfare.search / welfare.detail (명세서 8.6). 한국사회보장정보원 중앙부처복지서비스(XML)를 명세서 모양으로 바꾼다.
 * 결과는 24시간 저장하고, 조회가 실패하면 오래된 저장 결과라도 쓴다. 호출은 ToolGateway 를 거쳐서 한다.
 */
@Component
public class WelfareTools {
    private static final Logger log = LoggerFactory.getLogger(WelfareTools.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final JdbcClient db;
    private final String base, key;

    WelfareTools(JdbcClient db, @Value("${sonmal.welfare-url}") String base, @Value("${sonmal.welfare-key}") String key) {
        this.db = db;
        this.base = base;
        this.key = key;
    }

    /** {items: [{serviceId, name, summary, agency}], cached}. 키가 없으면 빈 목록. */
    public ObjectNode search(String query, int size) {
        if (key.isBlank()) return JSON.createObjectNode().put("cached", false).set("items", JSON.createArrayNode());
        return cached("welfare.search:" + size + ":" + query,
                "/NationalWelfarelistV001?callTp=L&pageNo=1&srchKeyCode=001&numOfRows=" + size + "&searchWrd=" + enc(query), WelfareTools::toItems);
    }

    /** {serviceId, name, target, applyMethod, documents, source, fetchedAt, cached}. */
    public ObjectNode detail(String serviceId) {
        return cached("welfare.detail:" + serviceId, "/NationalWelfaredetailedV001?callTp=D&servId=" + enc(serviceId), WelfareTools::toDetail);
    }

    private ObjectNode cached(String cacheKey, String path, Function<Element, ObjectNode> map) {
        Optional<ObjectNode> fresh = stored(cacheKey, "AND fetched_at > now() - interval '24 hours'");
        if (fresh.isPresent()) return fresh.get();
        ObjectNode body;
        try {
            body = map.apply(fetch(path));
        } catch (IOException e) {
            log.warn("복지 조회 실패 {}: {}", cacheKey, e.toString());
            return stored(cacheKey, "").orElseThrow(() -> new IllegalStateException("복지 조회 실패: " + cacheKey, e));
        }
        db.sql("INSERT INTO tool_cache (cache_key, body, fetched_at) VALUES (?, ?::jsonb, now()) ON CONFLICT (cache_key) DO UPDATE SET body = EXCLUDED.body, fetched_at = EXCLUDED.fetched_at")
                .params(cacheKey, body.toString()).update();
        return body.put("cached", false);
    }

    private Optional<ObjectNode> stored(String cacheKey, String condition) {
        return db.sql("SELECT body::text FROM tool_cache WHERE cache_key = ? " + condition).param(cacheKey).query(String.class).optional().map(s -> {
            try {
                return ((ObjectNode) JSON.readTree(s)).put("cached", true);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private Element fetch(String path) throws IOException {
        try {
            var res = http.send(HttpRequest.newBuilder(URI.create(base + path + "&serviceKey=" + enc(key))).timeout(Duration.ofSeconds(5)).build(), BodyHandlers.ofByteArray());
            if (res.statusCode() != 200) throw new IOException("HTTP " + res.statusCode());
            var f = DocumentBuilderFactory.newInstance();
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            Element root = f.newDocumentBuilder().parse(new ByteArrayInputStream(res.body())).getDocumentElement();
            String code = text(root, "resultCode");
            if (!code.equals("0") && !code.equals("40")) // 40 = 결과 없음
                throw new IOException("응답 코드 " + code + " " + text(root, "resultMessage") + text(root, "errMsg"));
            return root;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } catch (javax.xml.parsers.ParserConfigurationException | org.xml.sax.SAXException e) {
            throw new IOException("XML 을 읽을 수 없어요", e);
        }
    }

    private static ObjectNode toItems(Element root) {
        ObjectNode out = JSON.createObjectNode();
        ArrayNode items = out.putArray("items");
        var list = root.getElementsByTagName("servList");
        for (int i = 0; i < list.getLength(); i++) {
            Element e = (Element) list.item(i);
            items.addObject().put("serviceId", text(e, "servId")).put("name", text(e, "servNm"))
                    .put("summary", text(e, "servDgst")).put("agency", text(e, "jurMnofNm"));
        }
        return out;
    }

    private static ObjectNode toDetail(Element root) {
        ObjectNode out = JSON.createObjectNode().put("serviceId", text(root, "servId")).put("name", text(root, "servNm"))
                .put("target", text(root, "tgtrDtlCn")).put("applyMethod", text(root, "servSeDetailLink", "applmetList"));
        out.putArray("documents"); // 이 API 에는 구비서류 필드가 없다 (basfrmList 는 서식 파일). 서류는 docs.search 로 찾는다
        return out.put("source", "welfare_api").put("fetchedAt", OffsetDateTime.now().withNano(0).toString());
    }

    private static String text(Element e, String tag) {
        var n = e.getElementsByTagName(tag);
        return n.getLength() == 0 ? "" : n.item(0).getTextContent().strip();
    }

    private static String text(Element e, String tag, String parent) {
        var n = e.getElementsByTagName(parent);
        return n.getLength() == 0 ? "" : text((Element) n.item(0), tag);
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
