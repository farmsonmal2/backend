package sonmal.agent.docs;

/** 글 → 1024차원 단위 벡터 (bge-m3). */
public interface Embedder {
    int DIM = 1024;

    float[] embed(String text);
}
