package sonmal.agent;

import java.nio.charset.StandardCharsets;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import sonmal.agent.docs.Embedder;

/** 테스트용 PostgreSQL + pgvector (Docker 필요)와 가짜 임베딩. @SpringBootTest 에 @Import(TestDb.class). */
@TestConfiguration(proxyBeanMethods = false)
public class TestDb {
    @Bean
    @ServiceConnection
    PostgreSQLContainer<?> postgres() {
        return new PostgreSQLContainer<>(DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres"));
    }

    /** 0.6GB 모델 없이 도는 임베딩: 공백으로 나눈 단어마다 한 칸. 같은 단어가 많을수록 가깝다. */
    @Bean
    @Primary
    Embedder fakeEmbedder() {
        return text -> {
            float[] v = new float[Embedder.DIM];
            for (String w : text.split("[\\s,.()\\-#]+"))
                if (!w.isEmpty()) v[Math.floorMod(java.util.Arrays.hashCode(w.getBytes(StandardCharsets.UTF_8)), Embedder.DIM)] += 1;
            double n = 0;
            for (float x : v) n += x * x;
            if (n == 0) v[0] = 1;
            else for (int i = 0; i < v.length; i++) v[i] /= (float) Math.sqrt(n);
            return v;
        };
    }
}
